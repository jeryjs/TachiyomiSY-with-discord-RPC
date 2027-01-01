package eu.kanade.tachiyomi.translation

import java.util.Locale

/** Per-manga auto-translate override, set in the reader's settings sheet. */
enum class MangaTranslateMode { DEFAULT, ON, OFF }

/** When auto-translate runs (settings multi-select; persisted by [key]). None selected = auto-translate off. */
enum class AutoTranslateTrigger(val key: String) {
    READING("reading"),
    DOWNLOAD("download"),
    ;

    companion object {
        /** Pref default: every trigger. */
        val DEFAULT_KEYS: Set<String> = entries.mapTo(LinkedHashSet()) { it.key }

        /** Unknown keys are ignored. */
        fun fromKeys(keys: Set<String>): Set<AutoTranslateTrigger> = entries.filterTo(LinkedHashSet()) { it.key in keys }
    }
}

/** Snapshot of the prefs that gate auto-translate. */
data class AutoTranslateSettings(
    val enabled: Boolean,
    val triggers: Set<AutoTranslateTrigger>,
    val sourceIds: Set<String>,
)

/**
 * Pure auto-translate decision for reading and downloads. Manual "Translate" ignores it.
 *
 * Order: master switch off → never; per-manga On/Off → wins over everything below; [trigger] (while
 * reading / after download) not selected → never; sources selected → only those (none selected =
 * every source); finally skip when the content language already equals the target.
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
        trigger: AutoTranslateTrigger,
        mangaMode: MangaTranslateMode = MangaTranslateMode.DEFAULT,
    ): Boolean {
        if (!settings.enabled) return false
        when (mangaMode) {
            MangaTranslateMode.ON -> return true
            MangaTranslateMode.OFF -> return false
            MangaTranslateMode.DEFAULT -> Unit
        }
        if (trigger !in settings.triggers) return false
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
