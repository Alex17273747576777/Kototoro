package org.skepsun.kototoro.reader.image

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.skepsun.kototoro.reader.core.IntSize
import org.skepsun.kototoro.reader.core.PageId

/**
 * The ladder has two budgets and they are easy to conflate:
 *
 *   planner budget  (single bitmap) : TilePolicy.DEFAULT_WORKING_SET_COST_BUDGET_BYTES = 64 MB
 *   residency cap   (tile ledger)   : TileMemoryBudget.DEFAULT_MAX_BYTES               = 256 MB
 *
 * The planner decides with the 64 MB one, so a page above it is tiled even when the ledger would have
 * held it. Nothing in the suite crossed the two numbers, so swapping one for the other compiled and
 * stayed green. These tests fail in that case.
 *
 * The ledger cap is asserted on the :app side (TileMemoryBudgetTest), because this module cannot see
 * :app; here the 256 MB figure appears only as the boundary the fixture must not reach.
 */
class TileBudgetLadderTest {

    private val planner = DecodePlanner()
    private val plannerBudget = TilePolicy.DEFAULT_WORKING_SET_COST_BUDGET_BYTES

    private val wide = RendererCapabilities.Resolved(maxDrawableWidthPx = 16384, maxDrawableHeightPx = 16384)

    @Test
    fun `the planner budget is 64 MB`() {
        assertEquals(64L * 1024 * 1024, plannerBudget)
    }

    @Test
    fun `a page of exactly 64 MiB still fits, one pixel more does not`() {
        // The boundary the test above depends on. 4096x4096 is exactly 64 MiB of ARGB_8888, so it
        // fits (`<=`); 4096x4097 is one pixel row over and must tile. Pinning both sides is what
        // keeps this fixture honest: someone lowering the budget to 32 MB fails here first.
        fun planFor(w: Int, h: Int) = planner.plan(
            pageId = PageId(9L),
            metadata = ImageSourceMetadata(size = IntSize(w, h), mimeType = "image/jpeg"),
            viewportWidth = w,
            viewportHeight = h,
            cameraScale = 1.0f,
            capabilities = wide,
        )

        val atBudget = 4096L * 4096L * 4L
        assertEquals(plannerBudget, atBudget, "4096x4096 ARGB_8888 must be exactly the planner budget")
        assertTrue(planFor(4096, 4096) !is DecodePlan.Tiled, "exactly at the budget must still be one bitmap")

        val overBudget = planFor(4096, 4097)
        assertTrue(overBudget is DecodePlan.Tiled, "one row over the budget must tile: was ${overBudget::class.simpleName}")
    }

    @Test
    fun `a page under the planner budget stays one bitmap`() {
        // 3000x4500 ARGB_8888 = 54,000,000 B (51.5 MiB), under 64 MB.
        val size = IntSize(3000, 4500)
        val bytes = size.width.toLong() * size.height.toLong() * 4L
        assertTrue(bytes <= plannerBudget, "fixture must sit under the planner budget: $bytes")

        val plan = planner.plan(
            pageId = PageId(1L),
            metadata = ImageSourceMetadata(size = size, mimeType = "image/jpeg"),
            viewportWidth = 3000,
            viewportHeight = 4500,
            cameraScale = 1.0f,
            capabilities = wide,
        )

        assertTrue(
            plan is DecodePlan.Single || plan is DecodePlan.SampledSingle,
            "a page of ${bytes}B must not be tiled: was ${plan::class.simpleName}",
        )
    }

    @Test
    fun `a page above the planner budget is tiled even though the ledger cap would hold it`() {
        // 4200x4200 ARGB_8888 = 70,560,000 B (67.3 MiB): above 64 MB, and far under the 256 MB cap.
        // 4096x4096 looks bigger than 64 MB and is not: it is exactly 64 MiB, which is <= the budget.
        val size = IntSize(4200, 4200)
        val bytes = size.width.toLong() * size.height.toLong() * 4L
        assertTrue(bytes > plannerBudget, "fixture must exceed the planner budget: $bytes")
        assertTrue(bytes < 256L * 1024 * 1024, "fixture must stay under the ledger cap: $bytes")

        val plan = planner.plan(
            pageId = PageId(2L),
            metadata = ImageSourceMetadata(size = size, mimeType = "image/jpeg"),
            viewportWidth = 4200,
            viewportHeight = 4200,
            cameraScale = 1.0f,
            capabilities = wide,
        )

        assertTrue(plan is DecodePlan.Tiled, "was ${plan::class.simpleName}")
    }
}
