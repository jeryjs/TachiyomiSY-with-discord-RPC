package eu.kanade.tachiyomi.translation

import dev.zacsweers.metro.Inject
import tachiyomi.domain.manga.model.Manga

/**
 * The single entry point for the reader and the downloader: current prefs, the manga's language
 * hint and its per-manga mode (a plain pref keyed by manga id, so any caller holding the [Manga]
 * reads it reliably). Local DB and prefs only, no network.
 */
@Inject
class AutoTranslatePolicy(
    private val prefs: TranslationPreferences,
    private val languageHint: MangaLanguageHint,
) {
    data class Decision(val translate: Boolean, val contentLang: String?)

    /**
     * [trigger]: the caller's mode (reader = while reading, downloader = after download); each honours only its own.
     * [modeMangaId]: whose per-manga mode applies (the merged parent when reading a merged child).
     */
    suspend fun decide(
        manga: Manga,
        sourceLang: String?,
        trigger: AutoTranslateTrigger,
        modeMangaId: Long = manga.id,
    ): Decision {
        val hint = runCatching { languageHint.await(manga) }.getOrNull()
        val translate = AutoTranslateFilter.shouldAutoTranslate(
            sourceId = manga.source,
            sourceLang = sourceLang,
            mangaLangHint = hint,
            targetLang = prefs.targetLanguage.get(),
            settings = prefs.autoTranslateSettings(),
            trigger = trigger,
            mangaMode = prefs.mangaMode(modeMangaId).get(),
        )
        return Decision(translate, hint ?: sourceLang)
    }
}
