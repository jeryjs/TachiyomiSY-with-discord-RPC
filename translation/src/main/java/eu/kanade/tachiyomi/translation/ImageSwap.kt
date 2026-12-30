package eu.kanade.tachiyomi.translation

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.PowerManager
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView

/**
 * Translation (P4c): swaps a reader page image without a black frame. Before a re-render the holder calls
 * [cover], which puts a snapshot of what [host] shows on top; once the new image is decoded,
 * [reveal] fades the snapshot out as one hardware layer (no per-frame drawing). The swap is
 * instant when system animations are off or power saver is on. The first load of a page is
 * never covered: only a page that has already shown an image gets a snapshot.
 */
class ImageSwap(private val host: FrameLayout) {

    private var cover: ImageView? = null
    private var fading: ImageView? = null
    private var shown = false

    // A decode that never reports back must not leave a stale picture over the page
    private val timeout = Runnable { reveal() }

    /** Keeps the current image on screen until [reveal]. No-op before the first image. */
    fun cover() {
        if (!shown || !host.isAttachedToWindow) return
        val rect = Rect()
        if (!host.getLocalVisibleRect(rect) || rect.isEmpty) return
        // Snapshot first: it also captures a cover still fading from a previous swap
        val bitmap = snapshot(rect) ?: return
        clear()
        val view = ImageView(host.context).apply {
            setImageBitmap(bitmap)
            scaleType = ImageView.ScaleType.FIT_XY
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val params = FrameLayout.LayoutParams(rect.width(), rect.height()).apply {
            leftMargin = rect.left
            topMargin = rect.top
        }
        host.addView(view, params)
        cover = view
        host.postDelayed(timeout, MAX_COVER_MS)
    }

    /** The new image is decoded: fade the snapshot out (or drop it instantly). */
    fun reveal() {
        shown = true
        host.removeCallbacks(timeout)
        val view = cover ?: return
        cover = null
        val ms = fadeMillis(host.context, SWAP_FADE_MS)
        if (ms == 0L) {
            host.removeView(view)
            return
        }
        fading = view
        view.animate()
            .alpha(0f)
            .setDuration(ms)
            .withLayer()
            .withEndAction {
                host.removeView(view)
                if (fading === view) fading = null
            }
            .start()
    }

    /** Drops any snapshot at once (error layout, detach). */
    fun clear() {
        host.removeCallbacks(timeout)
        listOfNotNull(cover, fading).forEach {
            it.animate().cancel()
            host.removeView(it)
        }
        cover = null
        fading = null
    }

    /** The host is reused for another page: the next image is a first load again. */
    fun reset() {
        clear()
        shown = false
    }

    private fun snapshot(rect: Rect): Bitmap? {
        val bitmap = try {
            Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return null
        }
        return try {
            val canvas = Canvas(bitmap)
            canvas.translate(-rect.left.toFloat(), -rect.top.toFloat())
            host.draw(canvas)
            bitmap
        } catch (_: RuntimeException) {
            // e.g. a hardware bitmap cannot be drawn on a software canvas: swap without a cover
            bitmap.recycle()
            null
        }
    }

    companion object {
        /** Translated/original swap. */
        const val SWAP_FADE_MS = 150L

        /** P5 streamed bubble patches. */
        const val PATCH_FADE_MS = 120L

        /** Longest a snapshot may wait for the new image. */
        const val MAX_COVER_MS = 5_000L

        /** [ms], or 0 when the system wants no animation (animator scale 0 or power saver). */
        fun fadeMillis(context: Context, ms: Long): Long = policy(
            animatorsEnabled = ValueAnimator.areAnimatorsEnabled(),
            powerSave = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true,
            ms = ms,
        )

        internal fun policy(animatorsEnabled: Boolean, powerSave: Boolean, ms: Long): Long =
            if (animatorsEnabled && !powerSave) ms else 0L

        /** P5: fades a freshly added overlay patch in, as one hardware layer. */
        fun fadeIn(view: View, ms: Long = PATCH_FADE_MS) {
            view.animate().cancel()
            val duration = fadeMillis(view.context, ms)
            if (duration == 0L) {
                view.alpha = 1f
                return
            }
            view.alpha = 0f
            view.animate().alpha(1f).setDuration(duration).withLayer().start()
        }
    }
}
