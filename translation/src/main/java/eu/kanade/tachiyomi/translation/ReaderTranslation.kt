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
 * Reader-side state of one-shot translation (P4): per-chapter on/off (D22 default, reader toggle),
 * per-page "show original", failures for tap-retry / long-press details (D12), visible-page priority.
 * The :app adapter maps ReaderPage <-> [PageKey]; holders re-render when [pageVersion] changes.
 */
@Inject
@SingleIn(AppScope::class)
class ReaderTranslation(
    val prefs: TranslationPreferences,
    storage: TranslationStorage,
    private val languageHint: MangaLanguageHint,
) {
    sealed interface Display {
        data object Original : Display
        data class Translated(val open: () -> InputStream, val fromCache: Boolean, val millis: Long) : Display
        data class Failed(val failed: PageTranslation.Failed) : Display
    }

    val translator by lazy {
        PageTranslator(prefs, storage.cache, blacklist = ::blacklistSource)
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
    private val originals = ConcurrentHashMap.newKeySet<Pair<Long, Int>>()
    private val failures = ConcurrentHashMap<Pair<Long, Int>, PageTranslation.Failed>()

    @Volatile
    private var current: Pair<Long, Int>? = null

    val enabled: Boolean get() = prefs.enabled.get()

    fun pageVersion(chapterId: Long, pageIndex: Int): Flow<Long> = _tick
        .map { (chapterTicks[chapterId] ?: 0L) + (pageTicks[chapterId to pageIndex] ?: 0L) }
        .distinctUntilChanged()

    private fun bump(chapterId: Long, pageIndex: Int? = null) {
        if (pageIndex == null) {
            chapterTicks.merge(chapterId, 1L, Long::plus)
        } else {
            pageTicks.merge(chapterId to pageIndex, 1L, Long::plus)
        }
        _tick.update { it + 1 }
    }

    /** Reader default per manga = the D22 auto-translate filter; the reader toggle wins per chapter. */
    suspend fun decideManga(manga: tachiyomi.domain.manga.model.Manga, sourceLang: String?) {
        if (mangaDefault.containsKey(manga.id)) return
        val hint = runCatching { languageHint.await(manga) }.getOrNull()
        (hint ?: sourceLang)?.let { mangaLang.putIfAbsent(manga.id, it) }
        val on = AutoTranslateFilter.shouldAutoTranslate(
            sourceId = manga.source,
            sourceLang = sourceLang,
            mangaLangHint = hint,
            targetLang = prefs.targetLanguage.get(),
            settings = prefs.autoTranslateSettings(),
        )
        mangaDefault.putIfAbsent(manga.id, on)
    }

    /** Content language for `options.source_lang` (known after [decideManga]). */
    fun contentLang(mangaId: Long): String? = mangaLang[mangaId]

    fun isActive(chapterId: Long, mangaId: Long) =
        enabled && (chapterOn[chapterId] ?: mangaDefault[mangaId] ?: false)

    /** Reader menu: translate chapter (true) / show original chapter (false). */
    fun setChapterActive(chapterId: Long, on: Boolean) {
        chapterOn[chapterId] = on
        originals.removeIf { it.first == chapterId }
        failures.keys.removeIf { it.first == chapterId }
        bump(chapterId)
    }

    fun isPageOriginal(chapterId: Long, pageIndex: Int) = (chapterId to pageIndex) in originals

    fun setPageOriginal(chapterId: Long, pageIndex: Int, original: Boolean) {
        if (original) originals += chapterId to pageIndex else originals -= chapterId to pageIndex
        bump(chapterId, pageIndex)
    }

    fun setCurrent(chapterId: Long, pageIndex: Int) {
        current = chapterId to pageIndex
        translator.promote(chapterId, pageIndex)
    }

    fun failure(chapterId: Long, pageIndex: Int): PageTranslation.Failed? = failures[chapterId to pageIndex]

    /** Tap-retry: true if this page had a translation failure (it re-renders and retries). */
    fun retry(chapterId: Long, pageIndex: Int): Boolean {
        val had = failures.remove(chapterId to pageIndex) != null
        if (had) bump(chapterId, pageIndex)
        return had
    }

    fun wantsTranslation(key: PageKey): Boolean =
        isActive(key.chapterId, key.mangaId) && (key.chapterId to key.pageIndex) !in originals

    /** Local cache hit (no network), or null. */
    fun cachedStream(key: PageKey): (() -> InputStream)? = if (wantsTranslation(key)) translator.cached(key) else null

    suspend fun display(key: PageKey, original: () -> ByteArray): Display {
        val k = key.chapterId to key.pageIndex
        if (!wantsTranslation(key)) return Display.Original
        failures[k]?.let { return Display.Failed(it) }
        return when (val r = translator.translate(key, visibleNow = current == k, bytes = original)) {
            is PageTranslation.Done -> Display.Translated(r.open, r.fromCache, r.millis)
            is PageTranslation.Failed -> {
                failures[k] = r
                Display.Failed(r)
            }
        }
    }

    /** Background prefetch; failures are not recorded (the visible request retries). */
    fun prefetch(key: PageKey, original: () -> ByteArray) {
        if (!wantsTranslation(key) || failures.containsKey(key.chapterId to key.pageIndex)) return
        scope.launch { translator.translate(key, visibleNow = false, bytes = original) }
    }

    /** P5: a streamed page finished (result cached): re-render it, which swaps in the final image. */
    fun refresh(key: PageKey) = bump(key.chapterId, key.pageIndex)

    fun serverVersion(): String? = SumiInfoCache.decode(prefs.infoCache.get())?.server

    private fun blacklistSource(sourceId: Long) {
        prefs.serverFetchBlacklist.set(prefs.serverFetchBlacklist.get() + sourceId.toString())
    }
}

class SumiPageException(val failed: PageTranslation.Failed) :
    Exception("Translation failed (${failed.failure.code}): ${failed.failure.message}")

/** Long-press details text (D12). */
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
