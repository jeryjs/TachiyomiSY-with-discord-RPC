package eu.kanade.tachiyomi.translation

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OverlayMappingTest {
    private val out = FloatArray(4)

    @Test
    fun `pager maps source pixels with scale and translate`() {
        OverlayMapping.pager(intArrayOf(100, 200, 50, 20), 1000, 1500, 1000, 1500, false, 0.5f, 10f, -30f, out) shouldBe true
        out.toList() shouldBe listOf(60f, 70f, 85f, 80f)
    }

    @Test
    fun `pager hides when the view shows another image`() {
        val r = intArrayOf(0, 0, 10, 10)
        // border crop / split / merged pages change the source size SSIV reports
        OverlayMapping.pager(r, 1000, 1500, 980, 1500, false, 1f, 0f, 0f, out) shouldBe false
        OverlayMapping.pager(r, 1000, 1500, 1000, 1500, true, 1f, 0f, 0f, out) shouldBe false
        OverlayMapping.pager(r, 1000, 1500, 1000, 1500, false, 0f, 0f, 0f, out) shouldBe false
        OverlayMapping.pager(r, 0, 0, 0, 0, false, 1f, 0f, 0f, out) shouldBe false
    }

    @Test
    fun `webtoon scales by width over image width`() {
        OverlayMapping.webtoon(intArrayOf(80, 400, 160, 100), 800, 2400, 400, 1200, 0f, 0f, out) shouldBe true
        out.toList() shouldBe listOf(40f, 200f, 120f, 250f)
        // strip height is truncated to whole pixels
        OverlayMapping.webtoon(intArrayOf(0, 0, 1, 1), 800, 2401, 400, 1200, 0f, 0f, out) shouldBe true
    }

    @Test
    fun `webtoon hides on an aspect mismatch (cropped strip)`() {
        OverlayMapping.webtoon(intArrayOf(0, 0, 1, 1), 800, 2400, 400, 1100, 0f, 0f, out) shouldBe false
        OverlayMapping.webtoon(intArrayOf(0, 0, 1, 1), 800, 2400, 0, 0, 0f, 0f, out) shouldBe false
    }

    @Test
    fun `pager maps through a border crop`() {
        val out = FloatArray(4)
        val crop = intArrayOf(40, 20, 920, 1460)
        assertTrue(OverlayMapping.pager(intArrayOf(140, 120, 10, 10), 1000, 1500, 920, 1460, false, 2f, 5f, 7f, out, crop))
        assertArrayEquals(floatArrayOf(205f, 207f, 225f, 227f), out, 0f)
        // crop unknown but view shows a cropped image: stay hidden
        assertFalse(OverlayMapping.pager(intArrayOf(0, 0, 1, 1), 1000, 1500, 920, 1460, false, 2f, 0f, 0f, out))
        // crop known but SSIV shows the whole image (crop found nothing): ignore it
        assertTrue(OverlayMapping.pager(intArrayOf(10, 10, 1, 1), 1000, 1500, 1000, 1500, false, 1f, 0f, 0f, out, crop))
        assertArrayEquals(floatArrayOf(10f, 10f, 11f, 11f), out, 0f)
    }

    @Test
    fun `ssiv crop matches the decoder arithmetic`() {
        assertEquals(1, OverlayMapping.ssivSample(1000, 1500))
        assertEquals(2, OverlayMapping.ssivSample(2000, 3000))
        assertArrayEquals(intArrayOf(10, 20, 900, 1400), OverlayMapping.ssivCrop(1000, 1500, 1, 1000, 1500, intArrayOf(10, 20, 900, 1400)))
        // s=2: pad 1 frame px, scale back, clamp to the image
        assertArrayEquals(intArrayOf(18, 0, 1982, 3000), OverlayMapping.ssivCrop(2000, 3000, 2, 1000, 1500, intArrayOf(10, 0, 990, 1500)))
        assertNull(OverlayMapping.ssivCrop(1000, 1500, 1, 1000, 1500, intArrayOf(0, 0, 0, 0)))
    }
}
