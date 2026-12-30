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
 * Preferences of the Sumi translation connector.
 *
 * Defaults follow docs/DECISIONS.md: off by default, WebP 95 shared by upload and download (D9),
 * streaming on (D6), auto-translate on (D29; the master switch is off), "server" context depth (D19).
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

    /** Shared by upload and download (D9). */
    val compressionFormat: Preference<CompressionFormat> = preferenceStore.getEnum(
        "pref_translation_compression_format",
        CompressionFormat.WEBP,
    )

    /** Shared by upload and download (D9). */
    val compressionQuality: Preference<Int> = preferenceStore.getInt("pref_translation_compression_quality", 95)

    /** Reader stream mode (D6). */
    val stream: Preference<Boolean> = preferenceStore.getBoolean("pref_translation_stream", true)

    /** Outline detected bubbles: live overlay and final page (server option `debug_boxes`). */
    // P7: pages ahead of the current one translated in the background (0 = off)
    val prefetchPages: Preference<Int> = preferenceStore.getInt("pref_translation_prefetch_pages", 3)

    val prefetchNextChapter: Preference<Boolean> = preferenceStore.getBoolean("pref_translation_prefetch_next_chapter", false)

    val debugBoxes: Preference<Boolean> = preferenceStore.getBoolean("pref_translation_debug_boxes", false)

    /** Where the per-page progress ring and its error icon sit (one spot for both). */
    val markPosition: Preference<MarkPosition> = preferenceStore.getEnum(
        "pref_translation_mark_position",
        MarkPosition.BOTTOM_CENTER,
    )

    /** Auto-translate while reading and after download (D22, D29). */
    val autoTranslate: Preference<Boolean> =
        preferenceStore.getBoolean("pref_translation_auto_translate", true)

    /** Source ids (as strings) to auto-translate (D22). Empty (default) = every source. */
    val autoTranslateSources: Preference<Set<String>> =
        preferenceStore.getStringSet("pref_translation_auto_translate_sources", emptySet())

    /** Bottom-bar chapter button (D29). Page long-press "Translate page" stays either way. */
    val showReaderButton: Preference<Boolean> = preferenceStore.getBoolean("pref_translation_reader_button", true)

    /** Per-manga override of the auto-translate rules (D22), set in the reader's settings sheet. */
    fun mangaMode(mangaId: Long): Preference<MangaTranslateMode> =
        preferenceStore.getEnum("pref_translation_manga_mode_$mangaId", MangaTranslateMode.DEFAULT)

    /** D10: what happens to the downloaded pages once every page of a chapter is translated. */
    val afterTranslating: Preference<AfterTranslating> =
        preferenceStore.getEnum("pref_translation_after_translating", AfterTranslating.KEEP_ORIGINAL)

    /** D8: source ids whose images the server must not fetch (deterministic fetch failures). */
    val serverFetchBlacklist: Preference<Set<String>> =
        preferenceStore.getStringSet("pref_translation_fetch_blacklist", emptySet())

    fun autoTranslateSettings() = AutoTranslateSettings(
        enabled = enabled.get(),
        autoTranslate = autoTranslate.get(),
        sourceIds = autoTranslateSources.get(),
    )

    /**
     * Cross-page context depth (D19). [CONTEXT_DEPTH_SERVER] uses the server's default depth from
     * `/v1/info`; numeric depths up to `context.max_depth` become selectable once `/v1/info` has
     * been fetched.
     */
    val contextDepth: Preference<String> = preferenceStore.getString(
        "pref_translation_context_depth",
        CONTEXT_DEPTH_SERVER,
    )

    /** Last successful `/v1/info` response (JSON), so server choices survive app restarts. */
    val infoCache: Preference<String> = preferenceStore.getString("pref_translation_info_cache", "")

    /** Selected model id per `/v1/info` model category; empty means "Server default". */
    fun model(category: String): Preference<String> =
        preferenceStore.getString("pref_translation_model_${category.lowercase()}", "")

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
        const val CONTEXT_DEPTH_SERVER = "server"
    }
}
