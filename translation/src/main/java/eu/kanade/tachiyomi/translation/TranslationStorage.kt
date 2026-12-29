package eu.kanade.tachiyomi.translation

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.storage.DiskUtil
import tachiyomi.domain.storage.service.StorageManager

/** D10 storage root `<base>/translations` and its delete paths (called from DownloadManager). */
@Inject
@SingleIn(AppScope::class)
class TranslationStorage(
    storageManager: StorageManager,
    context: Context,
) {
    @Volatile
    private var noMedia = false

    val cache = TranslationCache({
        storageManager.getTranslationsDirectory()?.also { dir ->
            if (!noMedia) {
                DiskUtil.createNoMediaFile(dir, context)
                noMedia = true
            }
        }
    })

    fun deleteChapters(chapterIds: Collection<Long>) {
        if (chapterIds.isNotEmpty()) cache.deleteChapters(chapterIds)
    }

    fun deleteManga(mangaId: Long) = cache.deleteManga(mangaId)
}
