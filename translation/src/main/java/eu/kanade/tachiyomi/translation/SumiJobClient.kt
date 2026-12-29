package eu.kanade.tachiyomi.translation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.sse.EventSource
import okhttp3.sse.EventSourceListener
import okhttp3.sse.EventSources
import okio.Buffer
import okio.BufferedSink
import java.io.IOException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Protocol v1 one-shot job client (`stream:false` path): blobs, POST /v1/jobs, long-poll, result GET.
 * One pooled OkHttpClient per server (PROTOCOL "Connection reuse").
 */
class SumiJobClient(
    endpoint: String,
    private val token: String,
    baseClient: OkHttpClient = defaultJobHttpClient(),
    private val json: Json = SumiProtocol.json,
) {
    private val base: HttpUrl = endpoint.trim().trimEnd('/').toHttpUrlOrNull()
        ?: throw SumiException(SumiFailure("invalid_endpoint", "Server URL must be a valid http:// or https:// address"))

    private val client: OkHttpClient = if (isLocalOrPrivateHost(base.host)) {
        baseClient.newBuilder().proxy(Proxy.NO_PROXY).build()
    } else {
        baseClient
    }

    private fun url(path: String, query: Map<String, String> = emptyMap()): HttpUrl =
        base.newBuilder().addPathSegments(path).apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()

    private fun req(url: HttpUrl) = Request.Builder().url(url).apply {
        if (token.isNotBlank()) header("Authorization", "Bearer ${token.trim()}")
    }

    /** HEAD /v1/blobs/{sha}: true = server has it. */
    suspend fun hasBlob(sha256: String): Boolean = call(req(url("v1/blobs/$sha256")).head().build()) { resp ->
        when (resp.code) {
            200 -> true
            404 -> false
            else -> throw failure(resp, "")
        }
    }

    /** PUT /v1/blobs/{sha}: 201 new / 200 had it. */
    suspend fun putBlob(sha256: String, bytes: ByteArray, onProgress: ((Float) -> Unit)? = null) {
        val body = if (onProgress == null) bytes.toRequestBody(OCTET) else ProgressBody(bytes, OCTET, ProgressThrottle(onProgress))
        call(req(url("v1/blobs/$sha256")).put(body).build()) { resp ->
            if (resp.code != 200 && resp.code != 201) throw failure(resp, resp.body.string())
        }
    }

    /** POST /v1/jobs. Returns state; throws [SumiException] (code blob_missing on 409). */
    suspend fun createJob(request: SumiJobRequest): SumiJobState {
        val body = json.encodeToString(SumiJobRequest.serializer(), request).toRequestBody(JSON)
        return call(req(url("v1/jobs")).post(body).header("Accept", "application/json").build()) { resp ->
            val text = resp.body.string()
            if (resp.code != 200 && resp.code != 201) throw failure(resp, text)
            decodeState(text)
        }
    }

    /** GET /v1/jobs/{id}?wait=s (long-poll; server clamps to max_wait_s). */
    suspend fun jobState(id: String, waitSeconds: Int): SumiJobState {
        val q = if (waitSeconds > 0) mapOf("wait" to waitSeconds.toString()) else emptyMap()
        val longClient = client.newBuilder()
            .readTimeout(waitSeconds + READ_SLACK_S, TimeUnit.SECONDS)
            .callTimeout(waitSeconds + CALL_SLACK_S, TimeUnit.SECONDS)
            .build()
        return call(req(url("v1/jobs/$id", q)).get().build(), longClient) { resp ->
            val text = resp.body.string()
            if (!resp.isSuccessful) throw failure(resp, text)
            decodeState(text)
        }
    }

    /** DELETE /v1/jobs/{id} (refcount -1). Best-effort. */
    suspend fun cancelJob(id: String) {
        runCatching { call(req(url("v1/jobs/$id")).delete().build()) { } }
    }

    /** GET /v1/blobs/{sha} (result). */
    suspend fun getBlob(sha256: String, onProgress: ((Float) -> Unit)? = null): ByteArray =
        call(req(url("v1/blobs/$sha256")).get().build()) { resp ->
            if (!resp.isSuccessful) throw failure(resp, resp.body.string())
            if (onProgress == null) return@call resp.body.bytes()
            // P5: real received bytes, throttled; unknown length -> indeterminate
            val total = resp.body.contentLength()
            val t = ProgressThrottle(onProgress)
            val src = resp.body.source()
            val buf = Buffer()
            t.report(0, total)
            while (src.read(buf, CHUNK) != -1L) t.report(buf.size, total)
            buf.readByteArray()
        }

    /**
     * Uploads (if needed) and creates the job.
     * [confidentPut]: client knows the server can't have it (first read) → PUT then POST (2 RTT).
     * Otherwise optimistic POST; on blob_missing PUT and POST again (1 RTT on a hit). Never HEADs (D25).
     */
    suspend fun submit(
        sha256: String,
        bytes: () -> ByteArray,
        request: SumiJobRequest,
        confidentPut: Boolean,
        onUpload: ((Float) -> Unit)? = null,
    ): SumiJobState {
        if (confidentPut) {
            putBlob(sha256, bytes(), onUpload)
            return createJob(request)
        }
        return try {
            createJob(request)
        } catch (e: SumiException) {
            if (e.failure.code != "blob_missing") throw e
            putBlob(sha256, bytes(), onUpload)
            createJob(request)
        }
    }

    private val sseClient: OkHttpClient by lazy {
        client.newBuilder()
            .readTimeout(SSE_READ_S, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .build()
    }

    /**
     * GET /v1/jobs/{id}/events?inline=N as parsed events, ending after `done`/`failed`. A dropped stream
     * reconnects at once; every connect starts with a full `snapshot` (PROTOCOL "Stateless reconnect").
     * The server sets no SSE ids today; if one ever does, it is echoed back as Last-Event-ID.
     */
    fun events(id: String, inlineBytes: Long, resubmit: (suspend () -> String)? = null): Flow<SumiStreamEvent> = flow {
        var jobId = id
        var lastId: String? = null
        var drops = 0
        var resubmitted = false
        while (true) {
            var terminal = false
            var progressed = false
            val dropped: SumiException? = try {
                connect(jobId, inlineBytes, lastId).collect { m ->
                    if (m.id != null) lastId = m.id
                    val ev = SumiEventParser.parse(m.type, m.data) ?: return@collect
                    progressed = true
                    emit(ev)
                    if (ev is SumiStreamEvent.Done || ev is SumiStreamEvent.Failed) terminal = true
                }
                null
            } catch (e: SumiException) {
                // P7c: a restarted server forgot the job (in-memory): the owner submits it again, once.
                if (e.failure.code == "not_found" && drops > 0 && resubmit != null && !resubmitted) {
                    resubmitted = true
                    jobId = resubmit()
                    lastId = null
                    continue
                }
                if (e.failure.code !in RECONNECT_CODES) throw e
                e
            }
            if (terminal) return@flow
            if (progressed) drops = 0
            if (++drops > MAX_RECONNECTS) {
                throw dropped ?: SumiException(
                    SumiFailure("unreachable", "Stream closed before the page finished", retryable = true),
                )
            }
            // P7c: back off while the server is down/restarting (immediate retries burned all attempts)
            kotlinx.coroutines.delay(minOf(RECONNECT_BASE_MS shl (drops - 1), RECONNECT_MAX_MS))
        }
    }

    private class Sse(val id: String?, val type: String?, val data: String)

    private fun connect(id: String, inlineBytes: Long, lastId: String?): Flow<Sse> = callbackFlow {
        val q = if (inlineBytes > 0) mapOf("inline" to inlineBytes.toString()) else emptyMap()
        val request = req(url("v1/jobs/" + id + "/events", q))
            .header("Accept", "text/event-stream")
            .apply { if (lastId != null) header("Last-Event-ID", lastId) }
            .get()
            .build()
        val source = EventSources.createFactory(sseClient).newEventSource(
            request,
            object : EventSourceListener() {
                override fun onEvent(eventSource: EventSource, id: String?, type: String?, data: String) {
                    trySend(Sse(id, type, data))
                }

                override fun onClosed(eventSource: EventSource) {
                    this@callbackFlow.channel.close()
                }

                override fun onFailure(eventSource: EventSource, t: Throwable?, response: Response?) {
                    this@callbackFlow.channel.close(streamFailure(t, response))
                }
            },
        )
        awaitClose { source.cancel() }
    }.buffer(Channel.UNLIMITED)

    private fun streamFailure(t: Throwable?, response: Response?): SumiException = when {
        response != null && !response.isSuccessful ->
            failure(response, runCatching { response.body.string() }.getOrDefault(""))
        t is SocketTimeoutException -> SumiException(SumiFailure("timeout", "Stream timed out", retryable = true))
        t == null || t is IOException -> SumiException(
            SumiFailure("unreachable", t?.message?.takeIf { it.isNotBlank() } ?: "Stream interrupted", retryable = true),
        )
        else -> SumiException(SumiFailure("invalid_response", t.message ?: "Server did not open an event stream"))
    }

    private fun decodeState(text: String): SumiJobState = try {
        json.decodeFromString(SumiJobState.serializer(), text)
    } catch (e: Exception) {
        throw SumiException(SumiFailure("invalid_response", "Server returned an unexpected response"))
    }

    private fun failure(resp: Response, body: String): SumiException {
        val err = runCatching { json.decodeFromString(SumiError.serializer(), body) }.getOrNull()
        return SumiException(
            SumiErrorMapper.fromHttp(
                resp.code,
                err,
                resp.header("X-Request-Id"),
                resp.header("Retry-After")?.toLongOrNull(),
            ),
        )
    }

    private suspend fun <T> call(request: Request, c: OkHttpClient = client, block: (Response) -> T): T =
        withContext(Dispatchers.IO) {
            try {
                c.newCall(request).awaitResponse().use(block)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SumiException) {
                throw e
            } catch (e: SocketTimeoutException) {
                throw SumiException(SumiFailure("timeout", "Connection timed out", retryable = true))
            } catch (e: IOException) {
                throw SumiException(
                    SumiFailure("unreachable", e.message?.takeIf { it.isNotBlank() } ?: "Could not reach the server", retryable = true),
                )
            }
        }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()
        private const val READ_SLACK_S = 15L
        private const val CHUNK = 16L * 1024
        private const val CALL_SLACK_S = 30L

        /** Server pings every 15 s (PROTOCOL); three missed pings = dead stream. */
        private const val SSE_READ_S = 45L
        private const val MAX_RECONNECTS = 6
        private const val RECONNECT_BASE_MS = 500L
        private const val RECONNECT_MAX_MS = 4_000L
        private val RECONNECT_CODES = setOf("unreachable", "timeout")

        fun defaultJobHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

/**
 * P5 transfer progress: reports a fraction only on a [step] change, on completion, or once (-1) when
 * the total is unknown, so byte callbacks never flood the UI.
 */
class ProgressThrottle(private val onProgress: (Float) -> Unit, private val step: Float = MarkPlacement.REDRAW_STEP) {
    private var last = Float.NaN

    fun reset() {
        last = Float.NaN
    }

    fun report(done: Long, total: Long) {
        if (total <= 0) {
            if (last != UNKNOWN) {
                last = UNKNOWN
                onProgress(UNKNOWN)
            }
            return
        }
        val f = (done.toFloat() / total).coerceIn(0f, 1f)
        if (last.isNaN() || last == UNKNOWN || f - last >= step - 1e-4f || (f >= 1f && last < 1f)) {
            last = f
            onProgress(f)
        }
    }

    companion object {
        const val UNKNOWN = -1f
    }
}

/** Upload body that counts real bytes handed to the socket (flushed per chunk). */
private class ProgressBody(
    private val bytes: ByteArray,
    private val type: MediaType,
    private val throttle: ProgressThrottle,
) : RequestBody() {
    override fun contentType() = type

    override fun contentLength() = bytes.size.toLong()

    override fun writeTo(sink: BufferedSink) {
        throttle.reset()
        val total = bytes.size.toLong()
        throttle.report(0, total)
        var off = 0
        while (off < bytes.size) {
            val n = minOf(UPLOAD_CHUNK, bytes.size - off)
            sink.write(bytes, off, n)
            sink.flush()
            off += n
            throttle.report(off.toLong(), total)
        }
    }

    private companion object {
        const val UPLOAD_CHUNK = 16 * 1024
    }
}

private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(
        object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else response.close()
            }
        },
    )
}
