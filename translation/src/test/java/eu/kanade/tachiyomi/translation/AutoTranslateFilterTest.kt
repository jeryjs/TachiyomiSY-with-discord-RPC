package eu.kanade.tachiyomi.translation

import eu.kanade.tachiyomi.translation.AutoTranslateTrigger.DOWNLOAD
import eu.kanade.tachiyomi.translation.AutoTranslateTrigger.READING
import eu.kanade.tachiyomi.translation.MangaTranslateMode.DEFAULT
import eu.kanade.tachiyomi.translation.MangaTranslateMode.OFF
import eu.kanade.tachiyomi.translation.MangaTranslateMode.ON
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AutoTranslateFilterTest {

    private val all = AutoTranslateSettings(enabled = true, triggers = setOf(READING, DOWNLOAD), sourceIds = emptySet())
    private val picked = all.copy(sourceIds = setOf("1", "2"))

    private fun decide(
        sourceId: Long = 1,
        sourceLang: String? = "ja",
        hint: String? = null,
        target: String = "en",
        settings: AutoTranslateSettings = all,
        mode: MangaTranslateMode = DEFAULT,
        trigger: AutoTranslateTrigger = READING,
    ) = AutoTranslateFilter.shouldAutoTranslate(sourceId, sourceLang, hint, target, settings, trigger, mode)

    @Test
    fun `master switch off blocks even a per-manga On`() {
        assertFalse(decide(settings = all.copy(enabled = false)))
        assertFalse(decide(settings = all.copy(enabled = false), mode = ON))
    }

    @Test
    fun `no trigger selected is off unless the manga is On`() {
        val off = all.copy(triggers = emptySet())
        for (t in AutoTranslateTrigger.entries) {
            assertFalse(decide(settings = off, trigger = t))
            assertTrue(decide(settings = off, trigger = t, mode = ON))
        }
    }

    @Test
    fun `each caller honours only its own trigger`() {
        assertTrue(decide(trigger = READING))
        assertTrue(decide(trigger = DOWNLOAD))
        val reading = all.copy(triggers = setOf(READING))
        assertTrue(decide(settings = reading, trigger = READING))
        assertFalse(decide(settings = reading, trigger = DOWNLOAD))
        val download = all.copy(triggers = setOf(DOWNLOAD))
        assertFalse(decide(settings = download, trigger = READING))
        assertTrue(decide(settings = download, trigger = DOWNLOAD))
        // the trigger gate comes before the source list and language skip, which still apply
        assertFalse(decide(sourceId = 3, settings = reading.copy(sourceIds = setOf("1")), trigger = READING))
        assertFalse(decide(sourceLang = "en", settings = download, trigger = DOWNLOAD))
    }

    @Test
    fun `trigger keys are stable, default to both, and ignore unknown keys`() {
        assertEquals(setOf("reading", "download"), AutoTranslateTrigger.DEFAULT_KEYS)
        assertEquals(setOf(READING, DOWNLOAD), AutoTranslateTrigger.fromKeys(AutoTranslateTrigger.DEFAULT_KEYS))
        assertEquals(setOf(DOWNLOAD), AutoTranslateTrigger.fromKeys(setOf("download", "bogus")))
        assertTrue(AutoTranslateTrigger.fromKeys(emptySet()).isEmpty())
    }

    @Test
    fun `no source selected means every source`() {
        assertTrue(decide(sourceId = 99, sourceLang = "ja"))
        assertTrue(decide(sourceId = 98, sourceLang = "ko"))
    }

    @Test
    fun `no source selected still skips the target language`() = assertFalse(decide(sourceId = 99, sourceLang = "en"))

    @Test
    fun `selected sources are the only ones`() {
        assertTrue(decide(sourceId = 1, settings = picked))
        assertFalse(decide(sourceId = 3, settings = picked))
    }

    @Test
    fun `selected source in the target language is skipped`() =
        assertFalse(decide(sourceId = 2, sourceLang = "en", settings = picked))

    @Test
    fun `per-manga On overrides source list and language skip`() {
        assertTrue(decide(sourceId = 3, settings = picked, mode = ON))
        assertTrue(decide(sourceLang = "en", mode = ON))
        assertTrue(decide(sourceLang = "all", hint = "en", mode = ON))
    }

    @Test
    fun `per-manga Off blocks a source that would translate`() {
        assertFalse(decide(sourceLang = "ja", mode = OFF))
        assertFalse(decide(sourceId = 1, settings = picked, mode = OFF))
    }

    @Test
    fun `regional subtags compare by primary subtag`() {
        assertFalse(decide(sourceLang = "pt-BR", target = "pt"))
        assertFalse(decide(sourceLang = "EN", target = "en-US"))
        assertFalse(decide(sourceLang = "zh_Hant", target = "zh-Hans"))
        assertTrue(decide(sourceLang = "es-419", target = "en"))
    }

    @Test
    fun `EH hint overrides source language`() {
        assertFalse(decide(sourceLang = "ja", hint = "en"))
        assertTrue(decide(sourceLang = "en", hint = "ja"))
    }

    @Test
    fun `all source uses hint`() {
        assertFalse(decide(sourceLang = "all", hint = "en"))
        assertTrue(decide(sourceLang = "all", hint = "ja"))
    }

    @Test
    fun `all or multi source without hint translates`() {
        assertTrue(decide(sourceLang = "all", hint = null))
        assertTrue(decide(sourceLang = "multi", hint = null))
        assertTrue(decide(sourceLang = "", hint = null))
        assertTrue(decide(sourceLang = null, hint = null))
    }

    @Test
    fun `missing or non-specific hint falls back to source language`() {
        assertFalse(decide(sourceLang = "en", hint = null))
        assertFalse(decide(sourceLang = "en", hint = ""))
        assertFalse(decide(sourceLang = "en", hint = "und"))
        assertTrue(decide(sourceLang = "ja", hint = "  "))
    }

    @Test
    fun `blank target translates`() = assertTrue(decide(sourceLang = "en", target = ""))

    @Test
    fun `primary subtag`() {
        assertEquals("pt", AutoTranslateFilter.primarySubtag(" PT-br "))
        assertNull(AutoTranslateFilter.primarySubtag("all"))
        assertNull(AutoTranslateFilter.primarySubtag(null))
    }
}
