package eu.kanade.tachiyomi.translation

import android.text.TextUtils
import com.hippo.unifile.UniFile
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class TranslationCacheTest {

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

    private val online get() = File(tmp, "cache").also { it.mkdirs() }
    private val downloads get() = File(tmp, "downloads").also { it.mkdirs() }

    private fun cache(capBytes: Long = Long.MAX_VALUE, clock: () -> Long = { 0L }) = TranslationCache(
        onlineRoot = { UniFile.fromFile(online) },
        downloadsRoot = { UniFile.fromFile(downloads) },
        onlineCapBytes = { capBytes },
        now = clock,
    )

    private fun entry(page: Int) = TranslationCache.Entry(page, "webp", "src$page", "job", "res", "opt", 0)
    private val mangaPath = listOf("S (JA).translation", "Manga")
    private fun ref(id: Long, chapter: String = "Ch $id") = ChapterRef(id, 9, mangaPath + chapter)

    @Test
    fun `downloaded translations mirror the download tree as folders with an id index`() {
        val c = cache()
        c.put(ref(1), entry(0), byteArrayOf(1, 2, 3))
        val dir = File(downloads, "S (JA).translation/Manga/Ch 1")
        assertTrue(File(dir, "0.webp").isFile)
        assertTrue(File(dir, TranslationCache.INDEX).readText().contains("\"chapterId\":1"))
        assertNotNull(c.lookup(ref(1), 0, "opt"))
        assertTrue(online.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `prune drops translations of chapters the manga no longer has, in both stores`() {
        val c = cache()
        c.put(ref(1), entry(0), byteArrayOf(1))
        c.put(ref(2), entry(0), byteArrayOf(2))
        c.put(ChapterRef(3, 9), entry(0), byteArrayOf(3))
        c.put(ChapterRef(4, 9), entry(0), byteArrayOf(4))
        File(downloads, "S (JA).translation/Manga/stray").mkdirs()

        assertEquals(3, c.prune(9, mangaPath, setOf(1L, 4L)))

        assertTrue(File(downloads, "S (JA).translation/Manga/Ch 1/0.webp").isFile)
        assertFalse(File(downloads, "S (JA).translation/Manga/Ch 2").exists())
        assertFalse(File(downloads, "S (JA).translation/Manga/stray").exists())
        assertFalse(File(online, "3").exists())
        assertTrue(File(online, "4").isDirectory)
        assertNull(c.lookup(ref(2), 0, "opt"))
    }

    @Test
    fun `orphan manga dir removes its translation tree and the empty source dir`() {
        val c = cache()
        c.put(ref(1), entry(0), byteArrayOf(1))
        assertTrue(c.deleteOrphanMangaDir("S (JA)", "Manga"))
        assertFalse(File(downloads, "S (JA).translation").exists())
        assertFalse(c.deleteOrphanMangaDir("S (JA)", "Manga"))
    }

    @Test
    fun `a renamed chapter dir is found by id from a fresh instance`() {
        cache().put(ref(1), entry(0), byteArrayOf(1))
        File(downloads, "S (JA).translation/Manga/Ch 1").renameTo(File(downloads, "S (JA).translation/Manga/Other"))
        val c = cache()
        val e = c.lookup(ref(1), 0, "opt")
        assertNotNull(e)
        assertNotNull(c.file(ref(1), e!!))
    }

    @Test
    fun `rename hook moves the tree, chapter delete removes only that chapter`() {
        val c = cache()
        c.put(ref(1), entry(0), byteArrayOf(1))
        c.put(ref(2), entry(0), byteArrayOf(1))
        c.rename(listOf("S (JA).translation"), "Manga", "Manga2")
        assertTrue(File(downloads, "S (JA).translation/Manga2/Ch 1").isDirectory)
        val moved = listOf("S (JA).translation", "Manga2")
        c.deleteChapters(listOf(ChapterRef(1, 9, moved + "Ch 1")))
        assertFalse(File(downloads, "S (JA).translation/Manga2/Ch 1").exists())
        assertTrue(File(downloads, "S (JA).translation/Manga2/Ch 2").exists())
    }

    @Test
    fun `manga delete removes every chapter and the empty manga and source dirs`() {
        val c = cache()
        c.put(ref(1), entry(0), byteArrayOf(1))
        c.put(ref(2), entry(0), byteArrayOf(1))
        c.put(ChapterRef(3, 9), entry(0), byteArrayOf(1))
        c.deleteManga(9, mangaPath)
        assertFalse(File(online, "3").exists())
        assertFalse(File(downloads, "S (JA).translation").exists())
    }

    @Test
    fun `a page finishing after its chapter was deleted is not written back`() {
        val c = cache()
        c.put(ref(1), entry(0), byteArrayOf(1))
        val started = c.epoch(1)
        c.deleteChapters(listOf(ref(1)))
        c.put(ref(1), entry(1), byteArrayOf(2), started)
        assertFalse(File(downloads, "S (JA).translation").exists())
        // work started after the delete stores normally
        c.put(ref(1), entry(2), byteArrayOf(3), c.epoch(1))
        assertTrue(File(downloads, "S (JA).translation/Manga/Ch 1/2.webp").isFile)
    }

    @Test
    fun `deleting the last chapter translation removes the empty manga and source dirs`() {
        val c = cache()
        c.put(ref(1), entry(0), byteArrayOf(1))
        c.put(ref(2), entry(0), byteArrayOf(1))
        c.deleteChapters(listOf(ref(1)))
        assertTrue(File(downloads, "S (JA).translation/Manga/Ch 2").isDirectory)
        c.deleteChapters(listOf(ref(2)))
        assertFalse(File(downloads, "S (JA).translation").exists())
    }

    @Test
    fun `online cache is capped LRU and clearable, downloaded pages are not counted`() {
        var t = 0L
        val c = cache(capBytes = 15, clock = { t })
        c.put(ref(5), entry(0), ByteArray(100))
        t = 1
        c.put(ChapterRef(1, 9), entry(0), ByteArray(10))
        t = 2_000_000
        c.put(ChapterRef(2, 9), entry(0), ByteArray(10))
        assertNull(c.lookup(ChapterRef(1, 9), 0, "opt"))
        assertNotNull(c.lookup(ChapterRef(2, 9), 0, "opt"))
        assertTrue(c.onlineSize() > 0)
        assertTrue(c.clearOnline() > 0)
        assertEquals(0L, c.onlineSize())
        assertNotNull(cache().lookup(ref(5), 0, "opt"))
    }
}
