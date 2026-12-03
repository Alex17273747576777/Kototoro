package org.skepsun.kototoro.reader.ui.compose

import androidx.compose.ui.unit.IntSize
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/**
 * The auxiliary views decode to what they draw at zoom 1, and no more.
 *
 * Each case here is a way the rule can be wrong that would be expensive in the reader: too small and
 * the first pinch shows a blurry page, too large and the view pays for pixels nobody sees, and an
 * upscale would be strictly worse than doing nothing.
 */
class ReaderAuxiliaryDecodeSizeTest {

    @Test
    fun `an unknown viewport gives no size so the request stays unconstrained`() {
        assertNull(ReaderAuxiliaryDecodeSize.resolve(source = null, viewport = IntSize.Zero))
    }

    @Test
    fun `an unknown source decodes to the viewport`() {
        // Previews are the case: their size is only known after they decode once.
        assertEquals(
            IntSize(1080, 1920),
            ReaderAuxiliaryDecodeSize.resolve(source = null, viewport = IntSize(1080, 1920)),
        )
    }

    @Test
    fun `a page wider than the viewport is decoded to the fitted width`() {
        // 3000x4500 in a 1080x1920 viewport is drawn at 1080 wide, so that is what it decodes to.
        assertEquals(
            IntSize(1080, 1620),
            ReaderAuxiliaryDecodeSize.resolve(
                source = IntSize(3000, 4500),
                viewport = IntSize(1080, 1920),
            ),
        )
    }

    @Test
    fun `a tall page is limited by height, not by width`() {
        // A webtoon strip in a wide viewport: the binding constraint is the viewport's height.
        assertEquals(
            IntSize(720, 1920),
            ReaderAuxiliaryDecodeSize.resolve(
                source = IntSize(1200, 3200),
                viewport = IntSize(1080, 1920),
            ),
        )
    }

    @Test
    fun `a page smaller than the viewport is left at its own size and never upscaled`() {
        assertEquals(
            IntSize(600, 800),
            ReaderAuxiliaryDecodeSize.resolve(
                source = IntSize(600, 800),
                viewport = IntSize(1080, 1920),
            ),
        )
    }

    @Test
    fun `a degenerate source falls back to the viewport rather than to a zero decode`() {
        assertEquals(
            IntSize(1080, 1920),
            ReaderAuxiliaryDecodeSize.resolve(source = IntSize(0, 0), viewport = IntSize(1080, 1920)),
        )
    }
}
