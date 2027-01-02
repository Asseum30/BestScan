package com.bestscan.app.util

import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Represents a vertical slice of a PDF page to be rendered into a long-image part.
 * When a single page exceeds the height or pixel budget (e.g., an ultra-tall receipt),
 * it is split into multiple contiguous slices so zero pixels are ever silently cropped.
 */
data class LongImageSlice(
    val pageIndex: Int,
    val sourceTopPx: Int,
    val sourceHeightPx: Int,
    val renderedWidthPx: Int,
    val renderedFullHeightPx: Int
)

/**
 * Pure memory & pixel budget planner for PDF rendering, OCR, and Long Image stitching.
 */
object BitmapBudget {

    const val DEFAULT_MAX_DIMENSION_PX = 4_096
    const val DEFAULT_VIEWER_MAX_PIXELS = 12_000_000L
    const val DEFAULT_OCR_MAX_PIXELS = 10_000_000L
    const val DEFAULT_LONG_IMAGE_MAX_HEIGHT = 10_000
    const val DEFAULT_LONG_IMAGE_MAX_PIXELS = 12_000_000L

    /**
     * Computes a safe maximum pixel budget for a single ARGB_8888 bitmap (4 bytes/pixel)
     * given the current JVM/ART heap limit so low-memory devices stay comfortably within RAM.
     */
    fun safeSingleBitmapMaxPixels(
        maxHeapBytes: Long = Runtime.getRuntime().maxMemory(),
        hardCapPixels: Long = DEFAULT_VIEWER_MAX_PIXELS
    ): Long {
        val budgetBytes = (maxHeapBytes / 8L).coerceAtLeast(8L * 1024L * 1024L)
        val heapBoundPixels = budgetBytes / 4L
        return min(heapBoundPixels, hardCapPixels).coerceAtLeast(1_000_000L)
    }

    /**
     * Computes aspect-ratio-preserving render dimensions bounded by both [maxDimensionPx]
     * and [maxTotalPixels].
     */
    fun computeRenderDimensions(
        pageWidthPt: Int,
        pageHeightPt: Int,
        targetWidth: Int,
        maxDimensionPx: Int = DEFAULT_MAX_DIMENSION_PX,
        maxTotalPixels: Long = DEFAULT_VIEWER_MAX_PIXELS
    ): Pair<Int, Int> {
        val safeW = pageWidthPt.coerceAtLeast(1).toDouble()
        val safeH = pageHeightPt.coerceAtLeast(1).toDouble()
        var scale = targetWidth.coerceAtLeast(1).toDouble() / safeW

        var width = (safeW * scale).coerceAtLeast(1.0)
        var height = (safeH * scale).coerceAtLeast(1.0)

        if (width > maxDimensionPx) {
            val f = maxDimensionPx / width
            width *= f
            height *= f
        }
        if (height > maxDimensionPx) {
            val f = maxDimensionPx / height
            width *= f
            height *= f
        }

        val pixels = width * height
        if (pixels > maxTotalPixels.toDouble()) {
            val f = sqrt(maxTotalPixels.toDouble() / pixels)
            width *= f
            height *= f
        }

        val finalW = floor(width).toInt().coerceAtLeast(1)
        val finalH = floor(height).toInt().coerceAtLeast(1)
        return finalW to finalH
    }

    /**
     * Partitions rendered pages (width, height) into height- and pixel-bounded output parts.
     * Any individual oversized page (e.g. a 25,000px receipt) is split vertically into multiple
     * contiguous [LongImageSlice] sections so zero content is ever truncated or cropped.
     */
    fun planLongImageParts(
        pageSizes: List<Pair<Int, Int>>,
        dividerHeight: Int = 16,
        maxPartHeight: Int = DEFAULT_LONG_IMAGE_MAX_HEIGHT,
        maxPartPixels: Long = DEFAULT_LONG_IMAGE_MAX_PIXELS
    ): List<List<LongImageSlice>> {
        if (pageSizes.isEmpty()) return emptyList()

        // Step 1: expand each page into one or more vertical slices that each fit within the budget.
        val allSlices = mutableListOf<LongImageSlice>()
        pageSizes.forEachIndexed { pageIndex, (rawW, rawH) ->
            val w = rawW.coerceAtLeast(1)
            val h = rawH.coerceAtLeast(1)
            val maxSliceHeightForWidth = min(
                maxPartHeight.toLong(),
                (maxPartPixels / w.toLong()).coerceAtLeast(512L)
            ).toInt().coerceAtLeast(512)

            if (h <= maxSliceHeightForWidth) {
                allSlices.add(
                    LongImageSlice(
                        pageIndex = pageIndex,
                        sourceTopPx = 0,
                        sourceHeightPx = h,
                        renderedWidthPx = w,
                        renderedFullHeightPx = h
                    )
                )
            } else {
                var offsetY = 0
                while (offsetY < h) {
                    val sliceH = min(maxSliceHeightForWidth, h - offsetY)
                    allSlices.add(
                        LongImageSlice(
                            pageIndex = pageIndex,
                            sourceTopPx = offsetY,
                            sourceHeightPx = sliceH,
                            renderedWidthPx = w,
                            renderedFullHeightPx = h
                        )
                    )
                    offsetY += sliceH
                }
            }
        }

        // Step 2: pack slices sequentially into output parts bounded by both maxPartHeight and maxPartPixels.
        val parts = mutableListOf<List<LongImageSlice>>()
        var currentPart = mutableListOf<LongImageSlice>()
        var currentHeight = 0
        var currentMaxWidth = 0

        for (slice in allSlices) {
            val addedHeight = if (currentPart.isEmpty()) {
                slice.sourceHeightPx
            } else {
                // Use divider only between different pages (keep tiled sections of the same page seamless)
                val samePageContinuation = currentPart.last().pageIndex == slice.pageIndex
                val gap = if (samePageContinuation) 0 else dividerHeight
                slice.sourceHeightPx + gap
            }
            val candidateHeight = currentHeight + addedHeight
            val candidateWidth = maxOf(currentMaxWidth, slice.renderedWidthPx)
            val candidatePixels = candidateWidth.toLong() * candidateHeight.toLong()

            if (currentPart.isNotEmpty() && (candidateHeight > maxPartHeight || candidatePixels > maxPartPixels)) {
                parts.add(currentPart)
                currentPart = mutableListOf(slice)
                currentHeight = slice.sourceHeightPx
                currentMaxWidth = slice.renderedWidthPx
            } else {
                currentPart.add(slice)
                currentHeight = candidateHeight
                currentMaxWidth = candidateWidth
            }
        }
        if (currentPart.isNotEmpty()) {
            parts.add(currentPart)
        }
        return parts
    }
}
