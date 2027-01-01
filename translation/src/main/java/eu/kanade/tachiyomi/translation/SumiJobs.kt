package eu.kanade.tachiyomi.translation

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.security.MessageDigest

/** Protocol v1 job models ("POST /v1/jobs", "Job state"). */
@Serializable
data class SumiPosition(
    val series: String,
    val chapter: Double,
    @SerialName("chapter_key") val chapterKey: String,
    val page: Int,
)

@Serializable
data class SumiJobContext(
    val position: SumiPosition? = null,
    val depth: Int? = null,
    val client: String? = null,
    @SerialName("source_id") val sourceId: String? = null,
    val manga: String? = null,
)

/**
 * `context.depth` for POST /v1/jobs from the client setting: null (omitted) = the server's default;
 * a number is clamped to the cached `/v1/info` context.max_depth so the server never answers 400.
 */
object ContextDepth {
    const val DEFAULT = 1

    /** The depth sent with every job: the setting (default 1), clamped to the server's max_depth. */
    fun resolve(setting: String, info: SumiInfo?): Int {
        val d = (setting.toIntOrNull() ?: DEFAULT).coerceAtLeast(0)
        val max = info?.context?.maxDepth ?: return d
        return d.coerceAtMost(max.coerceAtLeast(0))
    }
}

@Serializable
data class SumiImageRef(val sha256: String)

@Serializable
data class SumiJobOptions(
    @SerialName("source_lang") val sourceLang: String? = null,
    @SerialName("target_lang") val targetLang: String? = null,
    val format: String? = null,
    val quality: Int? = null,
    /** Sent only when on (null is omitted), so the job id matches a default request. */
    @SerialName("debug_boxes") val debugBoxes: Boolean? = null,
    /** Custom instructions; sent only when the server advertises them (null is omitted). */
    val instructions: String? = null,
    /** Send the page image; sent only when the server advertises it (null is omitted). */
    val vision: Boolean? = null,
)

@Serializable
data class SumiJobRequest(
    val image: SumiImageRef,
    val options: SumiJobOptions = SumiJobOptions(),
    val context: SumiJobContext? = null,
    val priority: String? = null,
    val force: Boolean = false,
)

@Serializable
data class SumiJobState(
    val id: String,
    val state: String,
    val stage: String? = null,
    @SerialName("queue_position") val queuePosition: Int? = null,
    val result: String? = null,
    val error: SumiError? = null,
    /** done, but some text was left untranslated: the server reruns it on the next request; never cache it. */
    val partial: Boolean = false,
) {
    val isTerminal: Boolean get() = state in TERMINAL

    companion object {
        val TERMINAL = setOf("done", "failed", "cancelled")
    }
}

/** Position keys, computed on the phone. */
object SumiPositionKeys {
    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun series(sourceId: Long, mangaUrl: String): String =
        sha256Hex("$sourceId\n$mangaUrl".toByteArray(Charsets.UTF_8))

    fun chapterKey(chapterUrl: String): String = sha256Hex(chapterUrl.toByteArray(Charsets.UTF_8))

    fun position(sourceId: Long, mangaUrl: String, chapterUrl: String, chapterNumber: Double, pageIndex: Int) =
        SumiPosition(
            series = series(sourceId, mangaUrl),
            chapter = if (chapterNumber.isFinite() && chapterNumber >= 0) chapterNumber else -1.0,
            chapterKey = chapterKey(chapterUrl),
            page = pageIndex,
        )
}

/** `options.source_lang`: the manga/source content language if the server lists it, else "auto". */
object SumiSourceLang {
    const val AUTO = "auto"

    fun resolve(hint: String?, supported: List<String>): String {
        val primary = hint?.trim()?.substringBefore('-')?.substringBefore('_')?.lowercase()
            ?.takeIf { it.isNotEmpty() } ?: return AUTO
        return supported.firstOrNull { it.equals(primary, ignoreCase = true) } ?: AUTO
    }
}

/**
 * `options.target_lang`: the chosen target if the server lists it, else the server's default. A
 * target saved from an older server list (es, fr, ...) that the server no longer offers would
 * otherwise fail every page with 400.
 */
