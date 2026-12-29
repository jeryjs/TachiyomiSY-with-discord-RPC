package eu.kanade.tachiyomi.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Where a page sits; built by the :app adapter from Tachi's chapter/manga. */
data class PageKey(
    val chapterId: Long,
    val mangaId: Long,
    val pageIndex: Int,
    val online: Boolean,
    val sourceId: Long,
    val mangaUrl: String,
    val chapterUrl: String,
    val chapterNumber: Double,
    /** Content language hint (manga metadata or source lang); resolved against /v1/info. */
    val sourceLang: String? = null,
)

sealed interface PageTranslation {
    /** [open] reads through the storage provider (SAF/SD card safe); never a raw File. */
    data class Done(val open: () -> InputStream, val fromCache: Boolean, val millis: Long) : PageTranslation
    data class Failed(val failure: SumiFailure, val key: PageKey, val atMillis: Long) : PageTranslation
}

/** P5 stream-mode updates; patches are already decoded off the main thread. */
sealed interface StreamUpdate {
    data class Snapshot(
        val width: Int,
        val height: Int,
        val stage: String?,
        val queuePosition: Int?,
        val blocks: List<SumiBlock>,
        val patches: List<TranslationOverlayView.Patch>,
    ) : StreamUpdate

    data class Stage(val stage: String?, val queuePosition: Int?) : StreamUpdate
    data class Blocks(val blocks: List<SumiBlock>) : StreamUpdate
    data class Patch(val patch: TranslationOverlayView.Patch) : StreamUpdate

    /** Real bytes of the page upload ([upload]) or the result download; fraction < 0 = total unknown. */
    data class Transfer(val upload: Boolean, val fraction: Float) : StreamUpdate

    /** The final page is in the local cache. */
    data class Done(val fromCache: Boolean, val millis: Long) : StreamUpdate
    data class Failed(val failed: PageTranslation.Failed) : StreamUpdate
}

/**
 * Page translation. One-shot (stream:false): visible pages jump the local queue and are sent with
 * priority "stream"; prefetches go "background"; at most [parallel] pages in flight, so the server's
 * GPU queue mirrors the reader's order. Stream mode ([stream]): POST with priority "stream", then SSE.
 */
