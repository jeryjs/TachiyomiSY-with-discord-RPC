package eu.kanade.tachiyomi.translation

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga

/** Graph access for code that is not injected (worker, chapter loader, composables); AppGraph extends it. */
interface TranslationGraph {
    val backgroundTranslation: BackgroundTranslation
    val translationStorage: TranslationStorage
}

/** What the chapter button shows. */
sealed interface ChapterTranslationState {
    data object None : ChapterTranslationState
    data object Queued : ChapterTranslationState
    data class Translating(val done: Int, val total: Int) : ChapterTranslationState
    data class Failed(val item: QueuedTranslation) : ChapterTranslationState
    data object Translated : ChapterTranslationState
}

/** Entry point: download hook, manual actions, queue control, chapter state. */
@Inject
@SingleIn(AppScope::class)
class BackgroundTranslation(
    private val context: Context,
    val prefs: TranslationPreferences,
    private val reader: ReaderTranslation,
    private val storage: TranslationStorage,
    private val policy: AutoTranslatePolicy,
    private val downloadPreferences: DownloadPreferences,
    private val getManga: GetManga,
    private val getChapter: GetChapter,
    private val chapters: DownloadedChapters,
    preferenceStore: PreferenceStore,
) {
    val queue = TranslationQueue(
        store = TranslationQueueStore(preferenceStore.getString(Preference.privateKey("pref_translation_queue"), "")),
        chapters = chapters,
        translatePage = { key, bytes -> reader.translator.translate(key, visibleNow = false, bytes = bytes) },
        onTranslated = { t, pages, deleted -> storage.markTranslated(t.chapterId, t.mangaId, pages, deleted) },
        deleteOriginal = { prefs.afterTranslating.get() == TranslationPreferences.AfterTranslating.DELETE_ORIGINAL },
        dropPages = { reader.translator.dropBackground(it) },
    )

    private val hook = DownloadTranslateHook(
        enabled = { prefs.enabled.get() },
        consumeForced = storage::consumeForced,
        policy = { m, lang -> policy.decide(m, lang, AutoTranslateTrigger.DOWNLOAD).translate },
        enqueue = ::enqueue,
    )

    val enabled: Boolean get() = prefs.enabled.get()
    val wifiOnly: Boolean get() = downloadPreferences.downloadOnlyOverWifi.get()
    val isWorkerRunning: Flow<Boolean> get() = TranslationWorker.isRunningFlow(context)

    init {
        // Restored queue (DownloadStore pattern): resume after a restart, off the graph-building thread.
        CoroutineScope(Dispatchers.Default).launch { if (enabled) start() }
    }

    /** Downloader hook: a chapter finished downloading. */
    suspend fun onDownloaded(manga: Manga, chapter: Chapter, sourceLang: String?) {
        hook.onDownloaded(manga, chapter, sourceLang)
    }

    /**
     * Manual "Translate" (ignores filters). A downloaded chapter is queued now; otherwise it is queued
     * when its download finishes (the caller starts the download).
     */
    suspend fun translate(chapterId: Long, downloaded: Boolean) {
        if (!downloaded) {
            storage.markForced(listOf(chapterId))
            return
        }
        val chapter = getChapter.await(chapterId) ?: return
        val manga = getManga.await(chapter.mangaId) ?: return
        enqueue(manga, listOf(chapter))
    }

    fun enqueue(manga: Manga, chapters: List<Chapter>) {
        val tasks = chapters.filterNot { storage.isTranslated(it.id) }
            .map { TranslationTask(manga.id, it.id, manga.title, it.name) }
        if (tasks.isNotEmpty() && queue.enqueue(tasks)) start()
    }

    /** Starts a worker unless the running one will pick the queue up itself. */
    fun start() {
        if (queue.hasPending() && !queue.running.value) TranslationWorker.start(context, wifiOnly)
    }

    fun pause() = TranslationWorker.stop(context)

    fun retry(chapterId: Long) {
        queue.retry(chapterId)
        start()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** "Delete translation": queue entry, partial and finished pages (both stores). */
    fun deleteTranslations(chapterIds: Collection<Long>) {
        queue.remove(chapterIds)
        scope.launch { storage.deleteChapters(chapterIds.map { ref(it) ?: ChapterRef(it, -1) }) }
    }

    private suspend fun ref(chapterId: Long): ChapterRef? {
        val chapter = getChapter.await(chapterId) ?: return null
        val manga = getManga.await(chapter.mangaId) ?: return null
        return ChapterRef(chapterId, manga.id, chapters.chapterPath(manga, chapter))
    }

    /** Stored pages of a chapter whose original was deleted (reader). */
    suspend fun storedPages(chapterId: Long): List<UniFile> = ref(chapterId)?.let(storage.cache::pages).orEmpty()

    /** DownloadManager hook: a deleted chapter loses its translation too. */
    suspend fun onChaptersDeleted(manga: Manga, deleted: List<Chapter>) {
        val ids = storage.originalDeleteGuard.deletable(deleted.map { it.id }).toSet()
        if (ids.isEmpty()) return
        queue.remove(ids)
        storage.deleteChapters(
            deleted.filter { it.id in ids }.map { ChapterRef(it.id, manga.id, chapters.chapterPath(manga, it)) },
        )
    }

    /** DownloadManager hook for an explicit manga delete: every queued and stored translation of it goes. */
    suspend fun onMangaDeleted(manga: Manga) {
        queue.remove(queue.queue.value.filter { it.task.mangaId == manga.id }.map { it.chapterId })
        storage.deleteManga(manga.id, chapters.mangaPath(manga))
    }

    /** DownloadManager.cleanupChapters hook: drop translations of chapters the manga no longer has. */
    suspend fun onCleanup(manga: Manga, allChapters: List<Chapter>): Int {
        val ids = allChapters.mapTo(HashSet()) { it.id }
        queue.remove(queue.queue.value.filter { it.task.mangaId == manga.id && it.chapterId !in ids }.map { it.chapterId })
        return storage.prune(manga.id, chapters.mangaPath(manga), ids)
    }

    /** Advanced "clean up downloads": a manga download dir without a manga also loses its translations. */
    fun onOrphanMangaDir(sourceDir: String, mangaDir: String): Boolean = storage.cache.deleteOrphanMangaDir(sourceDir, mangaDir)

    /** DownloadManager rename hooks: the translation tree follows the download tree. */
    fun onSourceRenamed(oldDir: String, newDir: String) =
        storage.cache.rename(emptyList(), oldDir + TranslationCache.SOURCE_SUFFIX, newDir + TranslationCache.SOURCE_SUFFIX)

    suspend fun onMangaRenamed(manga: Manga, newTitle: String) {
        val from = chapters.mangaPath(manga)
        val to = chapters.mangaPath(manga.copy(ogTitle = newTitle))
        storage.cache.rename(from.dropLast(1), from.last(), to.last())
    }

    /** A chapter renamed while only its translation exists is found later by id (index fallback). */
    suspend fun onChapterRenamed(manga: Manga, old: Chapter, new: Chapter) {
        val from = chapters.chapterPath(manga, old)
        val to = chapters.chapterPath(manga, new)
        storage.cache.rename(from.dropLast(1), from.last(), to.last())
    }

    fun chapterState(chapterId: Long): Flow<ChapterTranslationState> =
        combine(queue.queue, storage.translatedChapters) { q, done ->
            val item = q.find { it.chapterId == chapterId }
            when (val s = item?.state) {
                null -> if (chapterId in done) ChapterTranslationState.Translated else ChapterTranslationState.None
                QueuedTranslation.State.Queued -> ChapterTranslationState.Queued
                is QueuedTranslation.State.Running -> ChapterTranslationState.Translating(s.done, s.total)
                is QueuedTranslation.State.Failed -> ChapterTranslationState.Failed(item)
            }
        }.distinctUntilChanged()

    /** Details text for a failed chapter. */
    fun details(item: QueuedTranslation): String {
        val s = item.state as? QueuedTranslation.State.Failed ?: return ""
        val head = "Chapter: " + item.task.mangaTitle + " - " + item.task.chapterName + "\n" +
            "Failed pages: " + s.failedPages + "\n"
        val f = s.failed ?: return head + "Message: " + s.message
        return head + TranslationErrorDetails.format(f, f.key.sourceId.toString(), reader.serverVersion())
    }
}
