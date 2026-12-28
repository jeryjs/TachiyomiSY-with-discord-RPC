package eu.kanade.tachiyomi.translation

import dev.icerock.moko.resources.StringResource
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.getEnum
import tachiyomi.i18n.MR
import tachiyomi.i18n.sy.SYMR

/**
 * Preferences of the Sumi translation connector.
 *
 * Defaults follow docs/DECISIONS.md: off by default, WebP 95 shared by upload and download (D9),
 * streaming on (D6), translate-after-download off, "server" context depth (D19), chapter button
 * in download mode (D11).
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

    /** Translate after download. */
    val autoTranslate: Preference<Boolean> =
        preferenceStore.getBoolean("pref_translation_auto_translate", false)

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

    /** Chapter download button mode (D11). */
    val buttonMode: Preference<ButtonMode> = preferenceStore.getEnum(
        "pref_translation_button_mode",
        ButtonMode.DOWNLOAD,
    )

    enum class CompressionFormat(val titleRes: StringResource) {
        WEBP(SYMR.strings.sumi_compression_webp),
        JPEG(SYMR.strings.sumi_compression_jpeg),
        AUTO(SYMR.strings.sumi_compression_auto),
    }

    enum class ButtonMode(val titleRes: StringResource) {
        DOWNLOAD(MR.strings.action_download),
        TRANSLATE(SYMR.strings.sumi_translate),
    }

    companion object {
        const val CONTEXT_DEPTH_SERVER = "server"
    }
}
