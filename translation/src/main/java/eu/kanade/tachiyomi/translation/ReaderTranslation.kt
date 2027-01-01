package eu.kanade.tachiyomi.translation

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.InputStream
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Reader-side state of one-shot translation: per-chapter on/off (default on, reader toggle),
 * per-page override (long-press "Translate page" / "Show original page"), per-manga mode, failures for tap-retry / long-press error details, visible-page priority.
 * The :app adapter maps ReaderPage <-> [PageKey]; holders re-render when [pageVersion] changes.
 */
@Inject
@SingleIn(AppScope::class)
class ReaderTranslation(
    val prefs: TranslationPreferences,
    private val storage: TranslationStorage,
    private val policy: AutoTranslatePolicy,
    /** Downloaded chapter dirs of the translation tree (keys of locally read chapters). */
    val downloaded: DownloadedChapters,
) {
    sealed interface Display {
        data object Original : Display
        data class Translated(val open: () -> InputStream, val fromCache: Boolean, val millis: Long, val partial: Boolean = false) : Display
        data class Failed(val failed: PageTranslation.Failed) : Display
    }

    val translator by lazy {
        PageTranslator(prefs, storage.cache, blacklist = ::blacklistSource, trace = { android.util.Log.i("TranslationPhase", it) })
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _tick = MutableStateFlow(0L)

    /** Changes on every toggle/retry; UI state (menu button) can observe it. */
    val tick: StateFlow<Long> = _tick.asStateFlow()
    private val chapterTicks = ConcurrentHashMap<Long, Long>()
    private val pageTicks = ConcurrentHashMap<Pair<Long, Int>, Long>()
    private val chapterOn = ConcurrentHashMap<Long, Boolean>()
    private val mangaDefault = ConcurrentHashMap<Long, Boolean>()
    private val mangaLang = ConcurrentHashMap<Long, String>()
    private val pageOverride = ConcurrentHashMap<Pair<Long, Int>, Boolean>()
    private val mangaPaths = ConcurrentHashMap<Long, List<String>>()

    /** Bumped when the per-manga mode changes: every page re-renders. */
    @Volatile
    private var epoch = 0L
    private val failures = ConcurrentHashMap<Pair<Long, Int>, PageTranslation.Failed>()

    private val currentFlow = MutableStateFlow<Pair<Long, Int>?>(null)
    private val current: Pair<Long, Int>? get() = currentFlow.value

    /** true while [key] is the page the reader shows (drives stream vs background priority). */
    fun visibleFlow(key: PageKey): Flow<Boolean> =
        currentFlow.map { isVisible(it, key) }.distinctUntilChanged()

    /** Visible = the current page, or any page of a chapter none of whose pages was selected yet (opening). */
    internal fun isVisible(cur: Pair<Long, Int>?, key: PageKey) =
        cur == null || cur.first != key.chapterId || cur.second == key.pageIndex

    val enabled: Boolean get() = prefs.enabled.get()

    fun pageVersion(chapterId: Long, pageIndex: Int): Flow<Long> = _tick
        .map { epoch + (chapterTicks[chapterId] ?: 0L) + (pageTicks[chapterId to pageIndex] ?: 0L) }
        .distinctUntilChanged()

    private fun bump(chapterId: Long, pageIndex: Int? = null) {
        if (pageIndex == null) {
            chapterTicks.merge(chapterId, 1L, Long::plus)
        } else {
            pageTicks.merge(chapterId to pageIndex, 1L, Long::plus)
        }
        _tick.update { it + 1 }
    }

    /** Reader default per manga = [AutoTranslatePolicy]; the reader toggle wins per chapter. */
    suspend fun decideManga(manga: tachiyomi.domain.manga.model.Manga, sourceLang: String?, modeMangaId: Long = manga.id) {
        mangaPaths.getOrPut(manga.id) { downloaded.mangaPath(manga) }
        if (mangaDefault.containsKey(manga.id)) return
        val d = policy.decide(manga, sourceLang, AutoTranslateTrigger.READING, modeMangaId)
        d.contentLang?.let { mangaLang.putIfAbsent(manga.id, it) }
        if (mangaDefault.putIfAbsent(manga.id, d.translate) == null) _tick.update { it + 1 }
    }

    /** Reader settings sheet: per-manga Default/On/Off. Resets this session's toggles. */
    fun setMangaMode(mangaId: Long, mode: MangaTranslateMode) {
        prefs.mangaMode(mangaId).set(mode)
        mangaDefault.clear()
        chapterOn.clear()
        pageOverride.clear()
        failures.clear()
        epoch++
        _tick.update { it + 1 }
    }

    /** Translation tree dir of a locally read chapter (known after [decideManga]). */
    fun chapterPath(mangaId: Long, chapter: tachiyomi.domain.chapter.model.Chapter): List<String>? =
        mangaPaths[mangaId]?.plus(downloaded.chapterDirName(chapter))

    /** Content language for `options.source_lang` (known after [decideManga]). */
    fun contentLang(mangaId: Long): String? = mangaLang[mangaId]

    fun isActive(chapterId: Long, mangaId: Long) =
        enabled && (chapterOn[chapterId] ?: mangaDefault[mangaId] ?: false)

    /** Reader menu: translate chapter (true) / show original chapter (false). */
    fun setChapterActive(chapterId: Long, on: Boolean) {
        chapterOn[chapterId] = on
        pageOverride.keys.removeIf { it.first == chapterId }
        failures.keys.removeIf { it.first == chapterId }
        bump(chapterId)
    }

    /** Whether this page shows (or is getting) a translation: its long-press override, else the chapter state. */
    fun isPageTranslated(chapterId: Long, mangaId: Long, pageIndex: Int) =
        enabled && (pageOverride[chapterId to pageIndex] ?: isActive(chapterId, mangaId))

    /** Page long-press: "Translate page" works regardless of filters and the bottom-bar button. */
    fun setPageTranslated(chapterId: Long, pageIndex: Int, translated: Boolean) {
        pageOverride[chapterId to pageIndex] = translated
        bump(chapterId, pageIndex)
    }

    fun setCurrent(chapterId: Long, pageIndex: Int) {
        currentFlow.value = chapterId to pageIndex
        translator.promote(chapterId, pageIndex)
    }

    fun failure(chapterId: Long, pageIndex: Int): PageTranslation.Failed? = failures[chapterId to pageIndex]

    /** Tap-retry: true if this page had a translation failure (it re-renders and retries). */
    fun retry(chapterId: Long, pageIndex: Int): Boolean {
        val had = failures.remove(chapterId to pageIndex) != null
        if (had) bump(chapterId, pageIndex)
        return had
    }

    /** A chapter whose original was deleted already shows its translated pages. */
    fun wantsTranslation(key: PageKey): Boolean =
        isPageTranslated(key.chapterId, key.mangaId, key.pageIndex) && !storage.isOriginalDeleted(key.chapterId)

    /** The partial result that just finished streaming for [key] (once), or null. */
    fun partialStream(key: PageKey): (() -> InputStream)? = if (wantsTranslation(key)) translator.takePartial(key) else null

    /** Local cache hit (no network), or null. */
    fun cachedStream(key: PageKey): (() -> InputStream)? = if (wantsTranslation(key)) translator.cached(key) else null

    suspend fun display(key: PageKey, original: () -> ByteArray): Display {
        val k = key.chapterId to key.pageIndex
        if (!wantsTranslation(key)) return Display.Original
        failures[k]?.let { return Display.Failed(it) }
        return when (val r = translator.translate(key, visibleNow = current == k, bytes = original)) {
            is PageTranslation.Done -> Display.Translated(r.open, r.fromCache, r.millis, r.partial)
            is PageTranslation.Failed -> {
                failures[k] = r
                Display.Failed(r)
            }
        }
    }

    /** Background prefetch; failures are not recorded (the visible request retries). */
    fun prefetch(key: PageKey, original: () -> ByteArray) {
        if (!wantsTranslation(key) || failures.containsKey(key.chapterId to key.pageIndex)) return
        // the cache check reads storage (SAF): never on the main thread. translate() joins a page in flight.
        scope.launch { if (translator.cached(key) == null) translator.translate(key, visibleNow = false, bytes = original) }
    }

    /** A streamed page finished (result cached): re-render it, which swaps in the final image. */
    fun refresh(key: PageKey) = bump(key.chapterId, key.pageIndex)

    fun serverVersion(): String? = SumiInfoCache.decode(prefs.infoCache.get())?.server

    private fun blacklistSource(sourceId: Long) {
        prefs.serverFetchBlacklist.set(prefs.serverFetchBlacklist.get() + sourceId.toString())
    }
}

class TranslationPageException(val failed: PageTranslation.Failed) :
    Exception("Translation failed (${failed.failure.code}): ${failed.failure.message}")

/** Long-press details text. */
object TranslationErrorDetails {
    fun format(failed: PageTranslation.Failed, sourceName: String, serverVersion: String?): String {
        val f = failed.failure
        return buildString {
            appendLine("Stage: ${f.stage ?: "-"}")
            appendLine("Error: ${f.code}${f.httpStatus?.let { " (HTTP $it)" } ?: ""}")
            appendLine("Message: ${f.message}")
            appendLine("Source: $sourceName (${failed.key.sourceId})")
            appendLine("Page: ${failed.key.pageIndex + 1}")
            appendLine("Request id: ${f.requestId ?: "-"}")
            appendLine("Time: ${Instant.ofEpochMilli(failed.atMillis)}")
            append("Server: ${serverVersion ?: "-"}")
        }
    }
}
