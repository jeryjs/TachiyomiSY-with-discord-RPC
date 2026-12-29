package eu.kanade.tachiyomi.translation

import kotlinx.serialization.builtins.ListSerializer
import tachiyomi.core.common.preference.Preference

/** Persists the queue across restarts (DownloadStore pattern): one JSON list, so order is the list order. */
class TranslationQueueStore(private val pref: Preference<String>) {
    private val serializer = ListSerializer(TranslationTask.serializer())

    fun restore(): List<TranslationTask> = pref.get().takeIf { it.isNotBlank() }?.let {
        runCatching { SumiProtocol.json.decodeFromString(serializer, it) }.getOrNull()
    }.orEmpty()

    fun save(tasks: List<TranslationTask>) {
        if (tasks.isEmpty()) pref.delete() else pref.set(SumiProtocol.json.encodeToString(serializer, tasks))
    }
}
