package eu.kanade.tachiyomi.translation

import dev.zacsweers.metro.Inject
import exh.metadata.metadata.EHentaiSearchMetadata
import exh.metadata.metadata.base.FlatMetadata
import exh.source.isEhBasedManga
import tachiyomi.domain.manga.interactor.GetFlatMetadataById
import tachiyomi.domain.manga.model.Manga
import java.util.Locale

/**
 * Per-manga content language for [AutoTranslateFilter] (D22). Only E-Hentai-based manga have one:
 * SY stores the gallery's "Language" row in [EHentaiSearchMetadata.language] (suffix "TR" split off
 * into `translated`) and the `language:` namespace tags. Reads the local DB only, no network.
 */
@Inject
class MangaLanguageHint(
    private val getFlatMetadataById: GetFlatMetadataById,
) {
    suspend fun await(manga: Manga): String? {
        if (!manga.isEhBasedManga()) return null
        return getFlatMetadataById.await(manga.id)?.let(::fromEhMetadata)
    }

    companion object {
        fun fromEhMetadata(metadata: FlatMetadata): String? {
            val raised = runCatching { metadata.raise<EHentaiSearchMetadata>() }.getOrNull()
            val languageTags = metadata.tags
                .filter { it.namespace == EHentaiSearchMetadata.EH_LANGUAGE_NAMESPACE }
                .map { it.name }
            return EhLanguage.hint(raised?.language, languageTags)
        }
    }
}

/** Maps E-Hentai language names ("Japanese", tag "english") to BCP-47 primary tags. */
object EhLanguage {

    /** `language:` tags that are not languages. */
    private val NON_LANGUAGE = setOf("translated", "rewrite", "speechless", "text cleaned", "n/a", "other")

    /** E-Hentai's language list; anything else falls back to the JVM's English language names. */
    private val KNOWN = mapOf(
        "japanese" to "ja",
        "english" to "en",
        "chinese" to "zh",
        "korean" to "ko",
        "dutch" to "nl",
        "french" to "fr",
        "german" to "de",
        "hungarian" to "hu",
        "italian" to "it",
        "polish" to "pl",
        "portuguese" to "pt",
        "russian" to "ru",
        "spanish" to "es",
        "thai" to "th",
        "vietnamese" to "vi",
    )

    private val byEnglishName by lazy {
        // toLanguageTag() normalises legacy ISO codes (in/iw/ji) to their BCP-47 form (id/he/yi).
        Locale.getISOLanguages()
            .map { Locale.forLanguageTag(it) }
            .associate { it.getDisplayLanguage(Locale.ENGLISH).lowercase(Locale.ROOT) to it.toLanguageTag() }
    }

    fun toBcp47(name: String?): String? {
        val key = name?.trim()?.lowercase(Locale.ROOT)
            ?.takeIf { it.isNotEmpty() && it !in NON_LANGUAGE }
            ?: return null
        return KNOWN[key] ?: byEnglishName[key]
    }

    /** The parsed "Language" field wins; otherwise the first `language:` tag that is a language. */
    fun hint(language: String?, languageTags: List<String>): String? =
        toBcp47(language) ?: languageTags.firstNotNullOfOrNull(::toBcp47)
}
