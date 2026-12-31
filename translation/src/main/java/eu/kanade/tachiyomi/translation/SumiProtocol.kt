package eu.kanade.tachiyomi.translation

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * kotlinx.serialization models for the Sumi protocol v1.
 *
 * Only `GET /v1/info` and the shared error object are modelled here; jobs and SSE come later.
 */
@Serializable
data class SumiInfo(
    val protocol: Int,
    val server: String,
    val device: String,
    val languages: SumiLanguages = SumiLanguages(),
    val formats: List<String> = emptyList(),
    val stages: List<String> = emptyList(),
    val defaults: SumiDefaults = SumiDefaults(),
    @SerialName("server_fetch")
    val serverFetch: Boolean = false,
    val context: SumiContext = SumiContext(),
    val models: Map<String, List<String>> = emptyMap(),
    @SerialName("max_upload_bytes")
    val maxUploadBytes: Long = 0,
    @SerialName("max_inline_bytes")
    val maxInlineBytes: Long = 0,
    /** Resolved model tier (newer servers; null = not reported). */
    val tier: String? = null,
    /** Translator per source language: "local", "none" or an endpoint profile (newer servers). */
    val translators: Map<String, String> = emptyMap(),
    /** Per source language routed to a prompt-taking translator: the options it honours (newer servers). */
    @SerialName("translator_features")
    val translatorFeatures: Map<String, SumiTranslatorFeatures> = emptyMap(),
)

@Serializable
data class SumiTranslatorFeatures(
    val instructions: Boolean = false,
    val vision: Boolean = false,
)

/** The server honours custom instructions for at least one source language. */
val SumiInfo.supportsInstructions: Boolean get() = translatorFeatures.values.any { it.instructions }

/** At least one source language is routed to a translator that accepts the page image. */
val SumiInfo.supportsPageImage: Boolean get() = translatorFeatures.values.any { it.vision }

/** Longest custom instructions the protocol accepts (characters, trimmed). */
const val MAX_INSTRUCTIONS = 2000

@Serializable
data class SumiLanguages(
    val source: List<String> = emptyList(),
    val target: List<String> = emptyList(),
)

@Serializable
data class SumiDefaults(
    @SerialName("target_lang")
    val targetLang: String = "en",
    val format: String = "webp",
    val quality: Int = 95,
    val instructions: String = "",
    val vision: Boolean = false,
)

@Serializable
data class SumiContext(
    @SerialName("default_depth")
    val defaultDepth: Int = 0,
    @SerialName("max_depth")
    val maxDepth: Int = 0,
)

@Serializable
data class SumiError(
    val code: String,
    val message: String = "",
    val stage: String? = null,
    val retryable: Boolean = false,
    @SerialName("request_id")
    val requestId: String? = null,
)

/** A model listed by `/v1/info`; a trailing `*` marks the server's default choice. */
data class SumiModel(val id: String, val isDefault: Boolean)

fun SumiInfo.modelsFor(category: String): List<SumiModel> =
    models[category].orEmpty().map { raw ->
        SumiModel(
            id = raw.removeSuffix("*"),
            isDefault = raw.endsWith("*"),
        )
    }

/** The model each stage uses (the `*` entry, else the first). */
fun SumiInfo.activeModels(): List<Pair<String, String>> =
    models.mapNotNull { (stage, list) ->
        val m = list.firstOrNull { it.endsWith("*") } ?: list.firstOrNull() ?: return@mapNotNull null
        stage to m.removeSuffix("*")
    }

/** Shared JSON configuration: tolerate fields added by newer servers. */
object SumiProtocol {
    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true

        // Absent, not null: older servers rejected `"x": null`.
        explicitNulls = false
    }
}

/** Encodes/decodes the cached last `/v1/info` preference value. */
object SumiInfoCache {
    fun encode(info: SumiInfo): String = SumiProtocol.json.encodeToString(info)

    fun decode(raw: String): SumiInfo? {
        if (raw.isBlank()) return null
        return try {
            SumiProtocol.json.decodeFromString<SumiInfo>(raw)
        } catch (_: Exception) {
            null
        }
    }
}
