package eu.kanade.tachiyomi.translation

import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import tachiyomi.domain.source.model.StubSource

/** One language variant (= one source id) of a source in the auto-translate picker (D29). */
data class AutoTranslateSourceLang(val id: String, val lang: String)

/** A source name with its language variants; the picker's expandable row (D29). */
data class AutoTranslateSourceGroup(val name: String, val languages: List<AutoTranslateSourceLang>) {

    fun selectedCount(selected: Collection<String>): Int = languages.count { it.id in selected }

    /** Source checkbox: all languages selected → clear them all, otherwise select them all. */
    fun toggled(selected: Set<String>): Set<String> {
        val ids = languages.map { it.id }.toSet()
        return if (selectedCount(selected) == ids.size) selected - ids else selected + ids
    }
}

/**
 * Picker groups: installed online sources plus stubs of uninstalled sources that still have library
 * entries, grouped by name. Local source is excluded (nothing is downloaded from it).
 */
fun autoTranslateSourceGroups(sources: List<Source>): List<AutoTranslateSourceGroup> =
    sources
        .filter { it is HttpSource || it is StubSource }
        .distinctBy { it.id }
        .groupBy { it.name }
        .map { (name, variants) ->
            AutoTranslateSourceGroup(
                name = name,
                languages = variants.map { AutoTranslateSourceLang(it.id.toString(), it.lang) }.sortedBy { it.lang },
            )
        }
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
