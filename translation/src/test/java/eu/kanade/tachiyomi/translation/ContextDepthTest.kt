package eu.kanade.tachiyomi.translation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ContextDepthTest {
    private fun info(max: Int) = SumiInfo(protocol = 1, server = "s", device = "d", context = SumiContext(defaultDepth = 1, maxDepth = max))

    @Test
    fun `server default is omitted`() {
        assertNull(ContextDepth.resolve(TranslationPreferences.CONTEXT_DEPTH_SERVER, info(8)))
    }

    @Test
    fun `numeric depth is sent and clamped to max_depth`() {
        assertEquals(3, ContextDepth.resolve("3", info(8)))
        assertEquals(0, ContextDepth.resolve("0", info(8)))
        assertEquals(4, ContextDepth.resolve("9", info(4)))
        assertEquals(5, ContextDepth.resolve("5", null))
        assertNull(ContextDepth.resolve("junk", info(8)))
    }

    @Test
    fun `depth reaches the job request json`() {
        val req = SumiJobRequest(image = SumiImageRef("a".repeat(64)), context = SumiJobContext(depth = ContextDepth.resolve("2", info(8))))
        val json = SumiProtocol.json.encodeToString(SumiJobRequest.serializer(), req)
        assertTrue(json.contains("\"depth\":2"), json)
        val none = SumiJobRequest(image = SumiImageRef("a".repeat(64)), context = SumiJobContext(depth = ContextDepth.resolve("server", info(8))))
        assertFalse(SumiProtocol.json.encodeToString(SumiJobRequest.serializer(), none).contains("depth"))
    }
}
