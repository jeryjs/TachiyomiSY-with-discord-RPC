package eu.kanade.tachiyomi.translation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.view.animation.AnimationUtils

/**
 * P5: one non-touch view above the page image that composites streamed patches in source-pixel
 * coordinates through [mapper], in `seq` order (plate under text under sfx). New patches fade in with
 * an alpha ramp on this single view (duration from [ImageSwap.fadeMillis] / [ImageSwap.PATCH_FADE_MS]);
 * onDraw allocates nothing. Block outlines are drawn only when [showBoxes] (debug_boxes) is on.
 */
class TranslationOverlayView(context: Context) : View(context) {

    fun interface Mapper {
        fun map(rect: IntArray, imageW: Int, imageH: Int, out: FloatArray): Boolean
    }

    class Patch(val seq: Int, val rect: IntArray, val blob: String, val bitmap: Bitmap, val inline: Boolean = false) {
        internal var shownAt = -1L
    }

    var mapper: Mapper? = null

    var showBoxes = false
        set(value) {
            field = value
            invalidate()
        }

    private val items = ArrayList<Patch>()

    /** P7c: one redraw per frame however many patches arrive; patches of one frame share one fade. */
    private var redrawPosted = false
    private val onScreen = android.graphics.Rect()
    private val redraw = Runnable {
        redrawPosted = false
        invalidate()
    }
    private var boxes: List<IntArray> = emptyList()
    private var imageW = 0
    private var imageH = 0
    private var fadeMs = 0L
    private val out = FloatArray(4)
    private var unmappedLogged = false
    private val dst = RectF()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = BOX_COLOR
        strokeWidth = 2f * resources.displayMetrics.density
    }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    val hasContent: Boolean get() = items.isNotEmpty() || (showBoxes && boxes.isNotEmpty())

    /** A (re)connect snapshot: replaces everything; patches already on screen keep their fade state. */
    fun replace(width: Int, height: Int, blocks: List<SumiBlock>, patches: List<Patch>) {
        imageW = width
        imageH = height
        unmappedLogged = false
        fadeMs = ImageSwap.fadeMillis(context, ImageSwap.PATCH_FADE_MS)
        val old = items.associateBy { it.seq }
        items.clear()
        patches.sortedBy { it.seq }.forEach { p ->
            val o = old[p.seq]
            items.add(if (o != null && o.blob == p.blob) o else p)
        }
        boxes = blocks.mapNotNull { SumiEventParser.rect(it.rect) }
        invalidate()
    }

    fun setBlocks(blocks: List<SumiBlock>) {
        boxes = blocks.mapNotNull { SumiEventParser.rect(it.rect) }
        if (showBoxes) invalidate()
    }

    fun add(p: Patch) {
        var i = items.size
        while (i > 0 && items[i - 1].seq > p.seq) i--
        if (i > 0 && items[i - 1].seq == p.seq) {
            if (items[i - 1].blob == p.blob) return
            items[i - 1] = p
        } else {
            items.add(i, p)
        }
        requestRedraw()
    }

    private fun requestRedraw() {
        if (redrawPosted) return
        redrawPosted = true
        postOnAnimation(redraw)
    }

    /** P7c: holders scrolled off screen never animate (no frames requested for invisible fades). */
    private fun visibleOnScreen() = isAttachedToWindow && isShown && getGlobalVisibleRect(onScreen)

    /** P7c: static content composites as one GPU texture while scrolling; fading content draws directly. */
    private fun layer(fading: Boolean) {
        val want = if (!fading && items.isNotEmpty()) LAYER_TYPE_HARDWARE else LAYER_TYPE_NONE
        if (layerType != want) setLayerType(want, null)
    }

    fun clear() {
        if (items.isEmpty() && boxes.isEmpty() && imageW == 0) return
        items.clear()
        boxes = emptyList()
        imageW = 0
        imageH = 0
        removeCallbacks(redraw)
        redrawPosted = false
        layer(fading = true)
        invalidate()
    }

    // Never adds height to a wrap_content webtoon frame: only takes the size its parent fixes
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(exact(widthMeasureSpec), exact(heightMeasureSpec))
    }

    private fun exact(spec: Int) =
        if (MeasureSpec.getMode(spec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(spec) else 0

    override fun onDraw(canvas: Canvas) {
        val m = mapper ?: return
        if (imageW <= 0 || !hasContent) return
        val now = AnimationUtils.currentAnimationTimeMillis()
        val animate = fadeMs > 0L && visibleOnScreen()
        var fading = false
        for (i in items.indices) {
            val p = items[i]
            if (!m.map(p.rect, imageW, imageH, out)) {
                if (!unmappedLogged) {
                    unmappedLogged = true
                    android.util.Log.w("TranslationStream", "overlay hidden: page view does not show the " + imageW + "x" + imageH + " image")
                }
                return
            }
            // offscreen: no fade at all (it would only burn frames nobody sees)
            if (p.shownAt < 0) p.shownAt = if (animate) now else now - fadeMs
            val t = now - p.shownAt
            paint.alpha = if (!animate || fadeMs <= 0L || t >= fadeMs) {
                255
            } else {
                fading = true
                (255 * t / fadeMs).toInt()
            }
            dst.set(out[0], out[1], out[2], out[3])
            canvas.drawBitmap(p.bitmap, null, dst, paint)
        }
        if (showBoxes) {
            for (i in boxes.indices) {
                if (!m.map(boxes[i], imageW, imageH, out)) break
                dst.set(out[0], out[1], out[2], out[3])
                canvas.drawRect(dst, boxPaint)
            }
        }
        // switching layer type invalidates: never inside draw
        val want = if (!fading && items.isNotEmpty()) LAYER_TYPE_HARDWARE else LAYER_TYPE_NONE
        if (layerType != want) post { layer(fading) }
        if (fading) postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(redraw)
        redrawPosted = false
        super.onDetachedFromWindow()
    }

    private companion object {
        /** Same magenta as the server's debug_boxes outlines. */
        const val BOX_COLOR = 0xFFFF00FF.toInt()
    }
}
