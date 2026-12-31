package eu.kanade.tachiyomi.ui.reader.translation

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.PointF
import androidx.lifecycle.viewModelScope
import ca.mpreg.imagedecoder.ImageDecoder
import com.davemorrissey.labs.subscaleview.CropBorders
import android.view.View
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.translation.OverlayMapping
import eu.kanade.tachiyomi.translation.PageKey
import eu.kanade.tachiyomi.translation.PageTranslation
import eu.kanade.tachiyomi.translation.ReaderTranslation
import eu.kanade.tachiyomi.translation.StreamOverlay
import eu.kanade.tachiyomi.translation.TranslationPageException
import eu.kanade.tachiyomi.translation.TranslationErrorDetails
import eu.kanade.tachiyomi.translation.TranslationOverlayView
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.DownloadPageLoader
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.viewer.ReaderPageImageView
import eu.kanade.tachiyomi.ui.reader.viewer.webtoon.WebtoonStripImageView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okio.Buffer
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import java.io.InputStream
import java.util.WeakHashMap

/**
 * Translation layer: the only :app code of reader translation. Maps reader types to :translation
 * [PageKey]s and views to overlay mappers; viewers call it from tiny `// Sumi -->` hooks. The
 * WebGPU viewer has no hook, so it always shows originals.
 */
object TranslationReader {


    /** Border-crop rect SSIV shows for a pager overlay (null = whole image / not known yet). */
    private class CropBox {
        @Volatile var rect: IntArray? = null
    }

    private val pagerCrops = WeakHashMap<StreamOverlay, CropBox>()

    /** The prefetch wait of each reader; replaced on every page change. */
    private val prefetchJobs = WeakHashMap<ReaderViewModel, Job>()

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
            path = when (rc.pageLoader) {
                is DownloadPageLoader, is TranslatedPageLoader -> vm.readerTranslation.chapterPath(ch.mangaId, ch)
                else -> null
            },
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

    /** The live overlay of one holder's [host]. Pager maps through SSIV, webtoon by width. */
    fun overlay(host: ReaderPageImageView, vm: ReaderViewModel, webtoon: Boolean): StreamOverlay {
        val pt = PointF()
        val box = if (webtoon) null else CropBox()
        val mapper = if (webtoon) {
            TranslationOverlayView.Mapper { rect, w, h, out ->
                val v = host.translationPageView as? WebtoonStripImageView ?: return@Mapper false
                OverlayMapping.webtoon(rect, w, h, v.width, v.height, v.left.toFloat(), v.top.toFloat(), out)
            }
        } else {
            TranslationOverlayView.Mapper { rect, w, h, out ->
                val v = host.translationPageView as? SubsamplingScaleImageView ?: return@Mapper false
                val crop = box?.rect
                if (!v.isReady || v.sourceToViewCoord(0f, 0f, pt) == null) return@Mapper false
                OverlayMapping.pager(
                    rect, w, h, v.sWidth, v.sHeight,
                    rotated = v.imageRotation.rotation != 0,
                    scale = v.scale,
                    tx = pt.x + v.left,
                    ty = pt.y + v.top,
                    out = out,
                    crop = crop,
                )
            }
        }
        val overlay = StreamOverlay(
            host,
            { host.translationPageView },
            mapper,
            { failed -> showDetails(host.context, vm, failed) },
            { vm.readerTranslation.prefs.markPosition.get() },
        )
        host.translationStateChanged = overlay::invalidate
        if (box != null) pagerCrops[overlay] = box
        return overlay
    }

    /**
     * Stream to display: the cached/translated page, or [original]. In stream mode (with an
     * [overlay]) the original is shown at once and the overlay streams the translation on top.
     * Throws [TranslationPageException] on a one-shot failure (holder shows its error layout).
     * Animated pages stay original.
     */
    suspend fun stream(
        vm: ReaderViewModel,
        page: ReaderPage,
        original: (() -> InputStream)?,
        onError: (Throwable) -> Unit,
        overlay: StreamOverlay? = null,
    ): (() -> InputStream)? {
        original ?: return null
        return try {
            resolve(vm, page, original, overlay)
        } catch (e: TranslationPageException) {
            withContext(Dispatchers.Main) { onError(e) }
            null
        }
    }

    private suspend fun resolve(
        vm: ReaderViewModel,
        page: ReaderPage,
        original: () -> InputStream,
        overlay: StreamOverlay?,
    ): () -> InputStream {
        val rt = vm.readerTranslation
        if (!rt.enabled) return original.also { overlay?.stop() }
        decide(vm, page)
        val key = key(vm, page) ?: return original.also { overlay?.stop() }
        if (!rt.wantsTranslation(key)) return original.also { overlay?.stop() }
        val t0 = System.nanoTime()
        // cache lookups touch SAF (binder calls): off the main thread, webtoon binds run on Main
        // the partial result that just finished streaming (shown once, never cached)
        withContext(Dispatchers.IO) { rt.partialStream(key) }?.let { open ->
            overlay?.keep(key)
            log(key, "partial", t0)
            return open
        }
        withContext(Dispatchers.IO) { rt.cachedStream(key) }?.let { open ->
            overlay?.keep(key)
            log(key, "cache", t0)
            return open
        }
        val (bytes, animated) = withContext(Dispatchers.IO) {
            val b = original().use { it.readBytes() }
            b to ImageUtil.isAnimatedAndSupported(Buffer().write(b))
        }
        if (animated) return original.also { overlay?.stop() }
        if (overlay != null && rt.prefs.stream.get()) {
            pagerCrops[overlay]?.let { box -> trackCrop(vm, box, overlay, bytes) }
            overlay.start(key, rt.prefs.debugBoxes.get(), { rt.translator.stream(key, rt.visibleFlow(key)) { bytes } }) { rt.refresh(key) }
            return { bytes.inputStream() }
        }
        overlay?.stop()
        return when (val d = rt.display(key) { bytes }) {
            ReaderTranslation.Display.Original -> original
            is ReaderTranslation.Display.Translated -> {
                log(key, if (d.fromCache) "cache" else "server", t0)
                if (d.partial) withContext(Dispatchers.Main) { overlay?.markPartial { rt.refresh(key) } }
                d.open
            }
            is ReaderTranslation.Display.Failed -> throw TranslationPageException(d.failed)
        }
    }

