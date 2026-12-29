package eu.kanade.tachiyomi.translation

import io.kotest.matchers.shouldBe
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
}
