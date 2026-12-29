package eu.kanade.tachiyomi.translation

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.InputStream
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

/**
 * One-shot page translation (stream:false). Visible pages jump the local queue and are sent with
 * priority "stream"; prefetches go "background". At most [parallel] pages in flight, so the server's
 * GPU queue mirrors the reader's order. One job per (chapter, page); a job runs at most once.
 */
class PageTranslator(
    private val prefs: TranslationPreferences,
    private val cache: TranslationCache,
    private val blacklist: (Long) -> Unit = {},
    private val encoder: UploadRule.Encoder = AndroidEncoder,
    private val clientFactory: (String, String) -> SumiJobClient = { e, t -> SumiJobClient(e, t) },
    parallel: Int = 2,
) {
    private class Job(val key: PageKey, val bytes: () -> ByteArray, visible: Boolean) {
        val out = CompletableDeferred<PageTranslation>()
        val claimed = AtomicBoolean(false)

        @Volatile var visible = visible
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inflight = ConcurrentHashMap<Pair<Long, Int>, Job>()
    private val visibleQ = Channel<Job>(Channel.UNLIMITED)
    private val backgroundQ = Channel<Job>(Channel.UNLIMITED)
    private val clientLock = Mutex()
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

    private fun optionsKey() = TranslationCache.optionsKey(prefs.targetLanguage.get(), formatName(), prefs.compressionQuality.get())

    private fun formatName() = when (prefs.compressionFormat.get()) {
        TranslationPreferences.CompressionFormat.JPEG -> "jpeg"
        else -> "webp"
    }

    private suspend fun client(): SumiJobClient = clientLock.withLock {
        val e = prefs.endpoint.get()
        val t = prefs.token.get()
        val id = "$e\u0000$t"
        client?.takeIf { it.first == id }?.second ?: clientFactory(e, t).also { client = id to it }
    }

    private suspend fun execute(key: PageKey, bytes: () -> ByteArray, priority: String): PageTranslation {
        val started = System.nanoTime()
        fun ms() = (System.nanoTime() - started) / 1_000_000
        cached(key)?.let { return PageTranslation.Done(it, true, ms()) }
        return try {
            val original = bytes()
            val fmt = formatName()
            val q = prefs.compressionQuality.get()
            val upload = when (prefs.compressionFormat.get()) {
                // Auto: smallest of both encodes, still never larger than the original (D9).
                TranslationPreferences.CompressionFormat.AUTO -> listOf("webp", "jpeg")
                    .map { UploadRule.choose(original, it, q, encoder) }
                    .minBy { it.bytes.size }
                else -> UploadRule.choose(original, fmt, q, encoder)
            }.bytes
            val sha = SumiPositionKeys.sha256Hex(upload)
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
                ),
                context = SumiJobContext(
                    position = SumiPositionKeys.position(key.sourceId, key.mangaUrl, key.chapterUrl, key.chapterNumber, key.pageIndex),
                    client = "tachiyomisy",
                    sourceId = key.sourceId.toString(),
                ),
                priority = priority,
            )
            val c = client()
            // Nothing of this chapter translated yet -> server almost surely lacks the page: confident PUT.
            val confident = !cache.hasChapter(key.chapterId)
            var st = c.submit(sha, { upload }, req, confidentPut = confident)
            while (!st.isTerminal) st = c.jobState(st.id, WAIT_S)
            val resultSha = st.result
            if (st.state != "done" || resultSha == null) {
                val f = SumiErrorMapper.fromError(st.error ?: SumiError("internal", "Job ${st.state}"))
                if (f.blacklistsSource) blacklist(key.sourceId)
                return PageTranslation.Failed(f, key, System.currentTimeMillis())
            }
            val result = c.getBlob(resultSha)
            val entry = TranslationCache.Entry(key.pageIndex, fmt, sha, st.id, resultSha, optionsKey(), 0)
            cache.put(key.chapterId, key.mangaId, key.online, entry, result)
            val f = cached(key) ?: return PageTranslation.Failed(
                SumiFailure("storage", "Could not write translation"),
                key,
                System.currentTimeMillis(),
            )
            PageTranslation.Done(f, false, ms())
        } catch (e: CancellationException) {
            throw e
        } catch (e: SumiException) {
            PageTranslation.Failed(e.failure, key, System.currentTimeMillis())
        }
    }

    companion object {
        private const val WAIT_S = 30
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
