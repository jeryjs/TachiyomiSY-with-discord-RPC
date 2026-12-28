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
        val settings = AutoTranslateSettings(enabled = true, autoTranslate = true, sourceIds = setOf("6"))
        assertFalse(AutoTranslateFilter.shouldAutoTranslate(6L, "all", hint, "en", settings))
    }

    @Test
    fun `source entries keep stubs, dedupe and sort by label`() {
        val entries = autoTranslateSourceEntries(
            listOf(StubSource(2L, "ja", "beta"), StubSource(1L, "en", "Alpha"), StubSource(2L, "ja", "beta")),
        )
        assertEquals(listOf("1" to "Alpha (EN)", "2" to "beta (JA)"), entries)
    }
}
