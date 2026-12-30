package eu.kanade.tachiyomi.translation

import android.content.Context
import android.text.TextUtils
import com.hippo.unifile.UniFile
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.storage.service.StorageManager
import java.io.File

class TranslationStorageTest {

    @TempDir
    lateinit var tmp: File

    /** UniFile's RawFile calls TextUtils.isEmpty, which the JVM android.jar stub does not implement. */
    @BeforeEach
    fun mockTextUtils() {
        mockkStatic(TextUtils::class)
        every { TextUtils.isEmpty(any()) } answers { (firstArg<CharSequence?>()).isNullOrEmpty() }
    }

    @AfterEach
    fun unmockTextUtils() = unmockkStatic(TextUtils::class)

    private val downloads get() = File(tmp, "downloads").also { it.mkdirs() }

    private fun storage(): TranslationStorage {
        val context = mockk<Context> { every { cacheDir } returns File(tmp, "cache") }
        val storageManager = mockk<StorageManager> { every { getDownloadsDirectory() } returns UniFile.fromFile(downloads) }
        val store = InMemoryPreferenceStore()
        return TranslationStorage(storageManager, context, TranslationPreferences(store), store)
    }

    private val mangaPath = listOf("S (JA).translation", "Manga")
    private fun ref(id: Long) = ChapterRef(id, MANGA, mangaPath + "Ch $id")
    private fun dir(id: Long) = File(downloads, "S (JA).translation/Manga/Ch $id")

    private fun TranslationStorage.translate(id: Long, originalDeleted: Boolean, online: Boolean = false) {
        val r = if (online) ChapterRef(id, MANGA) else ref(id)
        cache.put(r, TranslationCache.Entry(0, "webp", "src", "job", "res", "opt", 0), byteArrayOf(1))
        markTranslated(id, MANGA, pages = 1, originalDeleted = originalDeleted)
    }

    @Test
    fun `deleting the last downloaded chapter keeps the translation-only chapters`() {
        val s = storage()
        s.translate(1, originalDeleted = true)
        s.translate(2, originalDeleted = true)
        s.translate(3, originalDeleted = false)

        // DownloadManager.deleteChapters on the last download: only the chapter hook reaches the storage.
        s.deleteChapters(listOf(ref(3)))

        assertEquals(setOf(1L, 2L), s.translatedChapters.value)
        assertTrue(s.isOriginalDeleted(1) && s.isOriginalDeleted(2))
        assertTrue(dir(1).isDirectory && dir(2).isDirectory)
        assertFalse(dir(3).exists())
        assertEquals(1, s.cache.pages(ref(1)).size)
    }

    @Test
    fun `explicit manga delete removes every translation of the manga`() {
        val s = storage()
        s.translate(1, originalDeleted = true)
        s.translate(2, originalDeleted = false)
        s.translate(3, originalDeleted = false, online = true)

        s.deleteManga(MANGA, mangaPath)

        assertTrue(s.translatedChapters.value.isEmpty())
        assertFalse(s.isOriginalDeleted(1))
        assertFalse(File(downloads, "S (JA).translation").exists())
        assertFalse(File(tmp, "cache/translations/3").exists())
    }

    private companion object {
        const val MANGA = 9L
    }
}
