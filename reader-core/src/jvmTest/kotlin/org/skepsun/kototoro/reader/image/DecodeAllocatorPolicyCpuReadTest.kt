package org.skepsun.kototoro.reader.image

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.reader.core.IntSize
import org.skepsun.kototoro.reader.core.PageId

/**
 * Pins the rule that a page whose pixels will be read on the CPU (OCR, translation, colour analysis)
 * is never decoded into a hardware bitmap, even when the renderer could take one.
 *
 * Both pre-existing tests in `:app` exercise PixelUsage.DISPLAY_ONLY only, so this branch could be
 * inverted by a refactor without a single failure. The counter-cases are here on purpose: a test that
 * only asserted `CPU_READ_REQUIRED -> SOFTWARE` would also pass if the resolver returned SOFTWARE for
 * everything.
 */
class DecodeAllocatorPolicyCpuReadTest {

    @Test
    fun `reading pixels on the CPU wins over the renderer allowing hardware`() {
        assertEquals(
            DecodeAllocatorPolicy.SOFTWARE,
            DecodeAllocatorPolicy.resolve(PixelUsage.CPU_READ_REQUIRED, allowHardware = true),
        )
    }

    @Test
    fun `display-only with hardware allowed resolves to hardware`() {
        assertEquals(
            DecodeAllocatorPolicy.HARDWARE,
            DecodeAllocatorPolicy.resolve(PixelUsage.DISPLAY_ONLY, allowHardware = true),
        )
    }

    @Test
    fun `display-only without hardware falls back to software`() {
        assertEquals(
            DecodeAllocatorPolicy.SOFTWARE,
            DecodeAllocatorPolicy.resolve(PixelUsage.DISPLAY_ONLY, allowHardware = false),
        )
    }

    @Test
    fun `region tiles decode to software regardless of the hardware flag`() {
        assertEquals(
            DecodeAllocatorPolicy.SOFTWARE,
            DecodeAllocatorPolicy.resolve(PixelUsage.REGION_TILE, allowHardware = true),
        )
    }

    @Test
    fun `the planner carries the CPU-read decision into the plan it returns`() {
        val planner = DecodePlanner()
        val plan = planner.plan(
            pageId = PageId(1L),
            metadata = ImageSourceMetadata(size = IntSize(800, 1440), mimeType = "image/jpeg"),
            viewportWidth = 1080,
            viewportHeight = 2400,
            cameraScale = 1.0f,
            pixelUsage = PixelUsage.CPU_READ_REQUIRED,
            capabilities = RendererCapabilities.Resolved(maxDrawableWidthPx = 4096, maxDrawableHeightPx = 4096),
        )

        assertTrue(plan is DecodePlan.Single, "was ${plan::class.simpleName}")
        assertEquals(DecodeAllocatorPolicy.SOFTWARE, (plan as DecodePlan.Single).allocatorPolicy)
    }
}
