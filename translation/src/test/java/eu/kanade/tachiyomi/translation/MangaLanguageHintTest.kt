package eu.kanade.tachiyomi.translation

import exh.metadata.metadata.base.FlatMetadata
import exh.metadata.sql.models.SearchMetadata
import exh.metadata.sql.models.SearchTag
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import tachiyomi.domain.source.model.StubSource

class MangaLanguageHintTest {

    private fun meta(extra: String, vararg languageTags: String) = FlatMetadata(
        metadata = SearchMetadata(1L, null, extra, "123", 0),
        tags = languageTags.map { SearchTag(null, 1L, "language", it, 0) } +
            SearchTag(null, 1L, "female", "english teacher", 0),
        titles = emptyList(),
    )

    @Test
    fun `EH names map to BCP-47`() {
        assertEquals("ja", EhLanguage.toBcp47("Japanese"))
        assertEquals("en", EhLanguage.toBcp47(" english "))
        assertEquals("zh", EhLanguage.toBcp47("Chinese"))
        assertEquals("id", EhLanguage.toBcp47("indonesian"))
        assertNull(EhLanguage.toBcp47("translated"))
        assertNull(EhLanguage.toBcp47("rewrite"))
        assertNull(EhLanguage.toBcp47("N/A"))
        assertNull(EhLanguage.toBcp47(null))
    }

    @Test
    fun `parsed language field wins over tags`() {
        val hint = MangaLanguageHint.fromEhMetadata(
            meta("""{"language":"English","translated":true}""", "translated", "japanese"),
        )
        assertEquals("en", hint)
    }

    @Test
    fun `tags are used when the field is missing, skipping translated and rewrite`() {
        val hint = MangaLanguageHint.fromEhMetadata(meta("{}", "translated", "rewrite", "english"))
        assertEquals("en", hint)
    }

    @Test
    fun `no language anywhere gives no hint`() {
        assertNull(MangaLanguageHint.fromEhMetadata(meta("{}")))
        assertNull(MangaLanguageHint.fromEhMetadata(meta("not json", "speechless")))
    }

    @Test
    fun `EH english gallery on all-language source is skipped for english target`() {
        val hint = MangaLanguageHint.fromEhMetadata(meta("""{"language":"English"}"""))
        val settings = AutoTranslateSettings(enabled = true, triggers = setOf(AutoTranslateTrigger.READING), sourceIds = setOf("6"))
        assertFalse(AutoTranslateFilter.shouldAutoTranslate(6L, "all", hint, "en", settings, AutoTranslateTrigger.READING))
    }

    @Test
    fun `source groups keep stubs, dedupe, group languages and sort by name`() {
        val groups = autoTranslateSourceGroups(
            listOf(
                StubSource(2L, "ja", "beta"),
                StubSource(1L, "en", "Alpha"),
                StubSource(2L, "ja", "beta"),
                StubSource(3L, "en", "beta"),
            ),
        )
        assertEquals(
            listOf(
                AutoTranslateSourceGroup("Alpha", listOf(AutoTranslateSourceLang("1", "en"))),
                AutoTranslateSourceGroup(
                    "beta",
                    listOf(AutoTranslateSourceLang("3", "en"), AutoTranslateSourceLang("2", "ja")),
                ),
            ),
            groups,
        )
    }

    @Test
    fun `source checkbox toggles all its languages`() {
        val g = AutoTranslateSourceGroup("beta", listOf(AutoTranslateSourceLang("3", "en"), AutoTranslateSourceLang("2", "ja")))
        assertEquals(setOf("9", "3", "2"), g.toggled(setOf("9")))
        assertEquals(setOf("9", "3", "2"), g.toggled(setOf("9", "2")))
        assertEquals(setOf("9"), g.toggled(setOf("9", "3", "2")))
        assertEquals(1, g.selectedCount(setOf("2", "7")))
    }
}
