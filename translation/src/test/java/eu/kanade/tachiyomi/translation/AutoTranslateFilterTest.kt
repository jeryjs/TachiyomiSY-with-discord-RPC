package eu.kanade.tachiyomi.translation

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AutoTranslateFilterTest {

    private val on = AutoTranslateSettings(enabled = true, autoTranslate = true, sourceIds = setOf("1", "2"))

    private fun decide(
        sourceId: Long = 1,
        sourceLang: String? = "ja",
        hint: String? = null,
        target: String = "en",
        settings: AutoTranslateSettings = on,
    ) = AutoTranslateFilter.shouldAutoTranslate(sourceId, sourceLang, hint, target, settings)

    @Test
    fun `master switch off blocks`() = assertFalse(decide(settings = on.copy(enabled = false)))

    @Test
    fun `auto-translate off blocks`() = assertFalse(decide(settings = on.copy(autoTranslate = false)))

    @Test
    fun `unselected source blocks`() = assertFalse(decide(sourceId = 3))

    @Test
    fun `default prefs select no source`() =
        assertFalse(decide(settings = on.copy(sourceIds = emptySet())))

    @Test
    fun `foreign source language translates`() = assertTrue(decide(sourceLang = "ja"))

    @Test
    fun `source already in target language is skipped`() = assertFalse(decide(sourceLang = "en"))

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
