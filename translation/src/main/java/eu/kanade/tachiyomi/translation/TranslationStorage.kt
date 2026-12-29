package eu.kanade.tachiyomi.translation

import android.content.Context
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.util.storage.DiskUtil
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.domain.storage.service.StorageManager

/**
 * D10 storage root `<base>/translations` and its delete paths (called from DownloadManager), plus the
 * P6 chapter states: fully translated chapters, chapters whose original was deleted, and chapters a
 * manual "Translate" asked for before they were downloaded. Small id sets in private prefs, so the
 * chapter list never scans storage.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationStorage(
    storageManager: StorageManager,
    context: Context,
    preferenceStore: PreferenceStore,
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

    fun deleteChapters(chapterIds: Collection<Long>) {
        if (chapterIds.isEmpty()) return
        cache.deleteChapters(chapterIds)
        forget(chapterIds.map(Long::toString).toSet())
    }

    /** Every translation of [mangaId] except chapters whose original is being deleted right now. */
    fun deleteManga(mangaId: Long) {
        val keep = originalDeleteGuard.protectedIds()
        cache.deleteManga(mangaId, keep)
        val suffix = ":$mangaId"
        val keepIds = keep.mapTo(HashSet(), Long::toString)
        forget(
            chapterManga.get().filter { it.endsWith(suffix) }.map { it.substringBefore(':') }
                .filterNot { it in keepIds }.toSet(),
        )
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
