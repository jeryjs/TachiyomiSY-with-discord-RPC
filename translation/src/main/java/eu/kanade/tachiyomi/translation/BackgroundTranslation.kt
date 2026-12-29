package eu.kanade.tachiyomi.translation

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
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

/** What the chapter button shows (D11 revised). */
sealed interface ChapterTranslationState {
    data object None : ChapterTranslationState
    data object Queued : ChapterTranslationState
    data class Translating(val done: Int, val total: Int) : ChapterTranslationState
    data class Failed(val item: QueuedTranslation) : ChapterTranslationState
    data object Translated : ChapterTranslationState
}

/** P6 entry point: download hook, manual actions, queue control, chapter state. */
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
    chapters: DownloadedChapters,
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
        policy = { m, lang -> policy.decide(m, lang).translate },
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
     * Manual "Translate" (ignores filters, D22). A downloaded chapter is queued now; otherwise it is queued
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

    /** "Delete translation": queue entry, partial and finished pages. */
    fun deleteTranslations(chapterIds: Collection<Long>) {
        queue.remove(chapterIds)
        storage.deleteChapters(chapterIds)
    }

    /** DownloadManager hook: a deleted chapter loses its translation too (D10). */
    fun onChaptersDeleted(chapterIds: Collection<Long>) =
        deleteTranslations(storage.originalDeleteGuard.deletable(chapterIds))

    fun onMangaDeleted(mangaId: Long) {
        queue.remove(
            storage.originalDeleteGuard.deletable(
                queue.queue.value.filter { it.task.mangaId == mangaId }.map { it.chapterId },
            ),
        )
        storage.deleteManga(mangaId)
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

    /** D12 details text for a failed chapter. */
    fun details(item: QueuedTranslation): String {
        val s = item.state as? QueuedTranslation.State.Failed ?: return ""
        val head = "Chapter: " + item.task.mangaTitle + " - " + item.task.chapterName + "\n" +
            "Failed pages: " + s.failedPages + "\n"
        val f = s.failed ?: return head + "Message: " + s.message
        return head + TranslationErrorDetails.format(f, f.key.sourceId.toString(), reader.serverVersion())
    }
}
