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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Where a page sits; built by the :app adapter from Tachi's chapter/manga. */
data class PageKey(
    val chapterId: Long,
    val pageIndex: Int,
    val online: Boolean,
    val sourceId: Long,
    val mangaUrl: String,
    val chapterUrl: String,
    val chapterNumber: Double,
)

sealed interface PageTranslation {
    data class Done(val file: File, val fromCache: Boolean, val millis: Long) : PageTranslation
    data class Failed(val failure: SumiFailure, val key: PageKey, val atMillis: Long) : PageTranslation
}

/**
 * One-shot page translation (stream:false). Visible pages jump the queue (priority "stream");
 * prefetched pages go "background". At most [parallel] pages in flight, so the GPU queue order
 * on the server mirrors the reader's order.
 */
class PageTranslator(
    private val prefs: TranslationPreferences,
    private val cache: TranslationCache,
    private val blacklist: (Long) -> Unit = {},
    private val encoder: UploadRule.Encoder = AndroidEncoder,
    private val clientFactory: (String, String) -> SumiJobClient = { e, t -> SumiJobClient(e, t) },
    private val parallel: Int = 2,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inflight = ConcurrentHashMap<Pair<Long, Int>, CompletableDeferred<PageTranslation>>()
    private val visible = Channel<Task>(Channel.UNLIMITED)
    private val background = Channel<Task>(Channel.UNLIMITED)
    private val clientLock = Mutex()
    private var client: Pair<String, SumiJobClient>? = null

    private class Task(val key: PageKey, val bytes: () -> ByteArray, val out: CompletableDeferred<PageTranslation>)

    init {
        repeat(parallel) {
            scope.launch {
                while (true) {
                    // Visible first, without starving: poll visible, else wait on either.
                    val t = visible.tryReceive().getOrNull() ?: kotlinx.coroutines.selects.select {
                        visible.onReceive { it }
                        background.onReceive { it }
                    }
                    if (t.out.isCompleted) continue
                    t.out.complete(run(t.key, t.bytes, priority = if (t.out in visibleSet) "stream" else "background"))
                }
            }
        }
    }

    private val visibleSet = ConcurrentHashMap.newKeySet<CompletableDeferred<PageTranslation>>()

    /** Cheap synchronous cache check (no network). */
    fun cached(key: PageKey): File? {
        val e = cache.lookup(key.chapterId, key.pageIndex, optionsKey()) ?: return null
        return cache.file(key.chapterId, e)?.filePath?.let(::File)
    }

    /** Request a page; [visibleNow] bumps it ahead of prefetches. Deduped per (chapter, page). */
    suspend fun translate(key: PageKey, visibleNow: Boolean, bytes: () -> ByteArray): PageTranslation {
        val k = key.chapterId to key.pageIndex
        val d = inflight.computeIfAbsent(k) {
            CompletableDeferred<PageTranslation>().also { d ->
                d.invokeOnCompletion { inflight.remove(k, d); visibleSet.remove(d) }
                val task = Task(key, bytes, d)
                if (visibleNow) visibleSet += d
                (if (visibleNow) visible else background).trySend(task)
            }
        }
        if (visibleNow && visibleSet.add(d)) visible.trySend(Task(key, bytes, d))
        return d.await()
    }

    private fun optionsKey() = TranslationCache.optionsKey(
        prefs.targetLanguage.get(),
        formatName(),
        prefs.compressionQuality.get(),
    )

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

    private suspend fun run(key: PageKey, bytes: () -> ByteArray, priority: String): PageTranslation {
        val started = System.nanoTime()
        fun ms() = (System.nanoTime() - started) / 1_000_000
        cached(key)?.let { return PageTranslation.Done(it, true, ms()) }
        return try {
            val original = bytes()
            val fmt = formatName()
            val q = prefs.compressionQuality.get()
            val upload = when (prefs.compressionFormat.get()) {
                // AUTO: try both, keep smallest (still never larger than the original).
                TranslationPreferences.CompressionFormat.AUTO -> listOf("webp", "jpeg")
                    .map { UploadRule.choose(original, it, q, encoder) }
                    .minBy { it.bytes.size }
                else -> UploadRule.choose(original, fmt, q, encoder)
            }.bytes
            val sha = SumiPositionKeys.sha256Hex(upload)
            val req = SumiJobRequest(
                image = SumiImageRef(sha),
                options = SumiJobOptions(targetLang = prefs.targetLanguage.get(), format = fmt, quality = q),
                context = SumiJobContext(
                    position = SumiPositionKeys.position(key.sourceId, key.mangaUrl, key.chapterUrl, key.chapterNumber, key.pageIndex),
                    client = "tachiyomisy",
                    sourceId = key.sourceId.toString(),
                ),
                priority = priority,
            )
            val c = client()
            // First read of this chapter → server can't have it → confident PUT.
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
            cache.put(key.chapterId, key.online, entry, result)
            val f = cached(key) ?: return PageTranslation.Failed(
                SumiFailure("storage", "Could not write translation"), key, System.currentTimeMillis(),
            )
            PageTranslation.Done(f, false, ms())
        } catch (e: CancellationException) {
            throw e
        } catch (e: SumiException) {
            PageTranslation.Failed(e.failure, key, System.currentTimeMillis())
        } catch (e: Exception) {
            PageTranslation.Failed(SumiFailure("client", e.message ?: e.javaClass.simpleName), key, System.currentTimeMillis())
        }
    }

    companion object {
        private const val WAIT_S = 30
    }
}

/** Re-encodes with Android's codecs; null for undecodable/animated input. */
object AndroidEncoder : UploadRule.Encoder {
    override fun encode(original: ByteArray, format: String, quality: Int): ByteArray? {
        val bmp = BitmapFactory.decodeByteArray(original, 0, original.size) ?: return null
        val cf = when (format) {
            "jpeg" -> Bitmap.CompressFormat.JPEG
            else -> @Suppress("DEPRECATION") if (android.os.Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        }
        return ByteArrayOutputStream().use { out ->
            bmp.compress(cf, quality.coerceIn(1, 100), out)
            bmp.recycle()
            out.toByteArray()
        }
    }
}