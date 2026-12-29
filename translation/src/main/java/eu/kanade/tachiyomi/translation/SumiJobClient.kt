package eu.kanade.tachiyomi.translation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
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
    suspend fun putBlob(sha256: String, bytes: ByteArray) {
        val body = bytes.toRequestBody(OCTET)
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
    suspend fun getBlob(sha256: String): ByteArray = call(req(url("v1/blobs/$sha256")).get().build()) { resp ->
        if (!resp.isSuccessful) throw failure(resp, resp.body.string())
        resp.body.bytes()
    }

    /**
     * Uploads (if needed) and creates the job.
     * [confidentPut]: client knows the server can't have it (first read) → PUT then POST (2 RTT).
     * Otherwise optimistic POST; on blob_missing PUT and POST again (1 RTT on a hit). Never HEADs (D25).
     */
    suspend fun submit(sha256: String, bytes: () -> ByteArray, request: SumiJobRequest, confidentPut: Boolean): SumiJobState {
        if (confidentPut) {
            putBlob(sha256, bytes())
            return createJob(request)
        }
        return try {
            createJob(request)
        } catch (e: SumiException) {
            if (e.failure.code != "blob_missing") throw e
            putBlob(sha256, bytes())
            createJob(request)
        }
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
        private const val CALL_SLACK_S = 30L

        fun defaultJobHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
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
