package eu.kanade.tachiyomi.translation

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** SSE payloads of GET /v1/jobs/{id}/events (PROTOCOL "SSE"). Geometry: source pixels, rect = [x, y, w, h]. */
@Serializable
data class SumiBlock(
    val id: Int,
    val kind: String = "dialogue",
    val rect: List<Int> = emptyList(),
    val source: String? = null,
    val translation: String? = null,
)

@Serializable
data class SumiPatch(
    val seq: Int,
    val rect: List<Int>,
    val layer: String = "plate",
    val blob: String,
    /** Base64 bytes when the blob fits the stream's `?inline=` limit; otherwise GET the blob. */
    val data: String? = null,
)

@Serializable
data class SumiSnapshot(
    val state: String,
    val stage: String? = null,
    @SerialName("queue_position") val queuePosition: Int? = null,
    val size: List<Int>? = null,
    val blocks: List<SumiBlock> = emptyList(),
    val patches: List<SumiPatch> = emptyList(),
)

sealed interface SumiStreamEvent {
    data class Snapshot(val snapshot: SumiSnapshot) : SumiStreamEvent
    data class Stage(val stage: String?, val queuePosition: Int?) : SumiStreamEvent
    data class Blocks(val blocks: List<SumiBlock>) : SumiStreamEvent
    data class Patch(val patch: SumiPatch) : SumiStreamEvent

    /** [partial]: some text was left untranslated (translator failure) - show it, never cache it. */
    data class Done(val result: String, val partial: Boolean = false) : SumiStreamEvent
    data class Failed(val error: SumiError) : SumiStreamEvent
}

object SumiEventParser {
    @Serializable
    private data class StageData(
        val stage: String? = null,
        @SerialName("queue_position") val queuePosition: Int? = null,
    )

    @Serializable
    private data class BlocksData(val blocks: List<SumiBlock> = emptyList())

    @Serializable
    private data class DoneData(val result: String? = null, val partial: Boolean = false)

    @Serializable
    private data class FailedData(val error: SumiError? = null)

    /**
     * One SSE event. Unknown event names give null (forward compatible); a malformed known event
     * throws [SumiException] `invalid_response`.
     */
    fun parse(type: String?, data: String, json: Json = SumiProtocol.json): SumiStreamEvent? = try {
        when (type) {
            "snapshot" -> SumiStreamEvent.Snapshot(json.decodeFromString(SumiSnapshot.serializer(), data))
            "stage" -> json.decodeFromString(StageData.serializer(), data).let {
                SumiStreamEvent.Stage(it.stage, it.queuePosition)
            }
            "blocks" -> SumiStreamEvent.Blocks(json.decodeFromString(BlocksData.serializer(), data).blocks)
            "patch" -> SumiStreamEvent.Patch(json.decodeFromString(SumiPatch.serializer(), data))
            "done" -> json.decodeFromString(DoneData.serializer(), data).let {
                SumiStreamEvent.Done(it.result ?: throw bad(type), it.partial)
            }
            "failed" -> SumiStreamEvent.Failed(
                json.decodeFromString(FailedData.serializer(), data).error ?: SumiError("internal", "Job failed"),
            )
            else -> null
        }
    } catch (e: SumiException) {
        throw e
    } catch (e: Exception) {
        throw bad(type)
    }

    private fun bad(type: String?) =
        SumiException(SumiFailure("invalid_response", "Server sent a malformed '$type' event"))

    /** [x, y, w, h] with a positive size, else null. */
    fun rect(r: List<Int>): IntArray? =
        if (r.size == 4 && r[2] > 0 && r[3] > 0) intArrayOf(r[0], r[1], r[2], r[3]) else null
}
