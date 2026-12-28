package eu.kanade.tachiyomi.translation

import java.util.Locale

/** Snapshot of the prefs that gate translate-after-download (D22). */
data class AutoTranslateSettings(
    val enabled: Boolean,
    val autoTranslate: Boolean,
    val sourceIds: Set<String>,
)

/**
 * Pure decision for translate-after-download (D22). Manual "Translate" ignores it.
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
    ): Boolean {
        if (!settings.enabled || !settings.autoTranslate) return false
        if (sourceId.toString() !in settings.sourceIds) return false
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
