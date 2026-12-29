package eu.kanade.tachiyomi.translation

import java.util.Locale

/** Per-manga auto-translate override (D22), set in the reader's settings sheet. */
enum class MangaTranslateMode { DEFAULT, ON, OFF }

/** Snapshot of the prefs that gate auto-translate (D22). */
data class AutoTranslateSettings(
    val enabled: Boolean,
    val autoTranslate: Boolean,
    val sourceIds: Set<String>,
)

/**
 * Pure auto-translate decision for reading and downloads (D22 revised). Manual "Translate" ignores it.
 *
 * Order: master switch off → never; per-manga On/Off → wins over everything below; auto-translate
 * off → never; sources selected → only those (none selected = every source); finally skip when the
 * content language already equals the target.
 *
 * Languages are compared by their primary BCP-47 subtag (`pt-BR` == `pt`). The per-manga hint
 * (e.g. an E-Hentai gallery's language) wins over the source language; non-specific languages
 * (`all`, `multi`, `und`, …) and missing values fall through to the next rule, and when no
 * content language is known the chapter is translated.
 */
object AutoTranslateFilter {

    private val NON_SPECIFIC = setOf("all", "multi", "mul", "und", "zxx", "other")

    fun shouldAutoTranslate(
        sourceId: Long,
        sourceLang: String?,
        mangaLangHint: String?,
        targetLang: String,
        settings: AutoTranslateSettings,
        mangaMode: MangaTranslateMode = MangaTranslateMode.DEFAULT,
    ): Boolean {
        if (!settings.enabled) return false
        when (mangaMode) {
            MangaTranslateMode.ON -> return true
            MangaTranslateMode.OFF -> return false
            MangaTranslateMode.DEFAULT -> Unit
        }
        if (!settings.autoTranslate) return false
        if (settings.sourceIds.isNotEmpty() && sourceId.toString() !in settings.sourceIds) return false
        val target = primarySubtag(targetLang) ?: return true
        val content = primarySubtag(mangaLangHint) ?: primarySubtag(sourceLang) ?: return true
        return content != target
    }

    /** Lower-cased primary language subtag, or null when absent or not a specific language. */
    fun primarySubtag(tag: String?): String? {
        val primary = tag?.trim()
            ?.substringBefore('-')
            ?.substringBefore('_')
            ?.lowercase(Locale.ROOT)
        return primary?.takeIf { it.isNotEmpty() && it !in NON_SPECIFIC }
    }
}
