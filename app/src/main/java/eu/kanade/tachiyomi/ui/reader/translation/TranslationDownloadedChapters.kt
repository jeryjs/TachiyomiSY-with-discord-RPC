package eu.kanade.tachiyomi.ui.reader.translation

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesBinding
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.translation.DownloadedChapters
import eu.kanade.tachiyomi.translation.TranslationCache
import eu.kanade.tachiyomi.translation.TranslationStorage
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import eu.kanade.tachiyomi.util.storage.CbzCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.core.archive.archiveReader
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.source.service.SourceManager
import java.io.ByteArrayInputStream

/**
 * Translation: downloaded chapters for the background translation queue. Page order matches the reader
 * (DownloadManager.buildPageList for folders, ArchivePageLoader for CBZ), so page indexes line up with
 * the translations the reader looks up.
 */
@Inject
@SingleIn(AppScope::class)
@ContributesBinding(AppScope::class)
class TranslationDownloadedChapters(
    private val context: Context,
    private val provider: DownloadProvider,
    private val sourceManager: SourceManager,
    private val getManga: GetManga,
    private val getChapter: GetChapter,
    private val cbzCrypto: CbzCrypto,
    private val storage: TranslationStorage,
    // Lazy: DownloadManager -> BackgroundTranslation -> this
    private val downloadManager: Lazy<DownloadManager>,
) : DownloadedChapters {

    private suspend fun find(mangaId: Long, chapterId: Long): Triple<tachiyomi.domain.manga.model.Manga, tachiyomi.domain.chapter.model.Chapter, UniFile>? {
        val chapter = getChapter.await(chapterId) ?: return null
        val manga = getManga.await(mangaId) ?: return null
        val source = sourceManager.get(manga.source) ?: return null
        val dir = provider.findChapterDir(chapter.name, chapter.scanlator, chapter.url, manga.ogTitle, source) ?: return null
        return Triple(manga, chapter, dir)
    }

    override suspend fun open(mangaId: Long, chapterId: Long): DownloadedChapters.Opened? = withContext(Dispatchers.IO) {
        val (manga, chapter, dir) = find(mangaId, chapterId) ?: return@withContext null
        val lang = sourceManager.get(manga.source)?.lang
        if (dir.isFile) {
            val reader = dir.archiveReader(context, cbzCrypto::getDecryptedPasswordCbz)
            val lock = Any()
            val names = reader.useEntries { entries ->
                entries
                    .filter { it.isFile && ImageUtil.isImage(it.name) { reader.getInputStream(it.name)!! } }
                    .sortedWith { a, b -> a.name.compareToCaseInsensitiveNaturalOrder(b.name) }
                    .map { it.name }
                    .toList()
            }
            DownloadedChapters.Opened(
                manga,
                chapter,
                lang,
                names.map { name ->
                    { ByteArrayInputStream(synchronized(lock) { reader.getInputStream(name)!!.use { it.readBytes() } }) }
                },
                close = reader::close,
            )
        } else {
            val files = dir.listFiles().orEmpty()
                .filter { it.isFile && ImageUtil.isImage(it.name) { it.openInputStream() } }
                .sortedBy { it.name }
            DownloadedChapters.Opened(manga, chapter, lang, files.map { f -> { f.openInputStream() } })
        }
    }

    /** DownloadProvider's own names, so the tree mirrors downloads/<Source>/<Manga>/<Chapter>. */
    override suspend fun mangaPath(manga: tachiyomi.domain.manga.model.Manga): List<String> = listOf(
        provider.getSourceDirName(sourceManager.getOrStub(manga.source)) + TranslationCache.SOURCE_SUFFIX,
        provider.getMangaDirName(manga.ogTitle),
    )

    override fun chapterDirName(chapter: tachiyomi.domain.chapter.model.Chapter): String =
        provider.getChapterDirName(chapter.name, chapter.scanlator, chapter.url)

    /**
     * Through the app's own chapter delete, so "Delete original" honours the same rules as delete after
     * read (excluded categories, bookmarked chapters) and cleans up like it; the guard keeps the translation.
     */
    override suspend fun deleteOriginal(mangaId: Long, chapterId: Long): Boolean = withContext(Dispatchers.IO) {
        val (manga, chapter, _) = find(mangaId, chapterId) ?: return@withContext false
        val source = sourceManager.get(manga.source) ?: return@withContext false
        storage.originalDeleteGuard.deleteOriginal(chapterId) {
            downloadManager.value.deleteChapters(listOf(chapter), manga, source)
            provider.findChapterDir(chapter.name, chapter.scanlator, chapter.url, manga.ogTitle, source) == null
        }
    }
}
