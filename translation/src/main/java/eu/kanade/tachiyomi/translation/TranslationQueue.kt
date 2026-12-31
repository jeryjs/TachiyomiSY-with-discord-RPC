package eu.kanade.tachiyomi.translation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.io.InputStream
import java.util.concurrent.atomic.AtomicInteger

/** One queued chapter (persisted). */
@Serializable
data class TranslationTask(
    val mangaId: Long,
    val chapterId: Long,
    val mangaTitle: String = "",
    val chapterName: String = "",
)

data class QueuedTranslation(val task: TranslationTask, val state: State = State.Queued) {
    val chapterId: Long get() = task.chapterId

    sealed interface State {
        data object Queued : State
        data class Running(val done: Int, val total: Int) : State

        /** [failed]: first failed page (Details); null when the chapter itself could not be opened. */
        data class Failed(val failed: PageTranslation.Failed?, val message: String, val failedPages: Int = 0) : State
    }
}

/** Downloaded chapter access for the queue; implemented in :app (download types live there). */
interface DownloadedChapters {
    class Opened(
        val manga: Manga,
        val chapter: Chapter,
        val sourceLang: String?,
        /** Page streams in reading order (same order as the reader); safe to call concurrently. */
        val pages: List<() -> InputStream>,
        val close: () -> Unit = {},
    )

    suspend fun open(mangaId: Long, chapterId: Long): Opened?

    /** Deletes only the downloaded source pages (never translations); true if they are gone. */
    suspend fun deleteOriginal(mangaId: Long, chapterId: Long): Boolean

    /** Translation tree dir of a manga: `<Source>.translation/<Manga>` (DownloadProvider names). */
    suspend fun mangaPath(manga: Manga): List<String>

    /** Chapter dir name inside [mangaPath]; always a folder, also when the download is a CBZ. */
    fun chapterDirName(chapter: Chapter): String
}

/** `<Source>.translation/<Manga>/<Chapter>`, mirroring `downloads/<Source>/<Manga>/<Chapter>`. */
suspend fun DownloadedChapters.chapterPath(manga: Manga, chapter: Chapter): List<String> =
    mangaPath(manga) + chapterDirName(chapter)

/**
 * Background queue, the translation twin of the downloader queue: ordered, persisted, one chapter at
 * a time. A chapter's pages go to [translatePage] together; the page translator caps requests in flight
 * (priority background) and lets reader pages jump ahead. A chapter counts as translated only when every
 * page succeeded; only then may its original be deleted (never replace a good page with a worse one).
 */
