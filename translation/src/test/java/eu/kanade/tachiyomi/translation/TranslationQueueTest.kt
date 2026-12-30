package eu.kanade.tachiyomi.translation

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.io.ByteArrayInputStream

class TranslationQueueTest {

    private val pref = InMemoryPreferenceStore().getString("q", "")
    private val manga = Manga.create().copy(id = 1, source = 7, url = "/m")
    private fun chapter(id: Long) = Chapter.create().copy(id = id, mangaId = 1, url = "/c$id", chapterNumber = id.toDouble())
    private fun task(id: Long) = TranslationTask(1, id, "M", "C$id")

    private val deletedOriginals = mutableListOf<Long>()
    private val translated = mutableListOf<Pair<Long, Boolean>>()
    private var failPage: Int? = null
    private var openable = true
    private var deleteOriginal = false

    private val chapters = object : DownloadedChapters {
        override suspend fun open(mangaId: Long, chapterId: Long) = if (!openable) {
            null
        } else {
            DownloadedChapters.Opened(manga, chapter(chapterId), "ja", List(3) { { ByteArrayInputStream(byteArrayOf(1)) } })
        }

        override suspend fun mangaPath(manga: Manga) = listOf("S (JA).translation", "M")

        override fun chapterDirName(chapter: Chapter) = "C" + chapter.id

        override suspend fun deleteOriginal(mangaId: Long, chapterId: Long): Boolean {
            deletedOriginals += chapterId
            return true
        }
    }

    private fun queue() = TranslationQueue(
        store = TranslationQueueStore(pref),
        chapters = chapters,
        translatePage = { key, bytes ->
            bytes()
            if (key.pageIndex == failPage) {
                PageTranslation.Failed(SumiFailure("internal", "boom"), key, 0)
            } else {
                PageTranslation.Done({ ByteArrayInputStream(byteArrayOf()) }, false, 1)
            }
        },
        onTranslated = { t, _, deleted -> translated += t.chapterId to deleted },
        deleteOriginal = { deleteOriginal },
    )

    private fun ids(q: TranslationQueue) = q.queue.value.map { it.chapterId }

    @Test
    fun `order survives a restart`() {
        val q = queue()
        q.enqueue(listOf(task(3), task(1), task(2)))
        q.move(2, toTop = true)
        q.reorder(listOf(3, 2))
        assertEquals(listOf(3L, 2L, 1L), ids(q))
        assertEquals(listOf(3L, 2L, 1L), ids(queue()))
    }

    @Test
    fun `enqueue dedups and remove persists`() {
        val q = queue()
        q.enqueue(listOf(task(1), task(2)))
        q.enqueue(listOf(task(2), task(3)))
        assertEquals(listOf(1L, 2L, 3L), ids(q))
        q.remove(listOf(2L))
        assertEquals(listOf(1L, 3L), ids(queue()))
        q.clear()
        assertEquals(emptyList<Long>(), ids(queue()))
    }

    @Test
    fun `keep original by default`() = runBlocking {
        val q = queue()
        q.enqueue(listOf(task(1), task(2)))
        q.run()
        assertEquals(listOf(1L to false, 2L to false), translated)
        assertTrue(deletedOriginals.isEmpty())
        assertTrue(q.queue.value.isEmpty())
        assertEquals(emptyList<Long>(), ids(queue()))
    }

    @Test
    fun `delete original only after every page translated`() = runBlocking {
        deleteOriginal = true
        failPage = 1
        val q = queue()
        q.enqueue(listOf(task(1)))
        q.run()
        assertTrue(deletedOriginals.isEmpty())
        assertTrue(translated.isEmpty())
        val s = q.queue.value.single().state as QueuedTranslation.State.Failed
        assertEquals(1, s.failedPages)
        assertEquals(1, s.failed?.key?.pageIndex)
        assertFalse(q.hasPending())

        failPage = null
        q.retry(1)
        q.run()
        assertEquals(listOf(1L), deletedOriginals)
        assertEquals(listOf(1L to false, 1L to true), translated)
        assertTrue(q.queue.value.isEmpty())
    }

    @Test
    fun `missing download fails without deleting`() = runBlocking {
        deleteOriginal = true
        openable = false
        val q = queue()
        q.enqueue(listOf(task(1)))
        q.run()
        assertTrue(deletedOriginals.isEmpty())
        assertTrue(q.queue.value.single().state is QueuedTranslation.State.Failed)
    }

    @Test
    fun `download hook follows master switch, manual request and policy`() = runBlocking {
        val queued = mutableListOf<Long>()
        var enabled = true
        var policy = false
        val forced = mutableSetOf(5L)
        val hook = DownloadTranslateHook(
            enabled = { enabled },
            consumeForced = { forced.remove(it) },
            policy = { _, _ -> policy },
            enqueue = { _, c -> queued += c.map { it.id } },
        )
        assertFalse(hook.onDownloaded(manga, chapter(1), "en")) // policy says no (e.g. EN source)
        assertTrue(hook.onDownloaded(manga, chapter(5), "en")) // manual Translate ignores filters
        assertFalse(hook.onDownloaded(manga, chapter(5), "en")) // consumed once
        policy = true
        assertTrue(hook.onDownloaded(manga, chapter(2), "ja"))
        enabled = false
        assertFalse(hook.onDownloaded(manga, chapter(3), "ja"))
        assertEquals(listOf(5L, 2L), queued)
    }
}
