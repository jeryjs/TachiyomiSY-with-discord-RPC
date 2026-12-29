package eu.kanade.tachiyomi.translation

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ImageSwapTest {

    @Test
    fun `fades only when animators are on and power saver is off`() {
        ImageSwap.policy(animatorsEnabled = true, powerSave = false, ms = 150L) shouldBe 150L
        ImageSwap.policy(animatorsEnabled = false, powerSave = false, ms = 150L) shouldBe 0L
        ImageSwap.policy(animatorsEnabled = true, powerSave = true, ms = 150L) shouldBe 0L
        ImageSwap.policy(animatorsEnabled = false, powerSave = true, ms = 120L) shouldBe 0L
    }

    @Test
    fun `durations stay short`() {
        ImageSwap.SWAP_FADE_MS shouldBe 150L
        ImageSwap.PATCH_FADE_MS shouldBe 120L
    }
}