class TranslationQueue(
    private val store: TranslationQueueStore,
    private val chapters: DownloadedChapters,
    private val translatePage: suspend (PageKey, () -> ByteArray) -> PageTranslation,
    /** Called once every page is stored, then again with originalDeleted=true if the original was deleted. */
    private val onTranslated: suspend (TranslationTask, pages: Int, originalDeleted: Boolean) -> Unit,
    private val deleteOriginal: () -> Boolean,
    /** Drops this chapter's pages that have not been sent yet (pause / cancel). */
    private val dropPages: (chapterId: Long) -> Unit = {},
) {
    private val lock = Any()
    private val _queue = MutableStateFlow(store.restore().map { QueuedTranslation(it) })
    val queue: StateFlow<List<QueuedTranslation>> = _queue.asStateFlow()

    private val _running = MutableStateFlow(false)

    /** True while [run] may still pick up chapters; enqueue while true needs no new worker. */
    val running: StateFlow<Boolean> = _running.asStateFlow()

    @Volatile
    private var current: Pair<Long, kotlinx.coroutines.Job>? = null

    /** Adds chapters at the end; a failed one already queued is re-queued. True if anything is pending. */
    fun enqueue(tasks: List<TranslationTask>): Boolean = synchronized(lock) {
        val wanted = tasks.associateBy { it.chapterId }
        _queue.update { q ->
            val ids = q.mapTo(HashSet()) { it.chapterId }
            q.map {
                if (it.state is QueuedTranslation.State.Failed && it.chapterId in wanted) {
                    it.copy(state = QueuedTranslation.State.Queued)
                } else {
                    it
                }
            } + wanted.values.filter { it.chapterId !in ids }.map { QueuedTranslation(it) }
        }
        persist()
        hasPending()
    }

    fun hasPending(): Boolean = _queue.value.any { it.state !is QueuedTranslation.State.Failed }

    /** Cancel: removes the chapters; a running one stops at once. */
    fun remove(chapterIds: Collection<Long>) {
        if (chapterIds.isEmpty()) return
        val ids = chapterIds.toSet()
        synchronized(lock) {
            _queue.update { q -> q.filterNot { it.chapterId in ids } }
            persist()
        }
        current?.takeIf { it.first in ids }?.second?.cancel()
    }

    fun clear() = remove(_queue.value.map { it.chapterId })

    /** New order (drag and drop); ids not listed keep their relative order at the end. */
    fun reorder(chapterIds: List<Long>) = synchronized(lock) {
        _queue.update { q ->
            val by = q.associateBy { it.chapterId }
            val head = chapterIds.distinct().mapNotNull { by[it] }
            head + q.filter { it !in head }
        }
        persist()
    }

    fun move(chapterId: Long, toTop: Boolean) = synchronized(lock) {
        _queue.update { q ->
            val item = q.find { it.chapterId == chapterId } ?: return@update q
            val rest = q - item
            if (toTop) listOf(item) + rest else rest + item
        }
        persist()
    }

    /** Tap-retry (error details): a failed chapter goes back to the queue; already translated pages come from the cache. */
    fun retry(chapterId: Long) = synchronized(lock) {
        _queue.update { q ->
            q.map {
                if (it.chapterId == chapterId && it.state is QueuedTranslation.State.Failed) {
                    it.copy(state = QueuedTranslation.State.Queued)
                } else {
                    it
                }
            }
        }
    }

    /** Runs queued chapters in order until none is left. Cancelling the caller pauses (running chapter goes back to queued). */
    suspend fun run() {
        _running.value = true
        try {
            while (true) {
                // Picking and giving up happen under the enqueue lock: a chapter queued now is either picked
                // here or sees running=false and starts a new worker.
                val next = synchronized(lock) {
                    _queue.value.firstOrNull { it.state == QueuedTranslation.State.Queued }
                        ?: null.also { _running.value = false }
                } ?: break
                coroutineScope {
                    val job = launch { process(next.task) }
                    current = next.chapterId to job
                    job.join()
                }
                current = null
            }
        } finally {
            current = null
            _queue.update { q ->
                q.map { if (it.state is QueuedTranslation.State.Running) it.copy(state = QueuedTranslation.State.Queued) else it }
            }
            _running.value = false
        }
    }

    private suspend fun process(task: TranslationTask) {
        setState(task.chapterId, QueuedTranslation.State.Running(0, 0))
        val opened = try {
            chapters.open(task.mangaId, task.chapterId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        if (opened == null || opened.pages.isEmpty()) {
            setState(task.chapterId, QueuedTranslation.State.Failed(null, "Chapter is not downloaded"))
            return
        }
        try {
            val total = opened.pages.size
            val path = chapters.chapterPath(opened.manga, opened.chapter)
            val done = AtomicInteger()
            setState(task.chapterId, QueuedTranslation.State.Running(0, total))
            val results = coroutineScope {
                opened.pages.mapIndexed { i, open ->
                    async {
                        val r = translatePage(key(opened, i, path)) { open().use { it.readBytes() } }
                        if (r is PageTranslation.Done) {
                            setState(task.chapterId, QueuedTranslation.State.Running(done.incrementAndGet(), total))
                        }
                        r
                    }
                }.awaitAll()
            }
            val failed = results.filterIsInstance<PageTranslation.Failed>()
            if (failed.isNotEmpty() || results.size != total) {
                val first = failed.minByOrNull { it.key.pageIndex }
                setState(
                    task.chapterId,
                    QueuedTranslation.State.Failed(first, first?.failure?.message ?: "Missing pages", failed.size),
                )
                return
            }
            // partly untranslated pages are not stored: the chapter is not done (and its original must stay)
            val partial = results.count { it is PageTranslation.Done && it.partial }
            if (partial > 0) {
                setState(task.chapterId, QueuedTranslation.State.Failed(null, "$partial pages partly untranslated", partial))
                return
            }
            onTranslated(task, total, false)
            if (deleteOriginal() && chapters.deleteOriginal(task.mangaId, task.chapterId)) {
                onTranslated(task, total, true)
            }
            synchronized(lock) {
                _queue.update { q -> q.filterNot { it.chapterId == task.chapterId } }
                persist()
            }
        } catch (e: CancellationException) {
            dropPages(task.chapterId)
            throw e
        } finally {
            opened.close()
        }
    }

    private fun key(o: DownloadedChapters.Opened, page: Int, path: List<String>) = PageKey(
        chapterId = o.chapter.id,
        mangaId = o.manga.id,
        pageIndex = page,
        path = path,
        sourceId = o.manga.source,
        mangaUrl = o.manga.url,
        chapterUrl = o.chapter.url,
        chapterNumber = o.chapter.chapterNumber,
        sourceLang = o.sourceLang,
    )

    private fun setState(chapterId: Long, state: QueuedTranslation.State) {
        _queue.update { q -> q.map { if (it.chapterId == chapterId) it.copy(state = state) else it } }
    }

    private fun persist() = store.save(_queue.value.map { it.task })
}

/** Download hook: master switch, then a pending manual "Translate", then the policy. */
class DownloadTranslateHook(
    private val enabled: () -> Boolean,
    private val consumeForced: (chapterId: Long) -> Boolean,
    private val policy: suspend (Manga, sourceLang: String?) -> Boolean,
    private val enqueue: (Manga, List<Chapter>) -> Unit,
) {
    suspend fun onDownloaded(manga: Manga, chapter: Chapter, sourceLang: String?): Boolean {
        if (!enabled()) return false
        val queue = consumeForced(chapter.id) || policy(manga, sourceLang)
        if (queue) enqueue(manga, listOf(chapter))
        return queue
    }
}