    /**
     * with crop_borders the pager shows SSIV's cropped region; compute the same rect (same
     * library calls and sampling as SSIV's Decoder) off the main thread, then redraw the overlay.
     */
    private fun trackCrop(vm: ReaderViewModel, box: CropBox, overlay: StreamOverlay, bytes: ByteArray) {
        box.rect = null
        if (!vm.readerPreferences.cropBorders.get()) return
        vm.viewModelScope.launch(Dispatchers.Default) {
            val rect = runCatching { ssivCrop(bytes) }.getOrNull()
            withContext(Dispatchers.Main) {
                box.rect = rect
                overlay.invalidate()
            }
        }
    }

    private fun ssivCrop(bytes: ByteArray): IntArray? = ImageDecoder.open(bytes.inputStream()).use { d ->
        if (d.isHdr) return null
        val s = OverlayMapping.ssivSample(d.width, d.height)
        d.decode(null, s).use { f ->
            OverlayMapping.ssivCrop(d.width, d.height, s, f.width, f.height, CropBorders.findCropBorders(f.toByteArray(), f.width, f.height))
        }
    }

    /** Auto-translate decision for the page's manga; memoized per manga in ReaderTranslation. */
    private suspend fun decide(vm: ReaderViewModel, page: ReaderPage) {
        val mangaId = source(page).chapter.chapter.mangaId
        val manga = vm.state.value.mergedManga?.get(mangaId) ?: vm.manga ?: return
        vm.readerTranslation.decideManga(manga, vm.state.value.source?.lang, vm.manga?.id ?: manga.id)
    }

    private fun log(key: PageKey, how: String, t0: Long) {
        logcat(LogPriority.INFO, tag = "TranslationReader") {
            "page ch=" + key.chapterId + " p=" + key.pageIndex + " via=" + how + " ms=" + (System.nanoTime() - t0) / 1_000_000
        }
    }

    /**
     * background (lowest priority) translation of the next N loaded pages, continuing into the next
     * chapter when enabled and the reader has loaded it. A page the loader is still fetching is queued
     * once it becomes Ready (it used to be skipped, so online chapters never prefetched); nothing triggers
     * extra source traffic. The wait is cancelled on the next page change. The visible page always goes
     * first (stream priority on the server).
     */
    private fun prefetch(vm: ReaderViewModel, page: ReaderPage) {
        prefetchJobs.remove(vm)?.cancel()
        val rt = vm.readerTranslation
        val count = rt.prefs.prefetchPages.get()
        if (count <= 0 || !rt.enabled) return
        val pages = page.chapter.pages ?: return
        val next = if (rt.prefs.prefetchNextChapter.get()) vm.state.value.viewerChapters?.nextChapter?.pages.orEmpty() else emptyList()
        val ahead = (pages.drop(page.index + 1) + next).take(count)
        if (ahead.isEmpty()) return
        prefetchJobs[vm] = vm.viewModelScope.launch {
            for (p in ahead) {
                launch {
                    if (p.statusFlow.first { it == Page.State.Ready || it is Page.State.Error } != Page.State.Ready) return@launch
                    val fn = p.stream ?: return@launch
                    // page select runs before any holder resolves -> decide the manga here too (memoized),
                    // else wantsTranslation is still false and nothing was ever prefetched on a fresh open.
                    decide(vm, p)
                    val key = key(vm, p) ?: return@launch
                    rt.prefetch(key) { fn().use { it.readBytes() } }
                }
            }
        }
    }

    fun onPageSelected(vm: ReaderViewModel, page: ReaderPage) {
        val p = source(page)
        vm.readerTranslation.setCurrent(p.chapter.chapter.id, p.index)
        prefetch(vm, p)
    }

    /** Tap-retry: true if this was a translation failure (handled here). */
    fun retry(vm: ReaderViewModel, page: ReaderPage): Boolean {
        val p = source(page)
        return vm.readerTranslation.retry(p.chapter.chapter.id, p.index)
    }

    /** Long-press on the error layout opens the details dialog with Copy. */
    fun bindError(view: View, vm: ReaderViewModel, error: Throwable?) {
        val failed = (error as? TranslationPageException)?.failed
        if (failed == null) {
            view.setOnLongClickListener(null)
            view.isLongClickable = false
            return
        }
        view.setOnLongClickListener {
            showDetails(view.context, vm, failed)
            true
        }
    }

    /** Details dialog (error layout long-press and the stream mark long-press). */
    fun showDetails(context: Context, vm: ReaderViewModel, failed: PageTranslation.Failed) {
        val sourceName = vm.state.value.source?.name ?: "-"
        val text = TranslationErrorDetails.format(failed, sourceName, vm.readerTranslation.serverVersion())
        MaterialAlertDialogBuilder(context)
            .setTitle("Translation failed")
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(android.R.string.copy) { _, _ ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Translation error", text))
            }
            .show()
    }
}
