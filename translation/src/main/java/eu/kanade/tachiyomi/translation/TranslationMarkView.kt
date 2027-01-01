package eu.kanade.tachiyomi.translation

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.graphics.SweepGradient
import android.view.Gravity
import android.view.View
import android.view.animation.AnimationUtils
import android.widget.FrameLayout
import eu.kanade.tachiyomi.translation.TranslationPreferences.MarkPosition
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.sy.SYMR
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** The only place with the mark's size, offsets and stroke geometry. */
object MarkPlacement {
    const val SIZE_DP = 20
    const val MARGIN_DP = 8
    const val STROKE_DP = 2.5f

    /** Wavy (transfer) ring: amplitude and number of waves. */
    const val WAVE_AMP_DP = 1.2f
    const val WAVES = 10

    /** Gap between the solid stage segments, in degrees. */
    const val SEGMENT_GAP_DEG = 8f

    /** Transfer redraws only on a change of at least this fraction (or on completion). */
    const val REDRAW_STEP = 0.02f

    fun gravity(p: MarkPosition): Int = when (p) {
        MarkPosition.TOP_LEFT -> Gravity.TOP or Gravity.START
        MarkPosition.TOP_CENTER -> Gravity.TOP or Gravity.CENTER_HORIZONTAL
        MarkPosition.TOP_RIGHT -> Gravity.TOP or Gravity.END
        MarkPosition.BOTTOM_LEFT -> Gravity.BOTTOM or Gravity.START
        MarkPosition.BOTTOM_CENTER -> Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        MarkPosition.BOTTOM_RIGHT -> Gravity.BOTTOM or Gravity.END
    }

    fun layoutParams(p: MarkPosition, density: Float): FrameLayout.LayoutParams {
        val size = (SIZE_DP * density).toInt()
        val m = (MARGIN_DP * density).toInt()
        return FrameLayout.LayoutParams(size, size, gravity(p)).apply { setMargins(m, m, m, m) }
    }
}

/**
 * Per-page progress mark: one tiny ring at the configured spot (same spot as its
 * error icon), no text, never blocks touches while working.
 * - Transfer (upload of the page / download of the result): **wavy** ring filled by real bytes.
 * - Queued / unknown total: indeterminate shimmer.
 * - Server: **solid segmented** ring, one segment per started stage (detect, ocr, translate, inpaint,
 *   letter) plus the last one on done.
 * Done fills and fades out (ImageSwap.fadeMillis / PATCH_FADE_MS); failure morphs into the error icon
 * (tap retries, long-press opens the details dialog). onDraw allocates nothing; frames are only requested
 * while something animates and the view is on screen; static when animators are off or power saver.
 */
class TranslationMarkView(context: Context) : View(context) {

    private enum class State { HIDDEN, SPIN, TRANSFER, ARC, DONE, FAILED, PARTIAL }

