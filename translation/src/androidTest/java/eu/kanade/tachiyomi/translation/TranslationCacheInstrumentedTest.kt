package eu.kanade.tachiyomi.translation

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** TranslationCache on a real device file system (UniFile without JVM stubs). */
@RunWith(AndroidJUnit4::class)
class TranslationCacheInstrumentedTest {
    private lateinit var root: File
    private val online get() = File(root, "online").also { it.mkdirs() }
    private val downloads get() = File(root, "downloads").also { it.mkdirs() }

    @Before
    fun setUp() {
        root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "translation-cache-test")
        root.deleteRecursively()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private fun cache(cap: Long = Long.MAX_VALUE) = TranslationCache(
        onlineRoot = { UniFile.fromFile(online) },
        downloadsRoot = { UniFile.fromFile(downloads) },
        onlineCapBytes = { cap },
    )

    private val mangaPath = listOf("Src (JA).translation", "Manga")
    private fun entry(page: Int, opt: String = "en|webp|80") = TranslationCache.Entry(page, "webp", "src$page", "job", "res", opt, 0)

    @Test
    fun downloadedPageRoundTripsAndSurvivesANewInstance() {
        val ref = ChapterRef(1, 9, mangaPath + "Ch 1")
        val bytes = ByteArray(1024) { it.toByte() }
        cache().put(ref, entry(0), bytes)

        val fresh = cache()
        val e = fresh.lookup(ref, 0, "en|webp|80")
        assertNotNull(e)
        val f = fresh.file(ref, e!!)
        assertNotNull(f)
        assertArrayEquals(bytes, f!!.openInputStream().use { it.readBytes() })
        assertNull(fresh.lookup(ref, 0, "fr|webp|80"))
    }

    @Test
    fun onlineCacheEvictsLeastRecentlyUsedChapterOverCap() {
        val c = cache(cap = 1500)
        c.put(ChapterRef(1, 9), entry(0), ByteArray(1000))
        c.put(ChapterRef(2, 9), entry(0), ByteArray(1000))
        assertFalse(File(online, "1").exists())
        assertTrue(File(online, "2").isDirectory)
    }

    @Test
    fun renameThenPruneAndOrphanCleanup() {
        val c = cache()
        c.put(ChapterRef(1, 9, mangaPath + "Ch 1"), entry(0), byteArrayOf(1))
        c.put(ChapterRef(2, 9, mangaPath + "Ch 2"), entry(0), byteArrayOf(2))
        c.rename(listOf("Src (JA).translation"), "Manga", "Manga 2")
        val renamed = listOf("Src (JA).translation", "Manga 2")
        assertNotNull(c.lookup(ChapterRef(1, 9, renamed + "Ch 1"), 0, "en|webp|80"))

        assertEquals(1, c.prune(9, renamed, setOf(1L)))
        assertTrue(File(downloads, "Src (JA).translation/Manga 2/Ch 1/0.webp").isFile)
        assertFalse(File(downloads, "Src (JA).translation/Manga 2/Ch 2").exists())

        assertTrue(c.deleteOrphanMangaDir("Src (JA)", "Manga 2"))
        assertFalse(File(downloads, "Src (JA).translation").exists())
    }
}
