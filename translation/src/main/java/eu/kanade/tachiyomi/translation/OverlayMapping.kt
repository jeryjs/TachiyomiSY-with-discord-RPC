package eu.kanade.tachiyomi.translation

import kotlin.math.abs

/**
 * P5: source-pixel rect ([x, y, w, h]) -> overlay view rect ([l, t, r, b] in [out]). Pure math so it
 * is unit-tested; the :app adapter reads the live values from SSIV / the webtoon strip view.
 * Both return false when the view does not show exactly the protocol image (merged or split pages,
 * rotation, an unknown border crop): the overlay then stays hidden and only the final swap is shown.
 * A pager border crop is supported when the caller knows the crop rect (P7, same rect SSIV computes).
 */
object OverlayMapping {

    /**
     * Pager (SSIV): view = (source - crop origin) * scale + translate. [crop] = [x, y, w, h] of the
     * region SSIV shows (border crop), or null for the whole image.
     */
    fun pager(
        rect: IntArray,
        imageW: Int,
        imageH: Int,
        shownW: Int,
        shownH: Int,
        rotated: Boolean,
        scale: Float,
        tx: Float,
        ty: Float,
        out: FloatArray,
        crop: IntArray? = null,
    ): Boolean {
        if (rotated || imageW <= 0 || imageH <= 0 || !(scale > 0f)) return false
        val c = crop?.takeIf { shownW != imageW || shownH != imageH }
        val cx = c?.get(0) ?: 0
        val cy = c?.get(1) ?: 0
        if (shownW != (c?.get(2) ?: imageW) || shownH != (c?.get(3) ?: imageH)) return false
        out[0] = (rect[0] - cx) * scale + tx
        out[1] = (rect[1] - cy) * scale + ty
        out[2] = (rect[0] + rect[2] - cx) * scale + tx
        out[3] = (rect[1] + rect[3] - cy) * scale + ty
        return true
    }

    /**
     * The crop SSIV's Decoder applies with crop_borders (subsampling-scale-image-view 72a0537151):
     * borders found on a frame sampled by s = ceil(sqrt(w*h / 4e6)), padded 1 px when s > 1, scaled
     * back by s and clamped. [borders] = findCropBorders(frame) = [l, t, w, h] in frame pixels.
     */
    fun ssivCrop(imageW: Int, imageH: Int, sample: Int, frameW: Int, frameH: Int, borders: IntArray): IntArray? {
        if (borders.size < 4) return null
        val (l, t, w, h) = borders
        if (w <= 0 || h <= 0 || l < 0 || t < 0 || l + w > frameW || t + h > frameH) return null
        val pad = if (sample > 1) 1 else 0
        val x0 = ((l - pad).coerceAtLeast(0).toLong() * sample).toInt()
        val y0 = ((t - pad).coerceAtLeast(0).toLong() * sample).toInt()
        val x1 = minOf((l + w + pad).toLong() * sample, imageW.toLong()).toInt()
        val y1 = minOf((t + h + pad).toLong() * sample, imageH.toLong()).toInt()
        if (x1 <= x0 || y1 <= y0) return null
        return intArrayOf(x0, y0, x1 - x0, y1 - y0)
    }

    fun ssivSample(imageW: Int, imageH: Int): Int =
        kotlin.math.ceil(kotlin.math.sqrt(imageW.toDouble() * imageH / 4_000_000.0)).toInt().coerceAtLeast(1)

    /** Webtoon strip: pure scale width / imageWidth; the view height must match the image aspect. */
    fun webtoon(
        rect: IntArray,
        imageW: Int,
        imageH: Int,
        viewW: Int,
        viewH: Int,
        left: Float,
        top: Float,
        out: FloatArray,
    ): Boolean {
        if (imageW <= 0 || imageH <= 0 || viewW <= 0) return false
        val scale = viewW.toFloat() / imageW
        if (abs(viewH - imageH * scale) > ASPECT_SLACK_PX) return false
        out[0] = rect[0] * scale + left
        out[1] = rect[1] * scale + top
        out[2] = (rect[0] + rect[2]) * scale + left
        out[3] = (rect[1] + rect[3]) * scale + top
        return true
    }

    /** WebtoonStripImageView truncates its height to whole pixels. */
    const val ASPECT_SLACK_PX = 2f
}
