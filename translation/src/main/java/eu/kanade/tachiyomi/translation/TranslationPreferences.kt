package eu.kanade.tachiyomi.translation

import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum
import tachiyomi.i18n.sy.SYMR

/**
 * Preferences of the translation connector.
 *
 * Defaults: off by default, WebP 95 shared by upload and download,
 * streaming on, auto-translate while reading and after download (the master switch is off), "server" context depth.
 */
@Inject
@SingleIn(AppScope::class)
class TranslationPreferences(
    private val preferenceStore: PreferenceStore,
) {
    val enabled: Preference<Boolean> = preferenceStore.getBoolean("pref_translation_enabled", false)

    val endpoint: Preference<String> = preferenceStore.getString("pref_translation_endpoint", "")

    // Private so backups do not leak the token.
    val token: Preference<String> = preferenceStore.getString(
        Preference.privateKey("pref_translation_token"),
        "",
    )

    /** BCP-47 tag. The choices come from `/v1/info` once a server connection exists. */
    val targetLanguage: Preference<String> = preferenceStore.getString("pref_translation_target_language", "en")

    /** Shared by upload and download. */
    val compressionFormat: Preference<CompressionFormat> = preferenceStore.getEnum(
        "pref_translation_compression_format",
        CompressionFormat.WEBP,
    )

    /** Shared by upload and download. */
    val compressionQuality: Preference<Int> = preferenceStore.getInt("pref_translation_compression_quality", 95)

    /** Reader stream mode. */
    val stream: Preference<Boolean> = preferenceStore.getBoolean("pref_translation_stream", true)

    /** Outline detected bubbles: live overlay and final page (server option `debug_boxes`). */
    // pages ahead of the current one translated in the background (0 = off)
    val prefetchPages: Preference<Int> = preferenceStore.getInt("pref_translation_prefetch_pages", 3)

    val prefetchNextChapter: Preference<Boolean> = preferenceStore.getBoolean("pref_translation_prefetch_next_chapter", false)

    val debugBoxes: Preference<Boolean> = preferenceStore.getBoolean("pref_translation_debug_boxes", false)

    /** Where the per-page progress ring and its error icon sit (one spot for both). */
    val markPosition: Preference<MarkPosition> = preferenceStore.getEnum(
        "pref_translation_mark_position",
        MarkPosition.BOTTOM_CENTER,
    )

    /** When auto-translate runs: [AutoTranslateTrigger] keys, both by default; none selected = off. */
    val autoTranslateTriggers: Preference<Set<String>> =
        preferenceStore.getStringSet("pref_translation_auto_translate_triggers", AutoTranslateTrigger.DEFAULT_KEYS)

    /** Source ids (as strings) to auto-translate. Empty (default) = every source. */
    val autoTranslateSources: Preference<Set<String>> =
        preferenceStore.getStringSet("pref_translation_auto_translate_sources", emptySet())

    /** Bottom-bar chapter button. Page long-press "Translate page" stays either way. */
    val showReaderButton: Preference<Boolean> = preferenceStore.getBoolean("pref_translation_reader_button", true)

    /** Per-manga override of the auto-translate rules, set in the reader's settings sheet. */
    fun mangaMode(mangaId: Long): Preference<MangaTranslateMode> =
        preferenceStore.getEnum("pref_translation_manga_mode_$mangaId", MangaTranslateMode.DEFAULT)

    /** what happens to the downloaded pages once every page of a chapter is translated. */
    val afterTranslating: Preference<AfterTranslating> =
        preferenceStore.getEnum("pref_translation_after_translating", AfterTranslating.KEEP_ORIGINAL)

    /** Online translation cache cap in MB (LRU by chapter); downloaded translations are not counted. */
    val cacheSizeMb: Preference<Int> = preferenceStore.getInt("pref_translation_cache_size", 300)

    /** One-time note shown when a browse "Add to Auto-Translate" narrows an empty list to one source. */
    val narrowNoteShown: Preference<Boolean> =
        preferenceStore.getBoolean(Preference.privateKey("pref_translation_narrow_note_shown"), false)

    /** source ids whose images the server must not fetch (deterministic fetch failures). */
    val serverFetchBlacklist: Preference<Set<String>> =
        preferenceStore.getStringSet("pref_translation_fetch_blacklist", emptySet())

    fun autoTranslateSettings() = AutoTranslateSettings(
        enabled = enabled.get(),
        triggers = AutoTranslateTrigger.fromKeys(autoTranslateTriggers.get()),
        sourceIds = autoTranslateSources.get(),
    )

    /**
     * Cross-page context depth (previous pages the translator reads), always sent and clamped to
     * the server's `context.max_depth`. An advanced setting.
     */
    val contextDepth: Preference<String> = preferenceStore.getString(
        "pref_translation_context_depth",
        DEFAULT_CONTEXT_DEPTH,
    )

    /** Custom instructions for prompt-taking translators (style and wording; max 2000 characters). */
    val instructions: Preference<String> = preferenceStore.getString("pref_translation_instructions", "")

    /** Send the current page image to translators that accept images (not recommended). */
    val sendPageImage: Preference<Boolean> = preferenceStore.getBoolean("pref_translation_send_page_image", false)

    /** Shows the technical rows of the settings screen (each carries an Advanced tag). */
    val showAdvanced: Preference<Boolean> = preferenceStore.getBoolean("pref_translation_show_advanced", false)

    /** Last successful `/v1/info` response (JSON), so server choices survive app restarts. */
    val infoCache: Preference<String> = preferenceStore.getString("pref_translation_info_cache", "")

    enum class CompressionFormat(val titleRes: StringResource) {
        WEBP(SYMR.strings.translation_compression_webp),
        JPEG(SYMR.strings.translation_compression_jpeg),
        AUTO(SYMR.strings.translation_compression_auto),
    }

    enum class AfterTranslating(val titleRes: StringResource) {
        KEEP_ORIGINAL(SYMR.strings.translation_keep_original),
        DELETE_ORIGINAL(SYMR.strings.translation_delete_original),
    }

    enum class MarkPosition(val titleRes: StringResource) {
        TOP_LEFT(SYMR.strings.translation_mark_top_left),
        TOP_CENTER(SYMR.strings.translation_mark_top_center),
        TOP_RIGHT(SYMR.strings.translation_mark_top_right),
        BOTTOM_LEFT(SYMR.strings.translation_mark_bottom_left),
        BOTTOM_CENTER(SYMR.strings.translation_mark_bottom_center),
        BOTTOM_RIGHT(SYMR.strings.translation_mark_bottom_right),
    }

    companion object {
        val DEFAULT_CONTEXT_DEPTH = ContextDepth.DEFAULT.toString()
    }
}
