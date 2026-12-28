package eu.kanade.tachiyomi.translation

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import tachiyomi.domain.source.model.StubSource

/**
 * Entries (source id → label) for the auto-translate source picker: installed online sources plus
 * stubs of uninstalled sources that still have library entries. Local source is excluded (nothing
 * is downloaded from it).
 */
fun autoTranslateSourceEntries(sources: List<Source>): List<Pair<String, String>> =
    sources
        .filter { it is HttpSource || it is StubSource }
        .distinctBy { it.id }
        .map { source ->
            val label = if (source.lang.isEmpty()) source.name else "${source.name} (${source.lang.uppercase()})"
            source.id.toString() to label
        }
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.second })
