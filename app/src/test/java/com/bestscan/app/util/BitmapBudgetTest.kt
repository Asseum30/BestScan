package com.bestscan.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BitmapBudgetTest {

    @Test
    fun computeRenderDimensions_respectsMaxDimensionAndPixelBudget() {
        // Ultra-tall receipt (100 x 3000 pt) scaled toward 1500px width would be 1500 x 45,000 = 67.5 MP!
        val (w, h) = BitmapBudget.computeRenderDimensions(
            pageWidthPt = 100,
            pageHeightPt = 3000,
            targetWidth = 1500,
            maxDimensionPx = 4096,
            maxTotalPixels = 10_000_000L
        )
        assertTrue("Width must be positive", w > 0)
        assertTrue("Height must be <= 4096, was $h", h <= 4096)
        assertTrue("Total pixels must be <= 10MP, was ${w.toLong() * h}", w.toLong() * h <= 10_000_000L)

        // Normal A4 page stays sharp
        val (a4w, a4h) = BitmapBudget.computeRenderDimensions(
            pageWidthPt = 595,
            pageHeightPt = 842,
            targetWidth = 1100
        )
        assertEquals(1100, a4w)
        assertTrue(a4h in 1550..1560)
    }

    @Test
    fun planLongImageParts_splitsSingleOversizedReceiptWithoutCroppingAnyPixels() {
        // Single 1080 x 28,000 px long receipt
        val parts = BitmapBudget.planLongImageParts(
            pageSizes = listOf(1080 to 28_000),
            dividerHeight = 16,
            maxPartHeight = 10_000,
            maxPartPixels = 12_000_000L
        )
        assertTrue("Expected at least 3 parts for 28,000px receipt, got ${parts.size}", parts.size >= 3)

        // Verify contiguous coverage from 0 to 28,000 with zero dropped pixels
        val slices = parts.flatten()
        var expectedTop = 0
        for (slice in slices) {
            assertEquals(0, slice.pageIndex)
            assertEquals(expectedTop, slice.sourceTopPx)
            expectedTop += slice.sourceHeightPx
            assertTrue(slice.sourceHeightPx <= 10_000)
            assertTrue(slice.renderedWidthPx.toLong() * slice.sourceHeightPx <= 12_000_000L)
        }
        assertEquals("Every single vertical pixel must be preserved", 28_000, expectedTop)
    }

    @Test
    fun planLongImageParts_handlesLargeDocumentOnLowMemoryBudget() {
        // 15 A4 pages under tight low-memory 4MP pixel cap
        val pages = List(15) { 1080 to 1528 }
        val maxPixels = 4_000_000L
        val parts = BitmapBudget.planLongImageParts(
            pageSizes = pages,
            dividerHeight = 16,
            maxPartHeight = 10_000,
            maxPartPixels = maxPixels
        )
        assertTrue(parts.size > 1)
        val coveredPages = parts.flatten().map { it.pageIndex }.distinct().sorted()
        assertEquals((0 until 15).toList(), coveredPages)

        for (part in parts) {
            val partW = part.maxOf { it.renderedWidthPx }
            val partH = part.sumOf { it.sourceHeightPx } + 16 * (part.size - 1).coerceAtLeast(0)
            assertTrue(
                "Part pixel count exceeded low-memory budget: ${partW.toLong() * partH}",
                partW.toLong() * partH <= maxPixels
            )
        }
    }
}
