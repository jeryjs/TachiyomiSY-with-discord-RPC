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
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.delay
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
import kotlinx.coroutines.withTimeoutOrNull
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
    /** Downloaded chapter dir under the downloads root (DownloadProvider names); null = online cache. */
    val path: List<String>?,
    val sourceId: Long,
    val mangaUrl: String,
    val chapterUrl: String,
    val chapterNumber: Double,
    /** Content language hint (manga metadata or source lang); resolved against /v1/info. */
    val sourceLang: String? = null,
) {
    val ref: ChapterRef get() = ChapterRef(chapterId, mangaId, path)
}

sealed interface PageTranslation {
    /** [open] reads through the storage provider (SAF/SD card safe); never a raw File. */
    // partial: some lines stayed untranslated; shown once, never cached
    data class Done(val open: () -> InputStream, val fromCache: Boolean, val millis: Long, val partial: Boolean = false) : PageTranslation
    data class Failed(val failure: SumiFailure, val key: PageKey, val atMillis: Long) : PageTranslation
}

/** Stream-mode updates; patches are already decoded off the main thread. */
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
    data class Done(val fromCache: Boolean, val millis: Long, val partial: Boolean = false) : StreamUpdate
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
    // prepareToDraw starts the GPU upload off the main thread (no upload stall on first draw)
    private val patchDecoder: (ByteArray) -> Bitmap? = { BitmapFactory.decodeByteArray(it, 0, it.size)?.apply { prepareToDraw() } },
    /** Phase timestamps (logcat in the app, no-op in tests). */
    private val trace: (String) -> Unit = {},
    /** Image size of the upload (Android decoder in the app, injectable for JVM tests). */
    private val bounds: (ByteArray) -> Pair<Int, Int> = ::androidBounds,
) {
    /** One page in flight, shared by the reader stream, prefetches and one-shot requests (dedupe). */
    private class Job(val key: PageKey, val bytes: () -> ByteArray, visible: Boolean) {
        val out = CompletableDeferred<PageTranslation>()

        /** The server job once submitted: a later stream attaches to it instead of submitting again. */
        val submitted = CompletableDeferred<Pair<SumiJobClient, String>>()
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
        /** The chapter's cache epoch when the work started: a delete meanwhile drops the result. */
        val epoch: Int,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inflight = ConcurrentHashMap<Pair<Long, Int>, Job>()
    private val visibleQ = Channel<Job>(Channel.UNLIMITED)
    private val backgroundQ = Channel<Job>(Channel.UNLIMITED)
    private val clientLock = Mutex()

    /** Partial results kept for the one re-render after done; never written to the cache. */
    private val partials = LinkedHashMap<Pair<Long, Int>, Pair<String, ByteArray>>()

    /** Just-finished results served from memory while the (SAF, SD card) cache write runs off the swap path. */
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
                        execute(j, if (j.visible) "stream" else "background")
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

    /**
     * A partial result just finished for [key], handed out once (the re-render right after `done`).
     * Any later view asks the server again, which reruns partial jobs.
     */
    fun takePartial(key: PageKey): (() -> InputStream)? =
        synchronized(partials) { partials.remove(key.chapterId to key.pageIndex) }
            ?.takeIf { it.first == optionsKey() }
            ?.let { (_, b) -> { b.inputStream() } }

    /** Cheap cache check (local disk only). */
    fun cached(key: PageKey): (() -> InputStream)? {
        synchronized(recent) { recent[key.chapterId to key.pageIndex] }?.takeIf { it.first == optionsKey() }?.let { (_, b) ->
            return { b.inputStream() }
        }
        val e = cache.lookup(key.ref, key.pageIndex, optionsKey()) ?: return null
        val f = cache.file(key.ref, e) ?: return null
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

    /** Pause/cancel: pages of [chapterId] not yet sent are dropped (a page the reader asked for stays). */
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
     * Stream mode: POST (priority "stream") + SSE. Every event is forwarded as soon as it arrives;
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
        // one job per page. A page already in flight (prefetch, another holder) is followed, not re-sent.
        val k = key.chapterId to key.pageIndex
        val shown = visible.first()
        var mine: Job? = null
        var tries = 0
        while (mine == null) {
            var created = false
            val j = inflight.computeIfAbsent(k) {
                created = true
                Job(key, bytes, shown).also { it.claimed.set(true) }
            }
            // a prefetch no worker has picked up yet is taken over here (no wait behind busy workers)
            if (created || j.claimed.compareAndSet(false, true)) {
                mine = j
            } else if (attach(j, shown, ms, last = ++tries >= MAX_ATTACH)) {
                return@channelFlow
            } else {
                // the owner was cancelled or stalled: drop it and run our own job
                inflight.remove(k, j)
            }
        }
        val owned = mine
        var result: PageTranslation? = null
        fun own(r: PageTranslation): StreamUpdate {
            result = r
            return toUpdate(r)
        }
        var c: SumiJobClient? = null
        var jobId: String? = null
        var terminal = false
        val tag = "p=" + key.pageIndex + " "
        try {
            // a neighbour page (not current) runs as background so it never starves the visible one
            val p = prepare(key, bytes, if (shown) "stream" else "background")
            trace(tag + "prepare ms=" + ms() + " bytes=" + p.upload.size)
            val cl = client().also { c = it }
            val up: (Float) -> Unit = { trySend(StreamUpdate.Transfer(true, it)) }
            val down: (Float) -> Unit = { trySend(StreamUpdate.Transfer(false, it)) }
            val st = cl.submit(p.sha, { p.upload }, p.request, confidentPut = !cache.knowsSource(key.ref, p.sha), onUpload = up)
            jobId = st.id
            owned.submitted.complete(cl to st.id)
            trace(tag + "submitted ms=" + ms() + " state=" + st.state)
            if (st.isTerminal) {
                terminal = true
                send(own(finish(cl, key, p, st.id, st.state, st.result, st.error, ms, down, st.partial)))
                return@channelFlow
            }
            if (!shown) {
                // Wait (no polling delay: long-poll) until the page becomes current or the job ends.
                val ended = async { poll(cl, st, p) { jobId = it } }
                val becameVisible = async { visible.first { it } }
                val end = select {
                    ended.onAwait { it }
                    becameVisible.onAwait { null }
                }
                if (end != null) {
                    becameVisible.cancel()
                    terminal = true
                    trace(tag + "background-done ms=" + ms())
                    send(own(finish(cl, key, p, end.id, end.state, end.result, end.error, ms, down, end.partial)))
                    return@channelFlow
                }
                ended.cancel()
                trace(tag + "visible ms=" + ms())
            }
            // a restarted server forgot the job -> submit again once (same sha/options) and keep streaming
            val resubmit: suspend () -> String = { cl.submit(p.sha, { p.upload }, p.request, confidentPut = false).id.also { jobId = it } }
            cl.events(st.id, inlineLimit(), resubmit, onPoll = { trace(tag + "sse-timeout long-poll ms=" + ms()) }).collect { ev ->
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
                        send(own(finish(cl, key, p, jobId ?: st.id, "done", ev.result, null, ms, down, ev.partial)))
                    }
                    is SumiStreamEvent.Failed -> {
                        terminal = true
                        send(own(finish(cl, key, p, jobId ?: st.id, "failed", null, ev.error, ms)))
                    }
                }
            }
            if (!terminal) {
                send(own(PageTranslation.Failed(SumiFailure("unreachable", "Stream ended before the page finished", retryable = true), key, System.currentTimeMillis())))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SumiException) {
            send(own(PageTranslation.Failed(e.failure, key, System.currentTimeMillis())))
        } finally {
            val id = jobId
            val cl = c
            if (id != null && cl != null && !terminal) withContext(NonCancellable) { cl.cancelJob(id) }
            owned.out.complete(result ?: PageTranslation.Failed(SumiFailure("cancelled", "Cancelled"), key, System.currentTimeMillis()))
            inflight.remove(k, owned)
        }
    }.flowOn(Dispatchers.IO)

    /**
     * [j] is already in flight (background prefetch or another holder): promote it when shown and
     * follow its server job over SSE (the server dedupes by job id and promotes on attach). The result is
     * downloaded once, by the owner; this never submits, uploads, downloads or cancels.
     * returns false (caller runs its own job) when the owner was cancelled or makes no progress for
     * [OWNER_STALL_MS]; on the [last] attempt it waits like before and always returns true.
     */
    private suspend fun ProducerScope<StreamUpdate>.attach(j: Job, shown: Boolean, ms: () -> Long, last: Boolean): Boolean {
        val tag = "p=" + j.key.pageIndex + " "
        val stall = if (last) Long.MAX_VALUE else OWNER_STALL_MS
        if (shown) promote(j)
        trace(tag + "attach ms=" + ms() + " sent=" + j.submitted.isCompleted)
        withTimeoutOrNull(stall) {
            select {
                j.submitted.onAwait { }
                j.out.onAwait { }
            }
        }
        if (!j.submitted.isCompleted && !j.out.isCompleted) {
            trace(tag + "attach owner-stall (not submitted) ms=" + ms())
            return false
        }
        val sub = if (j.out.isCompleted) null else j.submitted.await()
        if (sub != null) {
            val (cl, id) = sub
            try {
                cl.events(id, inlineLimit()).collect { ev ->
                    when (ev) {
                        is SumiStreamEvent.Snapshot -> {
                            val s = ev.snapshot
                            val size = s.size?.takeIf { it.size == 2 && it[0] > 0 && it[1] > 0 } ?: return@collect
                            send(
                                StreamUpdate.Snapshot(
                                    width = size[0],
                                    height = size[1],
                                    stage = s.stage,
                                    queuePosition = s.queuePosition,
                                    blocks = s.blocks,
                                    patches = s.patches.sortedBy { it.seq }.mapNotNull { decode(cl, it) },
                                ),
                            )
                        }
                        is SumiStreamEvent.Stage -> send(StreamUpdate.Stage(ev.stage, ev.queuePosition))
                        is SumiStreamEvent.Blocks -> send(StreamUpdate.Blocks(ev.blocks))
                        is SumiStreamEvent.Patch -> decode(cl, ev.patch)?.let { send(StreamUpdate.Patch(it)) }
                        // The owner long-polls the same job and downloads the result once
                        is SumiStreamEvent.Done, is SumiStreamEvent.Failed -> Unit
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SumiException) {
                trace(tag + "attach-stream " + e.failure.code + " (owner decides)")
            }
        }
        val r = withTimeoutOrNull(stall) { j.out.await() }
        if (r == null) {
            trace(tag + "attach owner-stall (no result) ms=" + ms())
            return false
        }
        if (!last && r is PageTranslation.Failed && r.failure.code == "cancelled") {
            trace(tag + "attach owner-cancelled ms=" + ms())
            return false
        }
        send(toUpdate(r))
        trace(tag + "attach-done ms=" + ms())
        return true
    }

    /**
     * long-poll until terminal, surviving a server restart: backoff on unreachable/timeout, and one
     * resubmit (same sha/options) when the server no longer knows the job. [onId] gets a new job id.
     */
    private suspend fun poll(c: SumiJobClient, first: SumiJobState, p: Prepared, onId: (String) -> Unit = {}): SumiJobState {
        var s = first
        var drops = 0
        var resubmitted = false
        while (!s.isTerminal) {
            s = try {
                c.jobState(s.id, WAIT_S).also { drops = 0 }
            } catch (e: SumiException) {
                when {
                    e.failure.code == "not_found" && !resubmitted -> {
                        resubmitted = true
                        c.submit(p.sha, { p.upload }, p.request, confidentPut = false).also { onId(it.id) }
                    }
                    e.failure.code in POLL_RETRY && ++drops <= POLL_MAX_RETRIES -> {
                        delay(minOf(POLL_BASE_MS shl (drops - 1), POLL_MAX_MS))
                        s
                    }
                    else -> throw e
                }
            }
        }
        return s
    }

    private fun failed(key: PageKey, f: SumiFailure) =
        StreamUpdate.Failed(PageTranslation.Failed(f, key, System.currentTimeMillis()))

    private fun toUpdate(r: PageTranslation): StreamUpdate = when (r) {
        is PageTranslation.Done -> StreamUpdate.Done(r.fromCache, r.millis, r.partial)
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
        sentInstructions().orEmpty(),
        sentVision() == true,
    )

    /** Instructions as sent: trimmed, only when the server honours them (else null = omitted). */
    private fun sentInstructions(): String? {
        val info = SumiInfoCache.decode(prefs.infoCache.get()) ?: return null
        if (!info.supportsInstructions) return null
        return prefs.instructions.get().trim().take(MAX_INSTRUCTIONS).ifEmpty { null }
    }

    /** Page image: sent only when on and advertised. */
    private fun sentVision(): Boolean? {
        val info = SumiInfoCache.decode(prefs.infoCache.get()) ?: return null
        return (info.supportsPageImage && prefs.sendPageImage.get()).takeIf { it }
    }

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
        val epoch = cache.epoch(key.chapterId)
        val t0 = System.nanoTime()
        val original = bytes()
        val t1 = System.nanoTime()
        val fmt = formatName()
        val q = prefs.compressionQuality.get()
        val upload = when (prefs.compressionFormat.get()) {
            // Auto: smallest of both encodes, still never larger than the original.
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
        val info = SumiInfoCache.decode(prefs.infoCache.get())
        val req = SumiJobRequest(
            image = SumiImageRef(sha),
            options = SumiJobOptions(
                sourceLang = SumiSourceLang.resolve(key.sourceLang, info?.languages?.source.orEmpty()),
                targetLang = SumiTargetLang.resolve(
                    prefs.targetLanguage.get(),
                    info?.languages?.target.orEmpty(),
                    info?.defaults?.targetLang,
                ),
                format = fmt,
                quality = q,
                debugBoxes = prefs.debugBoxes.get().takeIf { it },
                instructions = sentInstructions(),
                vision = sentVision(),
            ),
            context = SumiJobContext(
                position = SumiPositionKeys.position(key.sourceId, key.mangaUrl, key.chapterUrl, key.chapterNumber, key.pageIndex),
                depth = ContextDepth.resolve(prefs.contextDepth.get(), SumiInfoCache.decode(prefs.infoCache.get())),
                client = "tachiyomisy",
                sourceId = key.sourceId.toString(),
            ),
            priority = priority,
        )
        val (w, h) = bounds(upload)
        return Prepared(sha, upload, fmt, optionsKey(), w, h, req, epoch)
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
        partial: Boolean = false,
    ): PageTranslation {
        if (state != "done" || resultSha == null) {
            val f = SumiErrorMapper.fromError(error ?: SumiError("internal", "Job " + state))
            if (f.blacklistsSource) blacklist(key.sourceId)
            return PageTranslation.Failed(f, key, System.currentTimeMillis())
        }
        val t = System.nanoTime()
        val result = c.getBlob(resultSha, onDownload)
        val t2 = System.nanoTime()
        trace("p=" + key.pageIndex + " result-get ms=" + (t2 - t) / 1_000_000 + " bytes=" + result.size)
        if (partial) {
            // Some text was left untranslated: show it, but keep it out of every cache so the next
            // view asks again (the server reruns partial jobs instead of reusing them).
            trace("p=" + key.pageIndex + " partial result, not cached")
            synchronized(partials) {
                partials[key.chapterId to key.pageIndex] = p.optionsKey to result
                while (partials.size > MAX_PARTIALS) partials.remove(partials.keys.first())
            }
            return PageTranslation.Done({ result.inputStream() }, false, millis(), partial = true)
        }
        val entry = TranslationCache.Entry(key.pageIndex, p.format, p.sha, jobId, resultSha, p.optionsKey, 0)
        val k = key.chapterId to key.pageIndex
        synchronized(recent) { recent[k] = p.optionsKey to result }
        scope.launch {
            val w = System.nanoTime()
            cache.put(key.ref, entry, result, p.epoch)
            trace("p=" + key.pageIndex + " cache-write ms=" + (System.nanoTime() - w) / 1_000_000 + " (off the swap path)")
        }
        return PageTranslation.Done({ result.inputStream() }, false, millis())
    }

    private suspend fun execute(j: Job, priority: String): PageTranslation {
        val key = j.key
        val bytes = j.bytes
        val started = System.nanoTime()
        val ms = { (System.nanoTime() - started) / 1_000_000 }
        cached(key)?.let { return PageTranslation.Done(it, true, ms()) }
        return try {
            val p = prepare(key, bytes, priority)
            val c = client()
            // Nothing of this chapter translated yet -> server almost surely lacks the page: confident PUT.
            var st = c.submit(p.sha, { p.upload }, p.request, confidentPut = !cache.knowsSource(key.ref, p.sha))
            j.submitted.complete(c to st.id)
            st = poll(c, st, p)
            finish(c, key, p, st.id, st.state, st.result, st.error, ms, partial = st.partial)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SumiException) {
            PageTranslation.Failed(e.failure, key, System.currentTimeMillis())
        }
    }

    companion object {
        private const val WAIT_S = 30

        /** An attached waiter gives up on an owner without progress after this long. */
        internal var OWNER_STALL_MS = 30_000L
        private const val MAX_ATTACH = 2
        private const val MAX_PARTIALS = 4
        private val POLL_RETRY = SumiNetErrors.TRANSIENT
        private const val POLL_MAX_RETRIES = 25
        private const val POLL_BASE_MS = 250L
        private const val POLL_MAX_MS = 1_000L
        private const val RECENT = 6
        private const val DEFAULT_INLINE_BYTES = 256L * 1024
    }
}

private fun androidBounds(bytes: ByteArray): Pair<Int, Int> {
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
    return o.outWidth.coerceAtLeast(0) to o.outHeight.coerceAtLeast(0)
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
