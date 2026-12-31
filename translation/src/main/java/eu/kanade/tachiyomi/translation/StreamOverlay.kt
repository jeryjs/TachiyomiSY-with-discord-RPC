package eu.kanade.tachiyomi.translation

import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * The live stream of one reader page holder. Owns the [TranslationOverlayView] (patches, debug
 * boxes) and the [TranslationMarkView] (progress / failure) inside [host], above [pageView].
 * Every update is applied the moment it arrives (no batching, no delays). On `done` the holder
 * re-renders from the cache; the overlay is dropped in [onImageShown], under the ImageSwap cover.
 * The stream (and its server job) is cancelled when the host leaves the window or [stop] is called,
 * and resumed (fresh snapshot) when the host comes back.
 */
class StreamOverlay(
    private val host: FrameLayout,
    private val pageView: () -> View?,
    mapper: TranslationOverlayView.Mapper,
    private val details: (PageTranslation.Failed) -> Unit,
    private val markPosition: () -> TranslationPreferences.MarkPosition,
) {
    private val overlay = TranslationOverlayView(host.context).also { it.mapper = mapper }
    private val mark = TranslationMarkView(host.context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var key: PageKey? = null
    private var updates: (() -> Flow<StreamUpdate>)? = null
    private var onDone: (() -> Unit)? = null
    private var finishing = false
    private var partial = false
    private var resume = false
    private var doneAt = 0L

    init {
        mark.onRetry = { launch() }
        host.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    if (resume) {
                        resume = false
                        launch()
                    }
                }

                override fun onViewDetachedFromWindow(v: View) {
                    if (job?.isActive == true) {
                        job?.cancel()
                        job = null
                        resume = true
                    }
                }
            },
        )
    }

    /** The page view moved or zoomed (SSIV state change): redraw at the new mapping. */
    fun invalidate() {
        if (overlay.parent != null) overlay.invalidate()
    }

    /** Starts streaming [key]; a no-op while the same page is already streaming or finishing. */
    fun start(key: PageKey, showBoxes: Boolean, updates: () -> Flow<StreamUpdate>, onDone: () -> Unit) {
        if (this.key == key && (job?.isActive == true || resume || finishing)) return
        stop()
        this.key = key
        this.updates = updates
        this.onDone = onDone
        overlay.showBoxes = showBoxes
        launch()
    }

    /** A cache hit for [key]: keep a finishing overlay of the same page until the swap, else drop it. */
    fun keep(key: PageKey) {
        if (this.key != key) stop()
    }

    /** The holder decoded a new image (call before ImageSwap.reveal). */
    fun onImageShown() {
        if (finishing) {
            log("swap ms=" + (SystemClock.elapsedRealtime() - doneAt) + " after done" + if (partial) " (partial)" else "")
            if (partial) showPartial() else stop()
            return
        }
        order()
        overlay.invalidate()
    }

    fun stop() {
        job?.cancel()
        job = null
        key = null
        updates = null
        onDone = null
        finishing = false
        partial = false
        resume = false
        overlay.clear()
        mark.hide()
    }

    /** Stream finished with some lines untranslated: drop the overlay, keep [key] so a tap streams again. */
    private fun showPartial() {
        job = null
        finishing = false
        partial = false
        overlay.clear()
        attach()
        mark.partial { launch() }
    }

    /** One-shot mode: the shown page is partly untranslated; a tap runs [retry]. */
    fun markPartial(retry: () -> Unit) {
        stop()
        attach()
        mark.partial(retry)
    }

    private fun launch() {
        val src = updates ?: return
        val k = key ?: return
        job?.cancel()
        finishing = false
        partial = false
        attach()
        mark.indeterminate()
        val t0 = SystemClock.elapsedRealtime()
        log("start ch=" + k.chapterId + " p=" + k.pageIndex)
        job = scope.launch {
            var firstPatch = true
            var firstBlocks = true
            var patches = 0
            var inline = 0
            fun ms() = SystemClock.elapsedRealtime() - t0
            try {
                src().collect { u ->
                    when (u) {
                        is StreamUpdate.Snapshot -> {
                            overlay.replace(u.width, u.height, u.blocks, u.patches)
                            mark.stage(u.stage)
                            patches = u.patches.size
                            inline = u.patches.count { it.inline }
                            log("snapshot ms=" + ms() + " stage=" + u.stage + " q=" + u.queuePosition + " blocks=" + u.blocks.size + " patches=" + patches)
                            if (patches > 0 && firstPatch) {
                                firstPatch = false
                                log("first-patch ms=" + ms() + " (snapshot)")
                            }
                        }
                        is StreamUpdate.Transfer -> {
                            mark.transfer(u.fraction)
                            if (u.fraction >= 1f) log((if (u.upload) "uploaded" else "downloaded") + " ms=" + ms())
                        }
                        is StreamUpdate.Stage -> {
                            mark.stage(u.stage)
                            log("stage ms=" + ms() + " " + u.stage + " q=" + u.queuePosition)
                        }
                        is StreamUpdate.Blocks -> {
                            overlay.setBlocks(u.blocks)
                            if (firstBlocks) {
                                firstBlocks = false
                                log("first-blocks ms=" + ms() + " n=" + u.blocks.size)
                            }
                        }
                        is StreamUpdate.Patch -> {
                            overlay.add(u.patch)
                            patches++
                            if (u.patch.inline) inline++
                            if (firstPatch) {
                                firstPatch = false
                                log("first-patch ms=" + ms() + " seq=" + u.patch.seq)
                            }
                        }
                        is StreamUpdate.Done -> {
                            // a partial page keeps its ring until the swap, then shows the partial mark
                            partial = u.partial
                            if (!partial) mark.done()
                            finishing = true
                            doneAt = SystemClock.elapsedRealtime()
                            log("done ms=" + ms() + " patches=" + patches + " inline=" + inline + " cache=" + u.fromCache)
                            onDone?.invoke()
                        }
                        is StreamUpdate.Failed -> fail(u.failed, ms())
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                fail(PageTranslation.Failed(SumiFailure("client", e.message ?: e.javaClass.simpleName), k, System.currentTimeMillis()), ms())
            }
        }
    }

    private fun fail(f: PageTranslation.Failed, ms: Long) {
        mark.failed { details(f) }
        log("failed ms=" + ms + " code=" + f.failure.code + " " + f.failure.message)
    }

    private fun attach() {
        if (overlay.parent == null) host.addView(overlay, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val lp = mark.newLayoutParams(markPosition())
        if (mark.parent == null) host.addView(mark, lp) else mark.layoutParams = lp
        order()
    }

    /** The holder adds its page view lazily (after us): keep overlay right above it, the mark above that. */
    private fun order() {
        if (overlay.parent !== host) return
        val pv = pageView()
        if (pv != null && pv.parent === host && host.indexOfChild(overlay) < host.indexOfChild(pv)) {
            host.removeView(overlay)
            host.addView(overlay, host.indexOfChild(pv) + 1, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        if (mark.parent === host && host.indexOfChild(mark) < host.indexOfChild(overlay)) {
            host.removeView(mark)
            host.addView(mark, host.indexOfChild(overlay) + 1, mark.newLayoutParams(markPosition()))
        }
    }

    companion object {
        private fun log(msg: String) {
            Log.i("TranslationStream", msg)
        }
    }
}
