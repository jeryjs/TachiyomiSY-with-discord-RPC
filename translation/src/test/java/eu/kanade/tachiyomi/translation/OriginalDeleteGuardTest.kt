package eu.kanade.tachiyomi.translation

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OriginalDeleteGuardTest {
    private val marked = mutableSetOf<Long>()
    private val translations = mutableSetOf(1L, 2L)
    private val guard = OriginalDeleteGuard { id, on -> if (on) marked += id else marked -= id }

    /** What the DownloadManager.deleteChapters Translation hook does. */
    private fun hook(ids: List<Long>) = translations.removeAll(guard.deletable(ids).toSet())

    @Test
    fun `delete original keeps the translation, normal delete removes it`() = runBlocking {
        assertTrue(
            guard.deleteOriginal(1) {
                hook(listOf(1))
                true
            },
        )
        assertEquals(setOf(1L, 2L), translations)
        assertEquals(setOf(1L), marked)
        hook(listOf(1, 2))
        assertTrue(translations.isEmpty())
    }

    @Test
    fun `mark is set during the delete and cleared when a filter keeps the original`() = runBlocking {
        assertFalse(
            guard.deleteOriginal(1) {
                assertTrue(1L in marked)
                false
            },
        )
        assertTrue(marked.isEmpty())
        assertFalse(guard.deleteOriginal(2) { error("io") })
        assertTrue(marked.isEmpty())
        assertEquals(listOf(1L, 2L), guard.deletable(listOf(1, 2)))
    }
}