    private var state = State.HIDDEN
    private var transfer = 0f
    private var target = 0f
    private var fromValue = 0f
    private var changedAt = 0L
    private var morphAt = 0L
    private var fadeMs = 0L
    private var doneWavy = false
    private val d = resources.displayMetrics.density
    private val stroke = MarkPlacement.STROKE_DP * d
    private val oval = RectF()
    private val shimmer = Matrix()
    private val wavy = Path()
    private val segment = Path()
    private val measure = PathMeasure()
    private var wavyLength = 0f
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeJoin = Paint.Join.ROUND
        color = TRACK
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = stroke
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = FILL
    }
    private val spin = Paint(arc)
    private val error = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ERROR }
    private val partialDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = PARTIAL }
    private var onPartialTap: (() -> Unit)? = null
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        textSize = MarkPlacement.SIZE_DP * 0.7f * d
    }

    var onRetry: (() -> Unit)? = null
    private var onDetails: (() -> Unit)? = null

    init {
        setOnClickListener {
            when (state) {
                State.FAILED -> onRetry?.invoke()
                State.PARTIAL -> onPartialTap?.invoke()
                else -> Unit
            }
        }
        setOnLongClickListener {
            if (state != State.FAILED) return@setOnLongClickListener false
            onDetails?.invoke()
            true
        }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
    }

    fun newLayoutParams(position: MarkPosition) = MarkPlacement.layoutParams(position, d)

    // a tap on the failure mark must not also reach the reader's tap zones (it turned the page)
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN && (state == State.FAILED || state == State.PARTIAL)) {
            touchOwned = true
        }
        return super.onTouchEvent(event)
    }

    /** Queued or otherwise unknown: indeterminate shimmer. */
    fun indeterminate() {
        if (state == State.SPIN) return
        enter(State.SPIN)
        invalidate()
    }

    /** Upload/download progress by real bytes; [fraction] < 0 = total unknown (shimmer on the wave). */
    fun transfer(fraction: Float) {
        val f = if (fraction < 0f) -1f else fraction.coerceIn(0f, 1f)
        if (state != State.TRANSFER) {
            enter(State.TRANSFER)
        } else if (!changed(transfer, f)) {
            return
        }
        transfer = f
        invalidate()
    }

    /** A server stage started (SSE); null = not started yet (queued). */
    fun stage(stage: String?) {
        val f = fraction(stage)
        if (f < 0f) return indeterminate()
        if (state == State.ARC && f <= target) return
        val now = AnimationUtils.currentAnimationTimeMillis()
        fromValue = if (state == State.ARC) current(now) else 0f
        if (state != State.ARC) enter(State.ARC)
        target = f
        changedAt = now
        invalidate()
    }

    /** Fill to the end in the current style, then fade out (the final page swaps in underneath). */
    fun done() {
        if (state == State.HIDDEN || state == State.FAILED) return
        val now = AnimationUtils.currentAnimationTimeMillis()
        doneWavy = state == State.TRANSFER
        fromValue = if (state == State.ARC) current(now) else 1f
        state = State.DONE
        target = 1f
        changedAt = now
        fadeMs = ImageSwap.fadeMillis(context, ImageSwap.PATCH_FADE_MS)
        if (fadeMs == 0L) return hide()
        animate().cancel()
        // No withLayer(): the swap usually lands inside the start delay, and cancelling a delayed
        // animator still fires its start actions, so the layer was built and then dropped unused
        // (HWUI "Incorrectly called buildLayer"). A 20 dp ring gains nothing from a layer anyway.
        animate().alpha(0f).setStartDelay(fadeMs).setDuration(fadeMs).withEndAction { hide() }.start()
        invalidate()
    }

    fun failed(details: () -> Unit) {
        animate().cancel()
        alpha = 1f
        state = State.FAILED
        morphAt = AnimationUtils.currentAnimationTimeMillis()
        fadeMs = ImageSwap.fadeMillis(context, ImageSwap.PATCH_FADE_MS)
        onDetails = details
        isClickable = true
        isLongClickable = true
        contentDescription = context.stringResource(SYMR.strings.translation_failed)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        visibility = VISIBLE
        invalidate()
    }

    /** Shown page is partly untranslated: a quiet ring with a small amber dot; tap runs [onTap]. */
    fun partial(onTap: () -> Unit) {
        animate().cancel()
        alpha = 1f
        state = State.PARTIAL
        onDetails = null
        onPartialTap = onTap
        isClickable = true
        isLongClickable = false
        contentDescription = context.stringResource(SYMR.strings.translation_partial)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        visibility = VISIBLE
        invalidate()
    }

    fun hide() {
        animate().cancel()
        state = State.HIDDEN
        onPartialTap = null
        onDetails = null
        isClickable = false
        isLongClickable = false
        contentDescription = null
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = GONE
        alpha = 1f
    }

    private fun enter(s: State) {
        animate().cancel()
        alpha = 1f
        state = s
        transfer = 0f
        fadeMs = ImageSwap.fadeMillis(context, ImageSwap.PATCH_FADE_MS)
        onDetails = null
        isClickable = false
        isLongClickable = false
        contentDescription = null
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = VISIBLE
    }

    private fun current(now: Long): Float {
        if (fadeMs <= 0L) return target
        val t = ((now - changedAt).toFloat() / (fadeMs * ARC_EASE)).coerceIn(0f, 1f)
        return fromValue + (target - fromValue) * t
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val cx = w / 2f
        val cy = h / 2f
        val amp = MarkPlacement.WAVE_AMP_DP * d
        val r = minOf(w, h) / 2f - stroke - amp
        oval.set(cx - r, cy - r, cx + r, cy + r)
        spin.shader = SweepGradient(cx, cy, intArrayOf(Color.TRANSPARENT, FILL, Color.TRANSPARENT), null)
        wavy.rewind()
        for (i in 0..WAVE_POINTS) {
            val p = i.toFloat() / WAVE_POINTS
            val a = -PI / 2 + 2 * PI * p
            val rr = r + amp * sin(MarkPlacement.WAVES * 2 * PI * p).toFloat()
            val x = cx + rr * cos(a).toFloat()
            val y = cy + rr * sin(a).toFloat()
            if (i == 0) wavy.moveTo(x, y) else wavy.lineTo(x, y)
        }
        measure.setPath(wavy, false)
        wavyLength = measure.length
    }

    /** Animates only while actually visible; no frames off screen. */
    private fun live() = isAttachedToWindow && isShown && windowVisibility == VISIBLE && fadeMs > 0L

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (isVisible) invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val now = AnimationUtils.currentAnimationTimeMillis()
        val cx = width / 2f
        val cy = height / 2f
        var again = false
        when (state) {
            State.SPIN -> {
                canvas.drawOval(oval, track)
                again = drawShimmer(canvas, now, cx, cy, wave = false)
            }
            State.TRANSFER -> {
                canvas.drawPath(wavy, track)
                if (transfer < 0f) {
                    again = drawShimmer(canvas, now, cx, cy, wave = true)
                } else {
                    drawWave(canvas, transfer)
                }
            }
            State.ARC -> {
                val v = current(now)
                drawSegments(canvas, v)
                again = v < target
            }
            State.DONE -> if (doneWavy) {
                canvas.drawPath(wavy, arc)
            } else {
                val v = current(now)
                drawSegments(canvas, v)
                again = v < target
            }
            State.FAILED -> {
                val t = if (fadeMs <= 0L) 1f else ((now - morphAt).toFloat() / fadeMs).coerceIn(0f, 1f)
                if (t < 1f) {
                    track.alpha = (Color.alpha(TRACK) * (1f - t)).toInt()
                    canvas.drawOval(oval, track)
                    track.alpha = Color.alpha(TRACK)
                    again = true
                }
                canvas.drawCircle(cx, cy, (width / 2f) * (ERROR_START + (1f - ERROR_START) * t), error)
                glyph.alpha = (255 * t).toInt()
                canvas.drawText("!", cx, cy - (glyph.descent() + glyph.ascent()) / 2, glyph)
            }
            State.PARTIAL -> {
                canvas.drawOval(oval, track)
                canvas.drawCircle(cx, cy, width * PARTIAL_DOT, partialDot)
            }
            State.HIDDEN -> Unit
        }
        if (again && live()) postInvalidateOnAnimation()
    }

    private fun drawShimmer(canvas: Canvas, now: Long, cx: Float, cy: Float, wave: Boolean): Boolean {
        if (fadeMs <= 0L) {
            // Animations off: a static quarter, still clearly "working"
            if (wave) drawWave(canvas, STATIC_FRACTION) else canvas.drawArc(oval, -90f, 360f * STATIC_FRACTION, false, arc)
            return false
        }
        shimmer.setRotate((now % SPIN_MS) * 360f / SPIN_MS, cx, cy)
        spin.shader?.setLocalMatrix(shimmer)
        if (wave) canvas.drawPath(wavy, spin) else canvas.drawOval(oval, spin)
        return true
    }

    private fun drawWave(canvas: Canvas, f: Float) {
        if (f <= 0f) return
        segment.rewind()
        measure.getSegment(0f, wavyLength * f, segment, true)
        canvas.drawPath(segment, arc)
    }

    private fun drawSegments(canvas: Canvas, v: Float) {
        val per = 360f / SEGMENTS
        val sweep = per - MarkPlacement.SEGMENT_GAP_DEG
        val filled = 360f * v
        for (i in 0 until SEGMENTS) {
            val start = -90f + i * per + MarkPlacement.SEGMENT_GAP_DEG / 2
            canvas.drawArc(oval, start, sweep, false, track)
            val f = (filled - i * per).coerceIn(0f, sweep)
            if (f > 0f) canvas.drawArc(oval, start, f, false, arc)
        }
    }

    companion object {
        /** main thread only: a failure mark took the current gesture. */
        private var touchOwned = false

        /**
         * the reader's gesture detector skips a gesture the failure mark consumed (call after the
         * children got [ev]). Cleared on up/cancel.
         */
        fun ownsTouch(ev: android.view.MotionEvent): Boolean {
            val owned = touchOwned
            val a = ev.actionMasked
            if (a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL) touchOwned = false
            return owned
        }

        private const val SPIN_MS = 1_000L
        private const val STATIC_FRACTION = 0.25f
        private const val WAVE_POINTS = 120
        private const val ERROR_START = 0.4f
        private const val STEP_EPS = 1e-4f
        private const val TRACK = 0x40FFFFFF
        private const val FILL = 0xCCFFFFFF.toInt()
        private const val ERROR = 0xFFD32F2F.toInt()
        private const val PARTIAL = 0xCCFFB300.toInt()
        private const val PARTIAL_DOT = 0.14f

        /** Arc moves to a new stage over this many PATCH_FADE_MS (still the ImageSwap constant). */
        private const val ARC_EASE = 2

        private val STAGES = listOf("detect", "ocr", "translate", "inpaint", "letter")

        /** One segment per stage plus the final one filled on done. */
        private val SEGMENTS = STAGES.size + 1

        /** Arc fill for the latest started stage; -1 = indeterminate (fetch/upload/queued). */
        fun fraction(stage: String?): Float {
            val i = STAGES.indexOf(if (stage == "sfx") "letter" else stage)
            return if (i < 0) -1f else (i + 1f) / (STAGES.size + 1f)
        }

        /** Redraw only on a [MarkPlacement.REDRAW_STEP] change, on completion or a known/unknown switch. */
        fun changed(old: Float, new: Float): Boolean = when {
            (old < 0f) != (new < 0f) -> true
            new < 0f -> false
            new >= 1f -> old < 1f
            else -> new - old >= MarkPlacement.REDRAW_STEP - STEP_EPS || new < old
        }
    }
}
