package eu.kanade.tachiyomi.translation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AutoTranslateSourceToggleTest {

    @Test
    fun `add to an empty list narrows auto-translate to that source`() {
        val r = AutoTranslateSourceToggle.toggle(emptySet(), 5)
        assertEquals(setOf("5"), r.sources)
        assertTrue(r.narrowed)
    }

    @Test
    fun `add to a non-empty list does not narrow`() {
        val r = AutoTranslateSourceToggle.toggle(setOf("1"), 5)
        assertEquals(setOf("1", "5"), r.sources)
        assertFalse(r.narrowed)
    }

    @Test
    fun `remove only the explicitly ticked source, other languages stay`() {
        val r = AutoTranslateSourceToggle.toggle(setOf("5", "6"), 5)
        assertEquals(setOf("6"), r.sources)
        assertFalse(r.narrowed)
    }
}
