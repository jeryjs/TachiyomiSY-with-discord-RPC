package eu.kanade.tachiyomi.translation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ContextDepthTest {
    private fun info(max: Int) = SumiInfo(protocol = 1, server = "s", device = "d", context = SumiContext(defaultDepth = 1, maxDepth = max))

    @Test
    fun `default is 1 and always sent`() {
        assertEquals("1", TranslationPreferences.DEFAULT_CONTEXT_DEPTH)
        assertEquals(1, ContextDepth.resolve(TranslationPreferences.DEFAULT_CONTEXT_DEPTH, info(8)))
        assertEquals(1, ContextDepth.resolve("junk", info(8)))
    }

    @Test
    fun `numeric depth is sent and clamped to max_depth`() {
        assertEquals(3, ContextDepth.resolve("3", info(8)))
        assertEquals(0, ContextDepth.resolve("0", info(8)))
        assertEquals(4, ContextDepth.resolve("9", info(4)))
        assertEquals(5, ContextDepth.resolve("5", null))
        assertEquals(0, ContextDepth.resolve("1", info(0)))
    }

    @Test
    fun `depth reaches the job request json`() {
        val req = SumiJobRequest(image = SumiImageRef("a".repeat(64)), context = SumiJobContext(depth = ContextDepth.resolve("2", info(8))))
        val json = SumiProtocol.json.encodeToString(SumiJobRequest.serializer(), req)
        assertTrue(json.contains("\"depth\":2"), json)
    }
}
