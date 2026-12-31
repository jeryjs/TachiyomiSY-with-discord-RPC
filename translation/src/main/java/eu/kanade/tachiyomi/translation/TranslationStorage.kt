package eu.kanade.tachiyomi.translation

import android.content.Context
import com.hippo.unifile.UniFile
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

/**
 * Translation stores (see [TranslationCache]): online pages in `<cacheDir>/translations`, downloaded ones
 * mirrored in the downloads tree. Plus the chapter states: fully translated chapters, chapters whose original
 * was deleted, and chapters a manual "Translate" asked for before they were downloaded. Small id sets in
 * private prefs, so the chapter list never scans storage.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationStorage(
    storageManager: StorageManager,
    context: Context,
    prefs: TranslationPreferences,
    preferenceStore: PreferenceStore,
) {
    val cache = TranslationCache(
        onlineRoot = { UniFile.fromFile(File(context.cacheDir, TranslationCache.DIR).also { it.mkdirs() }) },
        downloadsRoot = storageManager::getDownloadsDirectory,
        onlineCapBytes = { prefs.cacheSizeMb.get() * 1024L * 1024L },
    )

    private val translatedPref = preferenceStore.getStringSet(Preference.privateKey("pref_translation_translated"), emptySet())
    private val originalDeletedPref =
        preferenceStore.getStringSet(Preference.privateKey("pref_translation_original_deleted"), emptySet())
    private val forcedPref = preferenceStore.getStringSet(Preference.privateKey("pref_translation_forced"), emptySet())
    private val chapterManga = preferenceStore.getStringSet(Preference.privateKey("pref_translation_chapter_manga"), emptySet())

    private val lock = Any()
    private val translatedIds = MutableStateFlow(ids(translatedPref))

    /** Chapter ids whose every page is translated and stored. */
    val translatedChapters: StateFlow<Set<Long>> = translatedIds.asStateFlow()

    fun isTranslated(chapterId: Long) = chapterId in translatedIds.value

    fun isOriginalDeleted(chapterId: Long) = chapterId.toString() in originalDeletedPref.get()

    val originalDeleteGuard = OriginalDeleteGuard { id, deleted ->
        synchronized(lock) {
            val k = id.toString()
            originalDeletedPref.set(if (deleted) originalDeletedPref.get() + k else originalDeletedPref.get() - k)
        }
    }

    fun markTranslated(chapterId: Long, mangaId: Long, pages: Int, originalDeleted: Boolean) = synchronized(lock) {
        translatedPref.set(translatedPref.get() + chapterId.toString())
        chapterManga.set(chapterManga.get() + "$chapterId:$mangaId")
        if (originalDeleted) originalDeletedPref.set(originalDeletedPref.get() + chapterId.toString())
        translatedIds.value = ids(translatedPref)
    }

    fun markForced(chapterIds: Collection<Long>) = synchronized(lock) {
        if (chapterIds.isNotEmpty()) forcedPref.set(forcedPref.get() + chapterIds.map(Long::toString))
    }

    /** True once if a manual "Translate" was waiting for this download. */
    fun consumeForced(chapterId: Long): Boolean = synchronized(lock) {
        val s = forcedPref.get()
        val k = chapterId.toString()
        if (k !in s) return false
        forcedPref.set(s - k)
        true
    }

    fun deleteChapters(refs: Collection<ChapterRef>) {
        if (refs.isEmpty()) return
        cache.deleteChapters(refs)
        forget(refs.mapTo(HashSet()) { it.chapterId.toString() })
    }

    /** Every translation of [mangaId] (the manga itself is deleted, not just its last download). */
    fun deleteManga(mangaId: Long, mangaPath: List<String>?) {
        cache.deleteManga(mangaId, mangaPath)
        val suffix = ":$mangaId"
        forget(chapterManga.get().filter { it.endsWith(suffix) }.mapTo(HashSet()) { it.substringBefore(':') })
    }

    /** Orphans of one manga (cleanupChapters): translations of chapters that no longer exist. */
    fun prune(mangaId: Long, mangaPath: List<String>?, chapterIds: Set<Long>): Int {
        val n = cache.prune(mangaId, mangaPath, chapterIds)
        val suffix = ":$mangaId"
        forget(
            chapterManga.get().filter { it.endsWith(suffix) }.map { it.substringBefore(':') }
                .filter { it.toLongOrNull() !in chapterIds }.toSet(),
        )
        return n
    }

    private fun forget(ids: Set<String>) = synchronized(lock) {
        if (ids.isEmpty()) return
        translatedPref.set(translatedPref.get() - ids)
        originalDeletedPref.set(originalDeletedPref.get() - ids)
        forcedPref.set(forcedPref.get() - ids)
        chapterManga.set(chapterManga.get().filterNot { it.substringBefore(':') in ids }.toSet())
        translatedIds.value = ids(translatedPref)
    }

    private fun ids(p: Preference<Set<String>>) = p.get().mapNotNullTo(HashSet()) { it.toLongOrNull() }
}
