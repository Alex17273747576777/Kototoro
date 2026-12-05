package org.skepsun.kototoro.reader.image

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

/**
 * Step 1 of #7: the encode decision becomes a pure function with a test, so the quality can be changed
 * later *with evidence* instead of by editing a number inside an Android class.
 *
 * These tests describe today's behaviour (q92, JPEG for opaque, WEBP for transparent). When the q85
 * step lands, the first one is the test that must change, together with the pixel-fidelity test.
 */
class SuperResolutionEncodeChoiceTest {

    @Test
    fun `opaque sources are written as jpeg at 92`() {
        val choice = SuperResolutionEncodeChoice.resolve(isOpaqueSource = true)
        assertEquals(SuperResolutionEncodeFormat.JPEG, choice.format)
        assertEquals("jpg", choice.format.extension)
        assertEquals(92, choice.quality)
    }

    @Test
    fun `sources with transparency are written as webp, never jpeg`() {
        val choice = SuperResolutionEncodeChoice.resolve(isOpaqueSource = false)
        assertEquals(SuperResolutionEncodeFormat.WEBP, choice.format)
        assertEquals("webp", choice.format.extension)
        assertEquals(92, choice.quality)
    }

    @Test
    fun `png is not a supported output format`() {
        assertEquals(
            listOf(SuperResolutionEncodeFormat.JPEG, SuperResolutionEncodeFormat.WEBP),
            SuperResolutionEncodeChoice.SUPPORTED_FORMATS,
        )
    }

    @Test
    fun `an out-of-range quality is rejected instead of silently clamped`() {
        assertThrows(IllegalArgumentException::class.java) {
            SuperResolutionEncodeChoice.resolve(isOpaqueSource = true, quality = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SuperResolutionEncodeChoice.resolve(isOpaqueSource = true, quality = 101)
        }
    }

    @Test
    fun `the quality is a parameter, so q85 is one call site away`() {
        val q85 = SuperResolutionEncodeChoice.resolve(isOpaqueSource = true, quality = 85)
        assertEquals(85, q85.quality)
        assertEquals(SuperResolutionEncodeFormat.JPEG, q85.format)
    }
}
