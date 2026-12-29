package eu.kanade.tachiyomi.translation

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.io.File

/**
 * P7b: [OverlayMapping.ssivCrop] / [OverlayMapping.ssivSample] are a transcription of SSIV's Decoder
 * (crop_borders) at one exact version. A dependency bump fails here until the arithmetic is re-checked
 * against the new Decoder and [PINNED] is updated.
 */
class SsivCropPinTest {

    @Test
    fun `crop arithmetic is pinned to the SSIV version it was transcribed from`() {
        val toml = generateSequence(File("").absoluteFile) { it.parentFile }
            .map { File(it, "gradle/libs.versions.toml") }
            .first { it.exists() }
            .readText()
        val version = Regex("""(?m)^subsamplingScaleImageView\s*=\s*"([^"]+)"""").find(toml)?.groupValues?.get(1)
        assertEquals(
            PINNED,
            version,
            "subsampling-scale-image-view changed: re-check OverlayMapping.ssivCrop/ssivSample against its Decoder " +
                "(crop_borders: sample = ceil(sqrt(w*h/4e6)), 1 px pad when sample > 1, long multiply, clamp) and update PINNED",
        )
    }

    @Test
    fun `sample size boundary matches the decoder`() {
        assertEquals(1, OverlayMapping.ssivSample(1, 1))
        assertEquals(1, OverlayMapping.ssivSample(2000, 2000))
        assertEquals(2, OverlayMapping.ssivSample(2000, 2001))
        assertEquals(2, OverlayMapping.ssivSample(4000, 4000))
        assertEquals(3, OverlayMapping.ssivSample(4001, 4000))
    }

    @Test
    fun `padding, clamping and rejection match the decoder`() {
        // sample 1: no pad, borders used as-is
        assertArrayEquals(intArrayOf(5, 6, 7, 8), OverlayMapping.ssivCrop(100, 100, 1, 100, 100, intArrayOf(5, 6, 7, 8)))
        // sample 2: pad clamps at 0 on the left/top, clamps to the image on the right/bottom
        assertArrayEquals(intArrayOf(0, 0, 2001, 2000), OverlayMapping.ssivCrop(2001, 2000, 2, 1001, 1000, intArrayOf(0, 0, 1001, 1000)))
        assertArrayEquals(intArrayOf(18, 38, 104, 64), OverlayMapping.ssivCrop(4000, 4000, 2, 2000, 2000, intArrayOf(10, 20, 50, 30)))
        // borders outside the frame or empty -> no crop (decoder keeps the full image)
        assertNull(OverlayMapping.ssivCrop(100, 100, 1, 100, 100, intArrayOf(90, 0, 20, 10)))
        assertNull(OverlayMapping.ssivCrop(100, 100, 1, 100, 100, intArrayOf(-1, 0, 10, 10)))
        assertNull(OverlayMapping.ssivCrop(100, 100, 1, 100, 100, intArrayOf(0, 0, 10)))
    }

    private companion object {
        const val PINNED = "72a0537151"
    }
}
