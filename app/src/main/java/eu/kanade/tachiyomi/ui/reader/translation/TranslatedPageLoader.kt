package eu.kanade.tachiyomi.ui.reader.translation

import android.content.Context
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.translation.TranslationGraph
import eu.kanade.tachiyomi.ui.reader.loader.PageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import mihon.core.metro.metroGraph

/** Translation: a chapter whose original was deleted after translating reads its stored translated pages. */
internal class TranslatedPageLoader(private val files: List<UniFile>) : PageLoader() {

    override var isLocal: Boolean = true

    override suspend fun getPages(): List<ReaderPage> = files.mapIndexed { i, f ->
        ReaderPage(i).apply {
            stream = { f.openInputStream() }
            status = Page.State.Ready
        }
    }

    override suspend fun loadPage(page: ReaderPage) = Unit

    companion object {
        suspend fun forChapter(context: Context, chapter: ReaderChapter): PageLoader? {
            val graph = context.metroGraph<TranslationGraph>()
            val id = chapter.chapter.id
            if (!graph.translationStorage.isOriginalDeleted(id)) return null
            return graph.backgroundTranslation.storedPages(id).takeIf { it.isNotEmpty() }?.let(::TranslatedPageLoader)
        }
    }
}
