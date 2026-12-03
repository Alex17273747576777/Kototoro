package org.skepsun.kototoro.reader.ui.compose

import androidx.compose.ui.unit.IntSize
import kotlin.math.roundToInt

/**
 * Decode size for the reader's auxiliary views: the page thumbnail, the zoom preview and the novel
 * chapter illustration.
 *
 * ## Why these three needed a size at all
 *
 * They built an `ImageRequest` with no size constraint, so Coil decoded the source at its original
 * resolution and the composable then scaled it down into a small box. Measured on the harness pages,
 * that is the difference between 13,50 MB and 7,00 MB for a mid-sized page and between 177 ms and
 * 12 ms when the source is large - the same waste H1 describes, in three small places.
 *
 * ## What the decode size is, and why it is not the viewport
 *
 * A reader's page can be zoomed. Decoding to the viewport would save the most memory and would make
 * the first pinch a blurry mess, because the bitmap would already be at fit scale and every zoom
 * gesture past 1x would sample it up. What these views actually draw at zoom 1 is the page fitted
 * into the viewport - `fitScale` below - and that is the floor the decode has to reach: going below it
 * is visible immediately, and going above it only costs memory the zoom may or may not need.
 *
 * So the target is `source * fitScale`, never upscaling, and the existing crop and split
 * transformations still run afterwards, which is why the aspect ratio of the source is preserved here
 * rather than recomputed.
 */
internal object ReaderAuxiliaryDecodeSize {

    /**
     * Size to hand to `ImageRequest.Builder.size(width, height)`, or `null` when it is not known yet.
     *
     * @param source the encoded size of the page, when it is already known (previews usually are not).
     * @param viewport the measured size of the composable that will draw it.
     */
    fun resolve(source: IntSize?, viewport: IntSize): IntSize? {
        if (viewport.width <= 0 || viewport.height <= 0) return null
        if (source == null || source.width <= 0 || source.height <= 0) return viewport
        val fitScale = minOf(
            viewport.width.toFloat() / source.width,
            viewport.height.toFloat() / source.height,
        )
        // A page smaller than the viewport is drawn at its own size; asking for more would upscale.
        if (fitScale >= 1f) return source
        val targetWidth = (source.width * fitScale).roundToInt().coerceIn(1, source.width)
        val targetHeight = (source.height * fitScale).roundToInt().coerceIn(1, source.height)
        return IntSize(targetWidth, targetHeight)
    }
}
