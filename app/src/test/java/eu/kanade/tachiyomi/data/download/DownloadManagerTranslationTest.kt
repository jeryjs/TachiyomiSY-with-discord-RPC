package eu.kanade.tachiyomi.data.download

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.translation.BackgroundTranslation
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.model.Manga

/** The translation hooks around chapter / manga deletes. */
class DownloadManagerTranslationTest {

    private val manga = Manga.create().copy(id = 9, ogTitle = "Manga")
    private val chapter = Chapter.create().copy(id = 3, mangaId = 9, name = "Ch 3", url = "/3")
    private val source = mockk<Source>(relaxed = true)
    private val translation = mockk<BackgroundTranslation>(relaxed = true)
    private val cache = mockk<DownloadCache>(relaxed = true)

    private val emptyMangaDir = mockk<UniFile>(relaxed = true) { every { listFiles() } returns emptyArray() }
    private val provider = mockk<DownloadProvider>(relaxed = true) {
        coEvery { findChapterDirs(any(), any(), any()) } returns (emptyMangaDir to emptyList())
        coEvery { findChapterTmpDirs(any(), any(), any(), any(), any()) } returns emptyList()
        coEvery { findMangaDir(any(), any()) } returns emptyMangaDir
        coEvery { findSourceDir(any()) } returns null
    }
    private val getCategories = mockk<GetCategories> { coEvery { await(any<Long>()) } returns emptyList() }

    private val manager = DownloadManager(
        context = mockk(relaxed = true),
        provider = provider,
        cache = cache,
        getCategories = getCategories,
        getManga = mockk(relaxed = true),
        getChapter = mockk(relaxed = true),
        sourceManager = mockk(relaxed = true),
        downloadPreferences = DownloadPreferences(InMemoryPreferenceStore()),
        downloader = mockk(relaxed = true),
        pendingDeleter = mockk(relaxed = true),
        backgroundTranslation = translation,
    )

    @Test
    fun `deleting the last chapter removes only that chapter's translation`() = runTest {
        manager.deleteChapters(listOf(chapter), manga, source)

        coVerify { translation.onChaptersDeleted(manga, listOf(chapter)) }
        coVerify { cache.removeManga(manga) }
        coVerify(exactly = 0) { translation.onMangaDeleted(any()) }
    }

    @Test
    fun `explicit manga delete removes every translation`() = runTest {
        manager.deleteManga(manga, source)

        coVerify { translation.onMangaDeleted(manga) }
    }
}
