package eu.kanade.tachiyomi.ui.reader.translation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.View
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.translation.PageKey
import eu.kanade.tachiyomi.translation.ReaderTranslation
import eu.kanade.tachiyomi.translation.SumiPageException
import eu.kanade.tachiyomi.translation.TranslationErrorDetails
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okio.Buffer
import tachiyomi.core.common.util.system.logcat
import tachiyomi.core.common.util.system.ImageUtil
import java.io.InputStream

/**
 * Sumi (P4): the only :app code of one-shot reader translation. Maps reader types to
 * :translation [PageKey]s; viewers call it from tiny `// Sumi -->` hooks. The WebGPU viewer
 * has no hook, so it always shows originals.
 */
object SumiReader {

    private const val PREFETCH_AHEAD = 3

    private fun source(page: ReaderPage): ReaderPage = (page as? InsertPage)?.parent ?: page

    fun key(vm: ReaderViewModel, page: ReaderPage): PageKey? {
        val p = source(page)
        val rc = p.chapter
        val ch = rc.chapter
        val manga = vm.state.value.mergedManga?.get(ch.mangaId) ?: vm.manga ?: return null
        return PageKey(
            chapterId = ch.id,
            mangaId = ch.mangaId,
            pageIndex = p.index,
            online = rc.pageLoader?.isLocal != true,
            sourceId = manga.source,
            mangaUrl = manga.url,
            chapterUrl = ch.url,
            chapterNumber = ch.chapterNumber,
            sourceLang = vm.readerTranslation.contentLang(ch.mangaId) ?: vm.state.value.source?.lang,
        )
    }

    /** Re-emits the page state whenever its translation toggles, so Ready re-renders. */
    fun states(vm: ReaderViewModel, page: ReaderPage): Flow<Page.State> {
        val p = source(page)
        return combine(page.statusFlow, vm.readerTranslation.pageVersion(p.chapter.chapter.id, p.index)) { s, _ -> s }
    }

    /**
     * Stream to display: the cached/translated page, or [original]. Throws [SumiPageException]
     * on a translation failure (holder shows its error layout). Animated pages stay original.
     */
    suspend fun stream(
        vm: ReaderViewModel,
        page: ReaderPage,
        original: (() -> InputStream)?,
        onError: (Throwable) -> Unit,
    ): (() -> InputStream)? {
        original ?: return null
        return try {
            resolve(vm, page, original)
        } catch (e: SumiPageException) {
            withContext(Dispatchers.Main) { onError(e) }
            null
        }
    }

    private suspend fun resolve(vm: ReaderViewModel, page: ReaderPage, original: () -> InputStream): () -> InputStream {
        val rt = vm.readerTranslation
        if (!rt.enabled) return original
        val key = key(vm, page) ?: return original
        val manga = vm.state.value.mergedManga?.get(key.mangaId) ?: vm.manga
        if (manga != null) rt.decideManga(manga, vm.state.value.source?.lang)
        if (!rt.wantsTranslation(key)) return original
        val t0 = System.nanoTime()
        rt.cachedStream(key)?.let { open ->
            log(key, "cache", t0)
            return open
        }
        val bytes = withContext(Dispatchers.IO) { original().use { it.readBytes() } }
        if (ImageUtil.isAnimatedAndSupported(Buffer().write(bytes))) return original
        prefetch(vm, source(page))
        return when (val d = rt.display(key) { bytes }) {
            ReaderTranslation.Display.Original -> original
            is ReaderTranslation.Display.Translated -> {
                log(key, if (d.fromCache) "cache" else "server", t0)
                d.open
            }
            is ReaderTranslation.Display.Failed -> throw SumiPageException(d.failed)
        }
    }

    private fun log(key: PageKey, how: String, t0: Long) {
        logcat(LogPriority.INFO, tag = "SumiReader") {
            "page ch=${key.chapterId} p=${key.pageIndex} via=$how ms=${(System.nanoTime() - t0) / 1_000_000}"
        }
    }

    private fun prefetch(vm: ReaderViewModel, page: ReaderPage) {
        val pages = page.chapter.pages ?: return
        for (i in page.index + 1..minOf(page.index + PREFETCH_AHEAD, pages.lastIndex)) {
            val next = pages[i]
            val fn = next.stream ?: continue
            if (next.status != Page.State.Ready) continue
            val key = key(vm, next) ?: continue
            vm.readerTranslation.prefetch(key) { fn().use { it.readBytes() } }
        }
    }

    fun onPageSelected(vm: ReaderViewModel, page: ReaderPage) {
        val p = source(page)
        vm.readerTranslation.setCurrent(p.chapter.chapter.id, p.index)
    }

    /** Tap-retry: true if this was a translation failure (handled here). */
    fun retry(vm: ReaderViewModel, page: ReaderPage): Boolean {
        val p = source(page)
        return vm.readerTranslation.retry(p.chapter.chapter.id, p.index)
    }

    /** Long-press on the error layout opens the D12 details dialog with Copy. */
    fun bindError(view: View, vm: ReaderViewModel, error: Throwable?) {
        val failed = (error as? SumiPageException)?.failed
        if (failed == null) {
            view.setOnLongClickListener(null)
            view.isLongClickable = false
            return
        }
        view.setOnLongClickListener {
            val sourceName = vm.state.value.source?.name ?: "-"
            val text = TranslationErrorDetails.format(failed, sourceName, vm.readerTranslation.serverVersion())
            MaterialAlertDialogBuilder(view.context)
                .setTitle("Translation failed")
                .setMessage(text)
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton(android.R.string.copy) { _, _ ->
                    val cm = view.context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("Sumi error", text))
                }
                .show()
            true
        }
    }
}