class PageTranslator(
    private val prefs: TranslationPreferences,
    private val cache: TranslationCache,
    private val blacklist: (Long) -> Unit = {},
    private val encoder: UploadRule.Encoder = AndroidEncoder,
    private val clientFactory: (String, String) -> SumiJobClient = { e, t -> SumiJobClient(e, t) },
    parallel: Int = 2,
    private val patchDecoder: (ByteArray) -> Bitmap? = { BitmapFactory.decodeByteArray(it, 0, it.size) },
    /** P7 phase timestamps (logcat in the app, no-op in tests). */
    private val trace: (String) -> Unit = {},
) {
    private class Job(val key: PageKey, val bytes: () -> ByteArray, visible: Boolean) {
        val out = CompletableDeferred<PageTranslation>()
        val claimed = AtomicBoolean(false)

        @Volatile var visible = visible
    }

    private class Prepared(
        val sha: String,
        val upload: ByteArray,
        val format: String,
        val optionsKey: String,
        val width: Int,
        val height: Int,
        val request: SumiJobRequest,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inflight = ConcurrentHashMap<Pair<Long, Int>, Job>()
    private val visibleQ = Channel<Job>(Channel.UNLIMITED)
    private val backgroundQ = Channel<Job>(Channel.UNLIMITED)
    private val clientLock = Mutex()

    /** P7: just-finished results served from memory while the (SAF, SD card) cache write runs off the swap path. */
    private val recent = object : LinkedHashMap<Pair<Long, Int>, Pair<String, ByteArray>>(8, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Pair<Long, Int>, Pair<String, ByteArray>>) = size > RECENT
    }
    private var client: Pair<String, SumiJobClient>? = null

    init {
        repeat(parallel) {
            scope.launch {
                while (true) {
                    val j = visibleQ.tryReceive().getOrNull() ?: select {
                        visibleQ.onReceive { it }
                        backgroundQ.onReceive { it }
                    }
                    if (!j.claimed.compareAndSet(false, true)) continue
                    val r = try {
                        execute(j.key, j.bytes, if (j.visible) "stream" else "background")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        PageTranslation.Failed(SumiFailure("client", e.message ?: e.javaClass.simpleName), j.key, System.currentTimeMillis())
                    }
                    inflight.remove(j.key.chapterId to j.key.pageIndex, j)
                    j.out.complete(r)
                }
            }
        }
    }

    /** Cheap cache check (local disk only). */
    fun cached(key: PageKey): (() -> InputStream)? {
        synchronized(recent) { recent[key.chapterId to key.pageIndex] }?.takeIf { it.first == optionsKey() }?.let { (_, b) ->
            return { b.inputStream() }
        }
        val e = cache.lookup(key.chapterId, key.pageIndex, optionsKey()) ?: return null
        val f = cache.file(key.chapterId, e) ?: return null
        return { f.openInputStream() }
    }

    /** Request a page; [visibleNow] puts it ahead of prefetches. Deduped per (chapter, page). */
    suspend fun translate(key: PageKey, visibleNow: Boolean, bytes: () -> ByteArray): PageTranslation {
        var created = false
        val j = inflight.computeIfAbsent(key.chapterId to key.pageIndex) {
            created = true
            Job(key, bytes, visibleNow)
        }
        if (created) {
            (if (visibleNow) visibleQ else backgroundQ).trySend(j)
        } else if (visibleNow) {
            promote(j)
        }
        return j.out.await()
    }

    /** P6 pause/cancel: pages of [chapterId] not yet sent are dropped (a page the reader asked for stays). */
    fun dropBackground(chapterId: Long) {
        for ((k, j) in inflight) {
            if (k.first != chapterId || j.visible || !j.claimed.compareAndSet(false, true)) continue
            inflight.remove(k, j)
            j.out.complete(PageTranslation.Failed(SumiFailure("cancelled", "Cancelled"), j.key, System.currentTimeMillis()))
        }
    }

    /** The user is now looking at this page: move a still-queued prefetch to the front. */
    fun promote(chapterId: Long, pageIndex: Int) {
        inflight[chapterId to pageIndex]?.let(::promote)
    }

    private fun promote(j: Job) {
        if (!j.visible && !j.claimed.get()) {
            j.visible = true
            visibleQ.trySend(j)
        }
    }

    /**
     * P5 stream mode: POST (priority "stream") + SSE. Every event is forwarded as soon as it arrives;
     * `done` downloads and caches the final page before [StreamUpdate.Done]. Cancelling the collector
     * cancels the stream and DELETEs the job (refcount -1) unless it already ended.
     */
    fun stream(key: PageKey, visible: Flow<Boolean> = flowOf(true), bytes: () -> ByteArray): Flow<StreamUpdate> = channelFlow {
        val started = System.nanoTime()
        val ms = { (System.nanoTime() - started) / 1_000_000 }
        if (cached(key) != null) {
            send(StreamUpdate.Done(true, ms()))
            return@channelFlow
        }
        var c: SumiJobClient? = null
        var jobId: String? = null
        var terminal = false
        val tag = "p=" + key.pageIndex + " "
        try {
            // P7: a neighbour page (not current) runs as background so it never starves the visible one
            val shown = visible.first()
            val p = prepare(key, bytes, if (shown) "stream" else "background")
            trace(tag + "prepare ms=" + ms() + " bytes=" + p.upload.size)
            val cl = client().also { c = it }
            val up: (Float) -> Unit = { trySend(StreamUpdate.Transfer(true, it)) }
            val down: (Float) -> Unit = { trySend(StreamUpdate.Transfer(false, it)) }
            val st = cl.submit(p.sha, { p.upload }, p.request, confidentPut = !cache.knowsSource(key.chapterId, p.sha), onUpload = up)
            jobId = st.id
            trace(tag + "submitted ms=" + ms() + " state=" + st.state)
            if (st.isTerminal) {
                terminal = true
                send(toUpdate(finish(cl, key, p, st.id, st.state, st.result, st.error, ms, down)))
                return@channelFlow
            }
            if (!shown) {
                // Wait (no polling delay: long-poll) until the page becomes current or the job ends.
                val ended = async {
                    var s = st
                    while (!s.isTerminal) s = cl.jobState(s.id, WAIT_S)
                    s
                }
                val becameVisible = async { visible.first { it } }
                val end = select {
                    ended.onAwait { it }
                    becameVisible.onAwait { null }
                }
                if (end != null) {
                    becameVisible.cancel()
                    terminal = true
                    trace(tag + "background-done ms=" + ms())
                    send(toUpdate(finish(cl, key, p, end.id, end.state, end.result, end.error, ms, down)))
                    return@channelFlow
                }
                ended.cancel()
                trace(tag + "visible ms=" + ms())
            }
            cl.events(st.id, inlineLimit()).collect { ev ->
                when (ev) {
                    is SumiStreamEvent.Snapshot -> {
                        val s = ev.snapshot
                        trace(tag + "snapshot ms=" + ms() + " stage=" + s.stage + " q=" + s.queuePosition)
                        val size = s.size?.takeIf { it.size == 2 && it[0] > 0 && it[1] > 0 }
                        send(
                            StreamUpdate.Snapshot(
                                width = size?.get(0) ?: p.width,
                                height = size?.get(1) ?: p.height,
                                stage = s.stage,
                                queuePosition = s.queuePosition,
                                blocks = s.blocks,
                                patches = s.patches.sortedBy { it.seq }.mapNotNull { decode(cl, it) },
                            ),
                        )
                    }
                    is SumiStreamEvent.Stage -> {
                        trace(tag + "stage ms=" + ms() + " " + ev.stage)
                        send(StreamUpdate.Stage(ev.stage, ev.queuePosition))
                    }
                    is SumiStreamEvent.Blocks -> send(StreamUpdate.Blocks(ev.blocks))
                    is SumiStreamEvent.Patch -> decode(cl, ev.patch)?.let { send(StreamUpdate.Patch(it)) }
                    is SumiStreamEvent.Done -> {
                        terminal = true
                        trace(tag + "sse-done ms=" + ms())
                        send(toUpdate(finish(cl, key, p, st.id, "done", ev.result, null, ms, down)))
                    }
                    is SumiStreamEvent.Failed -> {
                        terminal = true
                        send(toUpdate(finish(cl, key, p, st.id, "failed", null, ev.error, ms)))
                    }
                }
            }
            if (!terminal) {
                send(failed(key, SumiFailure("unreachable", "Stream ended before the page finished", retryable = true)))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SumiException) {
            send(failed(key, e.failure))
        } finally {
            val id = jobId
            val cl = c
            if (id != null && cl != null && !terminal) withContext(NonCancellable) { cl.cancelJob(id) }
        }
    }.flowOn(Dispatchers.IO)

    private fun failed(key: PageKey, f: SumiFailure) =
        StreamUpdate.Failed(PageTranslation.Failed(f, key, System.currentTimeMillis()))

    private fun toUpdate(r: PageTranslation): StreamUpdate = when (r) {
        is PageTranslation.Done -> StreamUpdate.Done(r.fromCache, r.millis)
        is PageTranslation.Failed -> StreamUpdate.Failed(r)
    }

    private suspend fun decode(c: SumiJobClient, p: SumiPatch): TranslationOverlayView.Patch? {
        val rect = SumiEventParser.rect(p.rect) ?: return null
        val inline = p.data?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
        val bytes = inline ?: c.getBlob(p.blob)
        val bmp = patchDecoder(bytes) ?: return null
        return TranslationOverlayView.Patch(p.seq, rect, p.blob, bmp, inline = inline != null)
    }

    private fun inlineLimit(): Long =
        SumiInfoCache.decode(prefs.infoCache.get())?.maxInlineBytes?.takeIf { it > 0 } ?: DEFAULT_INLINE_BYTES

    private fun optionsKey() = TranslationCache.optionsKey(
        prefs.targetLanguage.get(),
        formatName(),
        prefs.compressionQuality.get(),
        prefs.debugBoxes.get(),
    )

    private fun formatName() = when (prefs.compressionFormat.get()) {
        TranslationPreferences.CompressionFormat.JPEG -> "jpeg"
        else -> "webp"
    }

    private suspend fun client(): SumiJobClient = clientLock.withLock {
        val e = prefs.endpoint.get()
        val t = prefs.token.get()
        val id = e + "\u0000" + t
        client?.takeIf { it.first == id }?.second ?: clientFactory(e, t).also { client = id to it }
    }

    private fun prepare(key: PageKey, bytes: () -> ByteArray, priority: String): Prepared {
        val t0 = System.nanoTime()
        val original = bytes()
        val t1 = System.nanoTime()
        val fmt = formatName()
        val q = prefs.compressionQuality.get()
        val upload = when (prefs.compressionFormat.get()) {
            // Auto: smallest of both encodes, still never larger than the original (D9).
            TranslationPreferences.CompressionFormat.AUTO -> listOf("webp", "jpeg")
                .map { UploadRule.choose(original, it, q, encoder) }
                .minBy { it.bytes.size }
            else -> UploadRule.choose(original, fmt, q, encoder)
        }.bytes
        val t2 = System.nanoTime()
        val sha = SumiPositionKeys.sha256Hex(upload)
        trace(
            "p=" + key.pageIndex + " read ms=" + (t1 - t0) / 1_000_000 + " encode ms=" + (t2 - t1) / 1_000_000 +
                " sha ms=" + (System.nanoTime() - t2) / 1_000_000 + " orig=" + original.size + " up=" + upload.size,
        )
        val req = SumiJobRequest(
            image = SumiImageRef(sha),
            options = SumiJobOptions(
                sourceLang = SumiSourceLang.resolve(
                    key.sourceLang,
                    SumiInfoCache.decode(prefs.infoCache.get())?.languages?.source.orEmpty(),
                ),
                targetLang = prefs.targetLanguage.get(),
                format = fmt,
                quality = q,
                debugBoxes = prefs.debugBoxes.get().takeIf { it },
            ),
            context = SumiJobContext(
                position = SumiPositionKeys.position(key.sourceId, key.mangaUrl, key.chapterUrl, key.chapterNumber, key.pageIndex),
                client = "tachiyomisy",
                sourceId = key.sourceId.toString(),
            ),
            priority = priority,
        )
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(upload, 0, upload.size, o)
        return Prepared(sha, upload, fmt, optionsKey(), o.outWidth.coerceAtLeast(0), o.outHeight.coerceAtLeast(0), req)
    }

    private suspend fun finish(
        c: SumiJobClient,
        key: PageKey,
        p: Prepared,
        jobId: String,
        state: String,
        resultSha: String?,
        error: SumiError?,
        millis: () -> Long,
        onDownload: ((Float) -> Unit)? = null,
    ): PageTranslation {
        if (state != "done" || resultSha == null) {
            val f = SumiErrorMapper.fromError(error ?: SumiError("internal", "Job " + state))
            if (f.blacklistsSource) blacklist(key.sourceId)
            return PageTranslation.Failed(f, key, System.currentTimeMillis())
        }
        val t = System.nanoTime()
        val result = c.getBlob(resultSha, onDownload)
        val t2 = System.nanoTime()
        val entry = TranslationCache.Entry(key.pageIndex, p.format, p.sha, jobId, resultSha, p.optionsKey, 0)
        val k = key.chapterId to key.pageIndex
        synchronized(recent) { recent[k] = p.optionsKey to result }
        trace("p=" + key.pageIndex + " result-get ms=" + (t2 - t) / 1_000_000 + " bytes=" + result.size)
        scope.launch {
            val w = System.nanoTime()
            cache.put(key.chapterId, key.mangaId, key.online, entry, result)
            trace("p=" + key.pageIndex + " cache-write ms=" + (System.nanoTime() - w) / 1_000_000 + " (off the swap path)")
        }
        return PageTranslation.Done({ result.inputStream() }, false, millis())
    }

    private suspend fun execute(key: PageKey, bytes: () -> ByteArray, priority: String): PageTranslation {
        val started = System.nanoTime()
        val ms = { (System.nanoTime() - started) / 1_000_000 }
        cached(key)?.let { return PageTranslation.Done(it, true, ms()) }
        return try {
            val p = prepare(key, bytes, priority)
            val c = client()
            // Nothing of this chapter translated yet -> server almost surely lacks the page: confident PUT.
            var st = c.submit(p.sha, { p.upload }, p.request, confidentPut = !cache.knowsSource(key.chapterId, p.sha))
            while (!st.isTerminal) st = c.jobState(st.id, WAIT_S)
            finish(c, key, p, st.id, st.state, st.result, st.error, ms)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SumiException) {
            PageTranslation.Failed(e.failure, key, System.currentTimeMillis())
        }
    }

    companion object {
        private const val WAIT_S = 30
        private const val RECENT = 6
        private const val DEFAULT_INLINE_BYTES = 256L * 1024
    }
}

/** Re-encodes with Android's codecs; null for undecodable input. */
object AndroidEncoder : UploadRule.Encoder {
    override fun encode(original: ByteArray, format: String, quality: Int): ByteArray? {
        val bmp = BitmapFactory.decodeByteArray(original, 0, original.size) ?: return null
        val cf = when (format) {
            "jpeg" -> Bitmap.CompressFormat.JPEG
            else -> if (android.os.Build.VERSION.SDK_INT >= 30) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
        }
        return ByteArrayOutputStream().use { out ->
            bmp.compress(cf, quality.coerceIn(1, 100), out)
            bmp.recycle()
            out.toByteArray()
        }
    }
}