object SumiTargetLang {
    fun resolve(chosen: String, supported: List<String>, serverDefault: String?): String {
        if (supported.isEmpty()) return chosen
        supported.firstOrNull { it.equals(chosen.trim(), ignoreCase = true) }?.let { return it }
        return serverDefault?.takeIf { it.isNotBlank() } ?: supported.first()
    }
}

/** Auto rule: send the original unless a re-encode at the shared format/quality is smaller. */
object UploadRule {
    fun interface Encoder {
        /** Returns the re-encoded bytes, or null when the image can't be decoded/encoded. */
        fun encode(original: ByteArray, format: String, quality: Int): ByteArray?
    }

    data class Choice(val bytes: ByteArray, val reencoded: Boolean)

    /**
     * an already-lossy page (JPEG, lossy WebP) re-encoded at quality >= [PASSTHROUGH_QUALITY] only
     * adds loss and is not smaller, so it is sent as-is without paying a full decode+encode
     * (~2.4 s per page on the M52). PNG and other sources still try the re-encode.
     */
    fun choose(original: ByteArray, format: String, quality: Int, encoder: Encoder): Choice {
        if (quality >= PASSTHROUGH_QUALITY && isLossy(original)) return Choice(original, false)
        val re = runCatching { encoder.encode(original, format, quality) }.getOrNull()
        return if (re != null && re.isNotEmpty() && re.size < original.size) {
            Choice(re, true)
        } else {
            Choice(original, false)
        }
    }

    const val PASSTHROUGH_QUALITY = 90

    fun isLossy(b: ByteArray): Boolean {
        if (b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte()) return true
        if (b.size < 16 || String(b, 0, 4, Charsets.ISO_8859_1) != "RIFF" || String(b, 8, 4, Charsets.ISO_8859_1) != "WEBP") return false
        // VP8 = lossy; VP8X (extended) is lossy unless it carries an ALPH-free VP8L chunk: be conservative
        return String(b, 12, 4, Charsets.ISO_8859_1) == "VP8 "
    }
}

/** Client-side view of a failure, mapped from the protocol error table. */
data class SumiFailure(
    val code: String,
    val message: String,
    val stage: String? = null,
    val retryable: Boolean = false,
    val httpStatus: Int? = null,
    val requestId: String? = null,
    val retryAfterSeconds: Long? = null,
) {
    /** Deterministic server-fetch failures blacklist the source; network errors never do. */
    val blacklistsSource: Boolean get() = code == "fetch_forbidden" || code == "fetch_bad_image"
}

object SumiErrorMapper {
    private val RETRYABLE = setOf("blob_missing", "hash_mismatch", "fetch_timeout", "busy", "cancelled", "internal")

    fun fromError(error: SumiError, httpStatus: Int? = null, retryAfter: Long? = null) = SumiFailure(
        code = error.code,
        message = error.message.ifBlank { error.code.replace('_', ' ') },
        stage = error.stage,
        retryable = error.retryable || error.code in RETRYABLE,
        httpStatus = httpStatus,
        requestId = error.requestId,
        retryAfterSeconds = retryAfter,
    )

    fun fromHttp(status: Int, error: SumiError?, requestId: String?, retryAfter: Long?): SumiFailure {
        if (error != null && error.code.isNotBlank()) {
            return fromError(error, status, retryAfter).let { if (it.requestId == null) it.copy(requestId = requestId) else it }
        }
        val code = when (status) {
            401 -> "unauthorized"
            400 -> "bad_request"
            404 -> "not_found"
            409 -> "blob_missing"
            413 -> "too_large"
            415 -> "unsupported_image"
            503 -> "busy"
            500 -> "internal"
            else -> "http_$status"
        }
        return SumiFailure(
            code = code,
            message = "Server returned HTTP $status",
            retryable = code in RETRYABLE || status >= 500 || status == 429,
            httpStatus = status,
            requestId = requestId,
            retryAfterSeconds = retryAfter,
        )
    }
}

class SumiException(val failure: SumiFailure) : Exception("${failure.code}: ${failure.message}")
