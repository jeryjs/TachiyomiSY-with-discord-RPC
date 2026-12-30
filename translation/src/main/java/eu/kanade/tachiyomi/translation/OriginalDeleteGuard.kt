package eu.kanade.tachiyomi.translation

import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * D10 "Delete original" through the app's normal chapter delete (DownloadManager.deleteChapters: category /
 * bookmark filters, queue, tmp dirs, cache, empty manga dir). That path also deletes translations through the
 * Translation hook, so a chapter whose original is being deleted is protected for the duration of the call.
 * The "original deleted" mark is set before the delete (a crash mid-delete still reads translations) and
 * cleared when the original survives (a filter kept it, or the delete failed).
 */
class OriginalDeleteGuard(private val mark: (chapterId: Long, originalDeleted: Boolean) -> Unit) {
    private val protecting = ConcurrentHashMap.newKeySet<Long>()

    fun protectedIds(): Set<Long> = protecting.toSet()

    /** Chapters whose translation the delete hook may remove. */
    fun deletable(chapterIds: Collection<Long>): List<Long> = chapterIds.filterNot(protecting::contains)

    /** [delete] runs the app's chapter delete and returns true if the original is gone. */
    suspend fun deleteOriginal(chapterId: Long, delete: suspend () -> Boolean): Boolean {
        protecting += chapterId
        mark(chapterId, true)
        val gone = try {
            delete()
        } catch (e: CancellationException) {
            mark(chapterId, false)
            throw e
        } catch (e: Exception) {
            false
        } finally {
            protecting -= chapterId
        }
        if (!gone) mark(chapterId, false)
        return gone
    }
}
