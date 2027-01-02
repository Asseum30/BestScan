package com.bestscan.app.util

import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

data class PageBatchOutcome(
    val totalPages: Int,
    val succeededCount: Int,
    val failedCount: Int
) {
    val hasPartialFailure: Boolean get() = succeededCount > 0 && failedCount > 0
}

data class PreparedPrintFile(
    val readablePdf: File,
    val isTemp: Boolean
)

/**
 * BestScan On-Device PDF & Conversion Engine.
 *
 * - Uses PdfBox-Android to preserve original vector/selectable text pages during merge,
 *   reorder, extract, append, sign, watermark, and timestamp operations.
 * - Uses exact ISO 216 A4 page dimensions (595 x 842 PDF points) while embedding
 *   high-resolution images (up to 2200px) so prints remain sharp.
 * - Enforces [BitmapBudget] pixel/memory caps and streams/recycles one rendered page at a time.
 * - Strictly separates private temporary Share caches from explicit public Gallery saves.
 */
object PdfTools {

    // True A4 page size in PDF points (72 pt/in = 595 x 842 pt)
    const val A4_WIDTH_PT = 595f
    const val A4_HEIGHT_PT = 842f
    private val A4_RECT = PDRectangle(A4_WIDTH_PT, A4_HEIGHT_PT)

    fun generateThumbnail(pdfFile: File, outputThumbFile: File): Boolean {
        if (!pdfFile.exists()) return false
        return try {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { renderer ->
                    if (renderer.pageCount == 0) return false
                    renderer.openPage(0).use { page ->
                        val targetWidth = 360
                        val scale = targetWidth.toFloat() / page.width.coerceAtLeast(1)
                        val targetHeight = (page.height * scale).toInt().coerceAtLeast(1)

                        val bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
                        try {
                            Canvas(bitmap).drawColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val ok = FileOutputStream(outputThumbFile).use { out ->
                                val compressed = bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                                out.flush()
                                compressed
                            }
                            if (!ok || outputThumbFile.length() <= 0L) {
                                runCatching { outputThumbFile.delete() }
                                false
                            } else {
                                true
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
            }
        } catch (_: Exception) {
            runCatching { outputThumbFile.delete() }
            false
        }
    }

    /**
     * Verifies that [pdfFile] exists, opens cleanly via PdfBox, and contains exactly
     * [expectedPageCount] readable pages (> 0).
     */
    fun verifyPdfIntegrity(pdfFile: File, expectedPageCount: Int): Boolean {
        if (expectedPageCount <= 0 || !pdfFile.isFile || pdfFile.length() <= 0L) return false
        return try {
            PDDocument.load(pdfFile).use { doc ->
                if (doc.numberOfPages != expectedPageCount) return false
                for (i in 0 until expectedPageCount) {
                    if (doc.getPage(i) == null) return false
                }
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun getPdfPageCount(pdfFile: File): Int {
        if (!pdfFile.exists()) return 0
        return try {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { renderer -> renderer.pageCount }
            }
        } catch (_: Exception) {
            0
        }
    }

    /**
     * Streams a PDF one page at a time, immediately recycling each page's Bitmap after [onPage] finishes
     * so large multi-page PDFs never trigger OutOfMemoryError.
     */
    fun forEachRenderedPage(
        pdfFile: File,
        maxWidth: Int = 1200,
        onPage: (pageIndex: Int, totalPages: Int, bitmap: Bitmap) -> Unit
    ): Int {
        if (!pdfFile.exists()) return 0
        var processed = 0
        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { renderer ->
                val total = renderer.pageCount
                for (index in 0 until total) {
                    val bitmap = renderSinglePage(renderer, index, maxWidth)
                    try {
                        onPage(index, total, bitmap)
                        processed++
                    } finally {
                        bitmap.recycle()
                    }
                }
            }
        }
        return processed
    }

    private fun renderSinglePage(renderer: PdfRenderer, pageIndex: Int, maxWidth: Int): Bitmap {
        return renderer.openPage(pageIndex).use { page ->
            val maxPixels = BitmapBudget.safeSingleBitmapMaxPixels()
            val (width, height) = BitmapBudget.computeRenderDimensions(
                pageWidthPt = page.width,
                pageHeightPt = page.height,
                targetWidth = maxWidth,
                maxTotalPixels = maxPixels
            )
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bmp ->
                Canvas(bmp).drawColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
        }
    }

    private fun renderPageSlice(renderer: PdfRenderer, slice: LongImageSlice): Bitmap {
        return renderer.openPage(slice.pageIndex).use { page ->
            val scaleX = slice.renderedWidthPx.toFloat() / page.width.coerceAtLeast(1)
            val scaleY = slice.renderedFullHeightPx.toFloat() / page.height.coerceAtLeast(1)
            val bmp = Bitmap.createBitmap(
                slice.renderedWidthPx,
                slice.sourceHeightPx,
                Bitmap.Config.ARGB_8888
            )
            Canvas(bmp).drawColor(Color.WHITE)
            val matrix = Matrix().apply {
                postScale(scaleX, scaleY)
                postTranslate(0f, -slice.sourceTopPx.toFloat())
            }
            page.render(bmp, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            bmp
        }
    }

    private fun decodeScaledBitmap(context: Context, uri: Uri, maxDim: Int = 2200): Bitmap? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, boundsOpts)
            }
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null
            var sampleSize = 1
            while (boundsOpts.outWidth / sampleSize > maxDim || boundsOpts.outHeight / sampleSize > maxDim) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun addImagePageToPdDocument(
        pdDoc: PDDocument,
        bitmap: Bitmap,
        timestampOverlay: Bitmap? = null
    ) {
        val page = PDPage(A4_RECT)
        pdDoc.addPage(page)
        val pdImage = JPEGFactory.createFromImage(pdDoc, bitmap, 0.90f)
        val margin = 20f
        val availW = A4_WIDTH_PT - margin * 2f
        val availH = A4_HEIGHT_PT - margin * 2f
        val scale = min(availW / bitmap.width.toFloat(), availH / bitmap.height.toFloat())
        val drawW = bitmap.width * scale
        val drawH = bitmap.height * scale
        val x = (A4_WIDTH_PT - drawW) / 2f
        val y = (A4_HEIGHT_PT - drawH) / 2f

        PDPageContentStream(pdDoc, page).use { cs ->
            cs.drawImage(pdImage, x, y, drawW, drawH)
            if (timestampOverlay != null) {
                val tsImg = LosslessFactory.createFromImage(pdDoc, timestampOverlay)
                val tsW = 160f
                val tsH = tsW * (timestampOverlay.height.toFloat() / timestampOverlay.width.coerceAtLeast(1))
                cs.drawImage(tsImg, A4_WIDTH_PT - tsW - 18f, 16f, tsW, tsH)
            }
        }
    }

    fun createPdfFromImages(
        context: Context,
        imageUris: List<Uri>,
        outputPdf: File,
        addTimestamp: Boolean = false
    ): PageBatchOutcome {
        if (imageUris.isEmpty()) return PageBatchOutcome(0, 0, 0)
        var pageCount = 0
        var failedCount = 0
        val tsBitmap = if (addTimestamp) createTimestampBitmap(formatDate(System.currentTimeMillis())) else null
        val pdDoc = PDDocument()
        try {
            imageUris.forEach { uri ->
                val bmp = decodeScaledBitmap(context, uri, maxDim = 2200)
                if (bmp == null) {
                    failedCount++
                    return@forEach
                }
                try {
                    addImagePageToPdDocument(pdDoc, bmp, tsBitmap)
                    pageCount++
                } catch (_: Exception) {
                    failedCount++
                } finally {
                    bmp.recycle()
                }
            }
            if (pageCount > 0) {
                pdDoc.save(outputPdf)
            } else {
                runCatching { outputPdf.delete() }
            }
            return PageBatchOutcome(
                totalPages = pageCount,
                succeededCount = pageCount,
                failedCount = failedCount
            )
        } finally {
            pdDoc.close()
            tsBitmap?.recycle()
        }
    }

    private fun decodeScaledBitmapFromFile(file: File, maxDim: Int = 2200): Bitmap? {
        if (!file.exists() || file.length() <= 0L) return null
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, boundsOpts)
            if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null
            var sampleSize = 1
            while (boundsOpts.outWidth / sampleSize > maxDim || boundsOpts.outHeight / sampleSize > maxDim) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
        } catch (_: Exception) {
            null
        }
    }

    private fun addImagePageToPdDocumentWithBox(
        pdDoc: PDDocument,
        bitmap: Bitmap,
        pageRect: PDRectangle = A4_RECT,
        timestampOverlay: Bitmap? = null
    ) {
        val page = PDPage(pageRect)
        pdDoc.addPage(page)
        val pdImage = JPEGFactory.createFromImage(pdDoc, bitmap, 0.90f)
        val margin = if (pageRect === A4_RECT) 20f else 0f
        val availW = (pageRect.width - margin * 2f).coerceAtLeast(1f)
        val availH = (pageRect.height - margin * 2f).coerceAtLeast(1f)
        val scale = min(availW / bitmap.width.toFloat(), availH / bitmap.height.toFloat())
        val drawW = bitmap.width * scale
        val drawH = bitmap.height * scale
        val x = pageRect.lowerLeftX + (pageRect.width - drawW) / 2f
        val y = pageRect.lowerLeftY + (pageRect.height - drawH) / 2f

        PDPageContentStream(pdDoc, page).use { cs ->
            cs.drawImage(pdImage, x, y, drawW, drawH)
            if (timestampOverlay != null) {
                val tsImg = LosslessFactory.createFromImage(pdDoc, timestampOverlay)
                val tsW = 160f
                val tsH = tsW * (timestampOverlay.height.toFloat() / timestampOverlay.width.coerceAtLeast(1))
                cs.drawImage(tsImg, pageRect.upperRightX - tsW - 18f, pageRect.lowerLeftY + 16f, tsW, tsH)
            }
        }
    }

    /**
     * Converts [imageFiles] into a PDF. When [requireAllPages] is true (default for Studio),
     * ANY failed decode/encode aborts completely, deletes [outputPdf], and never returns partial success.
     */
    fun createPdfFromImageFiles(
        imageFiles: List<File>,
        outputPdf: File,
        addTimestamp: Boolean = false,
        requireAllPages: Boolean = true
    ): PageBatchOutcome {
        if (imageFiles.isEmpty()) return PageBatchOutcome(0, 0, 0)
        var pageCount = 0
        var failedCount = 0
        val tsBitmap = if (addTimestamp) createTimestampBitmap(formatDate(System.currentTimeMillis())) else null
        val pdDoc = PDDocument()
        var saved = false
        try {
            for (file in imageFiles) {
                val bmp = decodeScaledBitmapFromFile(file, maxDim = 2200)
                if (bmp == null) {
                    failedCount++
                    if (requireAllPages) break
                    continue
                }
                try {
                    addImagePageToPdDocument(pdDoc, bmp, tsBitmap)
                    pageCount++
                } catch (_: Exception) {
                    failedCount++
                    if (requireAllPages) break
                } finally {
                    bmp.recycle()
                }
            }
            val strictOk = !requireAllPages || (failedCount == 0 && pageCount == imageFiles.size)
            if (pageCount > 0 && strictOk) {
                pdDoc.save(outputPdf)
                saved = true
            } else {
                runCatching { outputPdf.delete() }
                return PageBatchOutcome(
                    totalPages = 0,
                    succeededCount = 0,
                    failedCount = failedCount.coerceAtLeast(imageFiles.size - pageCount)
                )
            }
        } catch (t: Throwable) {
            runCatching { outputPdf.delete() }
            throw t
        } finally {
            pdDoc.close()
            tsBitmap?.recycle()
        }

        if (saved && !verifyPdfIntegrity(outputPdf, pageCount)) {
            runCatching { outputPdf.delete() }
            return PageBatchOutcome(totalPages = 0, succeededCount = 0, failedCount = imageFiles.size)
        }
        return PageBatchOutcome(
            totalPages = pageCount,
            succeededCount = pageCount,
            failedCount = failedCount
        )
    }

    /**
     * Builds an updated PDF from [sourcePdf] and [pages] in exact order:
     * - Unchanged pages (`sourcePageIndex != null && !hasVisualEdits`) are imported directly via
     *   PdfBox `importPage(...)`, preserving searchable/selectable text, vectors, links, and geometry.
     * - Only visually edited or newly added pages are rendered and embedded as crisp images.
     * - Fails completely and deletes [outputPdf] if [pages] is empty or ANY page fails.
     */
    fun buildEditedPdfPreservingSourcePages(
        sourcePdf: File,
        pages: List<StudioPageState>,
        outputPdf: File
    ): PageBatchOutcome {
        if (pages.isEmpty() || !sourcePdf.isFile) {
            return PageBatchOutcome(0, 0, pages.size)
        }
        var written = 0
        try {
            PDDocument.load(sourcePdf).use { srcDoc ->
                val srcTotal = srcDoc.numberOfPages
                if (srcTotal <= 0) return PageBatchOutcome(0, 0, pages.size)
                PDDocument().use { destDoc ->
                    for (page in pages) {
                        val srcIdx = page.sourcePageIndex
                        if (srcIdx != null && !page.hasVisualEdits) {
                            if (srcIdx !in 0 until srcTotal) {
                                throw java.io.IOException("Source page index out of bounds: $srcIdx")
                            }
                            destDoc.importPage(srcDoc.getPage(srcIdx))
                            written++
                        } else {
                            val bmp = ImageEditorUtils.renderPageBitmap(
                                page = page,
                                maxDimension = 2000,
                                includeAnnotations = true
                            ) ?: throw java.io.IOException("Failed to render edited page ${written + 1}")
                            try {
                                val targetRect = if (srcIdx != null && srcIdx in 0 until srcTotal) {
                                    val srcPage = srcDoc.getPage(srcIdx)
                                    val box = srcPage.cropBox ?: srcPage.mediaBox ?: A4_RECT
                                    PDRectangle(box.lowerLeftX, box.lowerLeftY, box.width, box.height)
                                } else {
                                    A4_RECT
                                }
                                addImagePageToPdDocumentWithBox(destDoc, bmp, targetRect, null)
                                written++
                            } finally {
                                bmp.recycle()
                            }
                        }
                    }
                    if (written != pages.size || destDoc.numberOfPages != pages.size) {
                        throw java.io.IOException("Edited PDF page count mismatch: expected ${pages.size}, got $written")
                    }
                    destDoc.save(outputPdf)
                }
            }
        } catch (t: Throwable) {
            runCatching { outputPdf.delete() }
            throw t
        }

        if (!verifyPdfIntegrity(outputPdf, pages.size)) {
            runCatching { outputPdf.delete() }
            return PageBatchOutcome(0, 0, pages.size)
        }
        return PageBatchOutcome(totalPages = written, succeededCount = written, failedCount = 0)
    }

    fun renderPdfPagesToTempImages(
        context: Context,
        pdfFile: File,
        targetDir: File,
        maxWidth: Int = 1400,
        jpegQuality: Int = 88
    ): List<EmbeddedPageImage> {
        if (!pdfFile.exists()) return emptyList()
        if (!targetDir.exists()) targetDir.mkdirs()
        val images = mutableListOf<EmbeddedPageImage>()
        try {
            withReadablePdf(context, pdfFile) { readable ->
                forEachRenderedPage(readable, maxWidth = maxWidth) { idx, _, bmp ->
                    val imgFile = File(targetDir, "page_${idx + 1}_${java.util.UUID.randomUUID().toString().take(6)}.jpg")
                    FileOutputStream(imgFile).use { out ->
                        if (!bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)) {
                            throw IllegalStateException("Failed to compress rendered PDF page")
                        }
                    }
                    images.add(EmbeddedPageImage(imgFile, bmp.width, bmp.height))
                }
            }
            return images
        } catch (e: Exception) {
            images.forEach { runCatching { it.file.delete() } }
            throw e
        }
    }

    fun createIdCardPdf(
        context: Context,
        imageUris: List<Uri>,
        outputPdf: File
    ): Boolean {
        if (imageUris.isEmpty()) return false
        val bitmaps = imageUris.take(2).mapNotNull { decodeScaledBitmap(context, it, maxDim = 2000) }
        if (bitmaps.isEmpty()) return false

        val pdDoc = PDDocument()
        try {
            val page = PDPage(A4_RECT)
            pdDoc.addPage(page)

            val margin = 42f
            val availW = A4_WIDTH_PT - margin * 2f
            val slotH = (A4_HEIGHT_PT - margin * 3f) / 2f

            PDPageContentStream(pdDoc, page).use { cs ->
                bitmaps.forEachIndexed { idx, bmp ->
                    val pdImage = JPEGFactory.createFromImage(pdDoc, bmp, 0.92f)
                    val scale = min(availW / bmp.width.toFloat(), slotH / bmp.height.toFloat())
                    val drawW = bmp.width * scale
                    val drawH = bmp.height * scale
                    val x = (A4_WIDTH_PT - drawW) / 2f
                    // PDF coordinate origin is bottom-left: idx=0 is top slot, idx=1 is bottom slot
                    val slotBottomY = if (idx == 0) A4_HEIGHT_PT - margin - slotH else margin
                    val y = slotBottomY + (slotH - drawH) / 2f

                    cs.drawImage(pdImage, x, y, drawW, drawH)
                    cs.setStrokingColor(0.75f, 0.78f, 0.82f)
                    cs.setLineWidth(1.2f)
                    cs.addRect(x, y, drawW, drawH)
                    cs.stroke()
                }
            }
            pdDoc.save(outputPdf)
            return true
        } finally {
            pdDoc.close()
            bitmaps.forEach { it.recycle() }
        }
    }

    /**
     * Collage: places 2 to 4 high-resolution images cleanly in a grid on a true A4 (595x842 pt) PDF page.
     */
    fun createCollagePdf(
        context: Context,
        imageUris: List<Uri>,
        outputPdf: File
    ): Boolean {
        val bitmaps = imageUris.take(4).mapNotNull { decodeScaledBitmap(context, it, maxDim = 1800) }
        if (bitmaps.isEmpty()) return false

        val pdDoc = PDDocument()
        try {
            val page = PDPage(A4_RECT)
            pdDoc.addPage(page)

            val margin = 24f
            val gap = 18f
            val cols = if (bitmaps.size <= 2) 1 else 2
            val rows = if (bitmaps.size == 1) 1 else 2

            val cellW = (A4_WIDTH_PT - margin * 2f - gap * (cols - 1)) / cols
            val cellH = (A4_HEIGHT_PT - margin * 2f - gap * (rows - 1)) / rows

            PDPageContentStream(pdDoc, page).use { cs ->
                bitmaps.forEachIndexed { idx, bmp ->
                    val col = idx % cols
                    val row = idx / cols
                    val cellLeft = margin + col * (cellW + gap)
                    val cellBottom = A4_HEIGHT_PT - margin - (row + 1) * cellH - row * gap

                    val pdImage = JPEGFactory.createFromImage(pdDoc, bmp, 0.90f)
                    val scale = min(cellW / bmp.width.toFloat(), cellH / bmp.height.toFloat())
                    val drawW = bmp.width * scale
                    val drawH = bmp.height * scale
                    val x = cellLeft + (cellW - drawW) / 2f
                    val y = cellBottom + (cellH - drawH) / 2f

                    cs.drawImage(pdImage, x, y, drawW, drawH)
                    cs.setStrokingColor(0.8f, 0.83f, 0.88f)
                    cs.setLineWidth(1f)
                    cs.addRect(x, y, drawW, drawH)
                    cs.stroke()
                }
            }
            pdDoc.save(outputPdf)
            return true
        } finally {
            pdDoc.close()
            bitmaps.forEach { it.recycle() }
        }
    }

    /**
     * Appends new image pages to an existing PDF while keeping all original pages
     * (including selectable text & vectors) 100% intact.
     * Never writes [outputPdf] if zero new pages were appended successfully.
     */
    fun appendImagesToPdf(
        context: Context,
        existingPdf: File,
        newImageUris: List<Uri>,
        outputPdf: File
    ): PageBatchOutcome {
        if (!existingPdf.exists() || newImageUris.isEmpty()) {
            return PageBatchOutcome(0, 0, newImageUris.size)
        }
        var addedCount = 0
        var failedCount = 0
        PDDocument.load(existingPdf).use { pdDoc ->
            newImageUris.forEach { uri ->
                val bmp = decodeScaledBitmap(context, uri, maxDim = 2200)
                if (bmp == null) {
                    failedCount++
                    return@forEach
                }
                try {
                    addImagePageToPdDocument(pdDoc, bmp)
                    addedCount++
                } catch (_: Exception) {
                    failedCount++
                } finally {
                    bmp.recycle()
                }
            }
            if (addedCount == 0) {
                runCatching { outputPdf.delete() }
                return PageBatchOutcome(0, 0, failedCount)
            }
            val total = pdDoc.numberOfPages
            pdDoc.save(outputPdf)
            return PageBatchOutcome(totalPages = total, succeededCount = addedCount, failedCount = failedCount)
        }
    }

    /**
     * Stamps a clean timestamp badge onto every page of an existing PDF without flattening text/vectors.
     */
    fun applyTimestampToPdf(sourcePdf: File, outputPdf: File): Int {
        if (!sourcePdf.exists()) return 0
        val tsBmp = createTimestampBitmap(formatDate(System.currentTimeMillis()))
        try {
            PDDocument.load(sourcePdf).use { pdDoc ->
                val tsImg = LosslessFactory.createFromImage(pdDoc, tsBmp)
                for (i in 0 until pdDoc.numberOfPages) {
                    val page = pdDoc.getPage(i)
                    val box = page.cropBox ?: page.mediaBox ?: A4_RECT
                    val tsW = (box.width * 0.27f).coerceIn(110f, 190f)
                    val tsH = tsW * (tsBmp.height.toFloat() / tsBmp.width.coerceAtLeast(1))
                    PDPageContentStream(
                        pdDoc,
                        page,
                        PDPageContentStream.AppendMode.APPEND,
                        true,
                        true
                    ).use { cs ->
                        cs.drawImage(tsImg, box.upperRightX - tsW - 18f, box.lowerLeftY + 16f, tsW, tsH)
                    }
                }
                val total = pdDoc.numberOfPages
                if (total > 0) pdDoc.save(outputPdf)
                return total
            }
        } finally {
            tsBmp.recycle()
        }
    }

    private fun createTimestampBitmap(text: String): Bitmap {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 36f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val textW = paint.measureText(text)
        val padX = 24f
        val padY = 16f
        val width = (textW + padX * 2f).toInt().coerceAtLeast(120)
        val height = (paint.textSize + padY * 2f).toInt().coerceAtLeast(48)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(185, 15, 23, 42)
        }
        canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), 14f, 14f, bgPaint)
        canvas.drawText(text, padX, height - padY - 4f, paint)
        return bmp
    }

    /**
     * Stamps a transparent signature bitmap onto [targetPageIndex] without flattening the underlying PDF text/vectors.
     */
    fun applySignatureToPdf(
        sourcePdf: File,
        signatureBitmap: Bitmap,
        targetPageIndex: Int,
        outputPdf: File
    ): Int {
        if (!sourcePdf.exists()) return 0
        PDDocument.load(sourcePdf).use { pdDoc ->
            val total = pdDoc.numberOfPages
            if (total == 0) return 0
            val idx = targetPageIndex.coerceIn(0, total - 1)
            val page = pdDoc.getPage(idx)
            val box = page.cropBox ?: page.mediaBox ?: A4_RECT
            val sigImg = LosslessFactory.createFromImage(pdDoc, signatureBitmap)
            val sigW = box.width * 0.30f
            val sigH = sigW * (signatureBitmap.height.toFloat() / signatureBitmap.width.coerceAtLeast(1))
            val x = box.upperRightX - sigW - box.width * 0.08f
            val y = box.lowerLeftY + box.height * 0.07f

            PDPageContentStream(
                pdDoc,
                page,
                PDPageContentStream.AppendMode.APPEND,
                true,
                true
            ).use { cs ->
                cs.drawImage(sigImg, x, y, sigW, sigH)
            }
            pdDoc.save(outputPdf)
            return total
        }
    }

    /**
     * Stamps a Unicode-safe (Arabic/Latin/Turkish) translucent diagonal watermark overlay
     * onto every page of an existing PDF while keeping all original text & vector graphics intact.
     */
    fun applyWatermarkToPdf(
        sourcePdf: File,
        watermarkText: String,
        outputPdf: File
    ): Int {
        if (!sourcePdf.exists()) return 0
        val wmBmp = createWatermarkOverlayBitmap(watermarkText)
        try {
            PDDocument.load(sourcePdf).use { pdDoc ->
                val total = pdDoc.numberOfPages
                if (total == 0) return 0
                val wmImg = LosslessFactory.createFromImage(pdDoc, wmBmp)
                for (i in 0 until total) {
                    val page = pdDoc.getPage(i)
                    val box = page.cropBox ?: page.mediaBox ?: A4_RECT
                    PDPageContentStream(
                        pdDoc,
                        page,
                        PDPageContentStream.AppendMode.APPEND,
                        true,
                        true
                    ).use { cs ->
                        cs.drawImage(wmImg, box.lowerLeftX, box.lowerLeftY, box.width, box.height)
                    }
                }
                pdDoc.save(outputPdf)
                return total
            }
        } finally {
            wmBmp.recycle()
        }
    }

    private fun createWatermarkOverlayBitmap(watermarkText: String): Bitmap {
        val w = 700
        val h = 990
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(62, 100, 116, 139)
            textSize = 44f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        canvas.save()
        canvas.rotate(-32f, w / 2f, h / 2f)
        var y = -h * 0.25f
        while (y < h * 1.25f) {
            var x = -w * 0.2f
            while (x < w * 1.25f) {
                canvas.drawText(watermarkText, x, y, paint)
                x += 340f
            }
            y += 220f
        }
        canvas.restore()
        return bmp
    }

    /**
     * Reorders, deletes, or extracts specific page indices (0-based) losslessly via PdfBox,
     * preserving selectable text and original PDF vector graphics.
     */
    fun rebuildPdfWithPageOrder(
        sourcePdf: File,
        pageIndices: List<Int>,
        outputPdf: File
    ): Int {
        if (pageIndices.isEmpty() || !sourcePdf.exists()) return 0
        PDDocument.load(sourcePdf).use { srcDoc ->
            PDDocument().use { destDoc ->
                val total = srcDoc.numberOfPages
                var written = 0
                pageIndices.forEach { idx ->
                    if (idx in 0 until total) {
                        destDoc.importPage(srcDoc.getPage(idx))
                        written++
                    }
                }
                if (written > 0) {
                    destDoc.save(outputPdf)
                }
                return written
            }
        }
    }

    /**
     * Merges multiple PDF files losslessly using PDFMergerUtility, preserving all vector/text layers.
     */
    fun mergePdfFiles(sourceFiles: List<File>, outputPdf: File): Int {
        val existing = sourceFiles.filter { it.exists() }
        if (existing.isEmpty()) return 0

        val merger = PDFMergerUtility().apply {
            destinationFileName = outputPdf.absolutePath
            existing.forEach { addSource(it) }
        }
        merger.mergeDocuments(MemoryUsageSetting.setupTempFileOnly())
        return getPdfPageCount(outputPdf)
    }

    private fun shareTempDir(context: Context): File =
        File(context.cacheDir, "share_tmp").apply { if (!exists()) mkdirs() }

    /**
     * Deletes expired temporary shared/exported files under `cacheDir/share_tmp/`.
     * Default TTL (30 minutes) preserves temporary read access for receiving apps while
     * ensuring old share files are reliably removed across sessions and restarts.
     */
    fun cleanupShareCache(context: Context, maxAgeMillis: Long = 30L * 60L * 1000L) {
        val dir = File(context.cacheDir, "share_tmp")
        if (!dir.exists()) return
        val cutoff = System.currentTimeMillis() - maxAgeMillis
        dir.listFiles()?.forEach { file ->
            if (file.name.endsWith(".tmp") || maxAgeMillis == 0L || file.lastModified() < cutoff) {
                runCatching { file.delete() }
            }
        }
    }

    private fun sanitizeFileName(raw: String, maxLen: Int = 40): String =
        raw.replace("..", "_")
            .replace(Regex("[^a-zA-Z0-9\\u0600-\\u06FF _-]"), "_")
            .trim()
            .take(maxLen)
            .ifBlank { "BestScan_Doc" }

    private inline fun <T> withReadablePdf(context: Context, pdfFile: File, block: (File) -> T): T {
        val (readable, isTemp) = DocumentCrypto.prepareReadableFile(context, pdfFile, "pdf")
        return try {
            block(readable)
        } finally {
            if (isTemp) runCatching { readable.delete() }
        }
    }

    /**
     * Saves every page of a PDF to the phone's Gallery (Pictures/BestScan) one page at a time
     * and returns exact succeeded/failed page counts.
     */
    fun exportPdfToGalleryImages(context: Context, pdfFile: File, baseName: String): PageBatchOutcome {
        val cleanName = sanitizeFileName(baseName, 40)
        var saved = 0
        var failed = 0
        var total = 0
        withReadablePdf(context, pdfFile) { readable ->
            forEachRenderedPage(readable, maxWidth = 1400) { idx, pageTotal, bmp ->
                total = pageTotal
                val fileName = "${cleanName}_p${idx + 1}_${java.util.UUID.randomUUID().toString().take(6)}.jpg"
                if (saveBitmapToGallery(context, bmp, fileName)) saved++ else failed++
            }
        }
        return PageBatchOutcome(totalPages = total, succeededCount = saved, failedCount = failed)
    }

    /**
     * Builds one or more Long Image JPEGs into private `cacheDir/share_tmp/` ONLY (`saveToGallery = false`).
     * Never writes to public Gallery; cancelling sharing creates zero public files.
     * Oversized individual pages (e.g., long receipts) are seamlessly tiled into sections so zero pixels are cropped.
     */
    fun exportPdfToLongImages(
        context: Context,
        pdfFile: File,
        baseName: String,
        saveToGallery: Boolean = false
    ): List<File> {
        if (!pdfFile.exists()) return emptyList()
        val targetWidth = 1080
        val dividerHeight = 16
        val maxPartPixels = BitmapBudget.safeSingleBitmapMaxPixels(
            hardCapPixels = BitmapBudget.DEFAULT_LONG_IMAGE_MAX_PIXELS
        )
        val cleanName = sanitizeFileName(baseName, 36)

        val outputFiles = mutableListOf<File>()
        try {
            withReadablePdf(context, pdfFile) { readable ->
                val pageSizes = measureLongImagePageSizes(readable, targetWidth)
                if (pageSizes.isEmpty()) return@withReadablePdf

                val parts = BitmapBudget.planLongImageParts(
                    pageSizes = pageSizes,
                    dividerHeight = dividerHeight,
                    maxPartHeight = BitmapBudget.DEFAULT_LONG_IMAGE_MAX_HEIGHT,
                    maxPartPixels = maxPartPixels
                )

                ParcelFileDescriptor.open(readable, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    PdfRenderer(fd).use { renderer ->
                        parts.forEachIndexed { partIdx, slices ->
                            val partBitmap = renderLongImagePart(renderer, slices, dividerHeight)
                            try {
                                val suffix = if (parts.size > 1) "_part${partIdx + 1}" else ""
                                val uniqueTag = java.util.UUID.randomUUID().toString().take(6)
                                val cacheFile = File(shareTempDir(context), "${cleanName}_long${suffix}_$uniqueTag.jpg")
                                try {
                                    FileOutputStream(cacheFile).use { out ->
                                        if (!partBitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)) {
                                            throw IllegalStateException("Failed to compress long image part")
                                        }
                                    }
                                } catch (e: Exception) {
                                    runCatching { cacheFile.delete() }
                                    throw e
                                }
                                if (saveToGallery) {
                                    saveBitmapToGallery(
                                        context,
                                        partBitmap,
                                        "${cleanName}_Long${suffix}_$uniqueTag.jpg"
                                    )
                                }
                                outputFiles.add(cacheFile)
                            } finally {
                                partBitmap.recycle()
                            }
                        }
                    }
                }
            }
            return outputFiles
        } catch (e: Exception) {
            // Remove incomplete temp files on failure
            outputFiles.forEach { runCatching { it.delete() } }
            throw e
        }
    }

    /**
     * Explicit "Save Long Image to Gallery" action — saves tiled/split long-image parts directly
     * into Pictures/BestScan without creating temporary share cache files.
     */
    fun saveLongImagesToGallery(
        context: Context,
        pdfFile: File,
        baseName: String
    ): PageBatchOutcome {
        if (!pdfFile.exists()) return PageBatchOutcome(0, 0, 0)
        val targetWidth = 1080
        val dividerHeight = 16
        val maxPartPixels = BitmapBudget.safeSingleBitmapMaxPixels(
            hardCapPixels = BitmapBudget.DEFAULT_LONG_IMAGE_MAX_PIXELS
        )
        val cleanName = sanitizeFileName(baseName, 36)

        var saved = 0
        var failed = 0
        var totalParts = 0
        withReadablePdf(context, pdfFile) { readable ->
            val pageSizes = measureLongImagePageSizes(readable, targetWidth)
            if (pageSizes.isEmpty()) return@withReadablePdf

            val parts = BitmapBudget.planLongImageParts(
                pageSizes = pageSizes,
                dividerHeight = dividerHeight,
                maxPartHeight = BitmapBudget.DEFAULT_LONG_IMAGE_MAX_HEIGHT,
                maxPartPixels = maxPartPixels
            )
            totalParts = parts.size

            ParcelFileDescriptor.open(readable, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { renderer ->
                    parts.forEachIndexed { partIdx, slices ->
                        val partBitmap = renderLongImagePart(renderer, slices, dividerHeight)
                        try {
                            val suffix = if (parts.size > 1) "_part${partIdx + 1}" else ""
                            val uniqueTag = java.util.UUID.randomUUID().toString().take(6)
                            val ok = saveBitmapToGallery(
                                context,
                                partBitmap,
                                "${cleanName}_Long${suffix}_$uniqueTag.jpg"
                            )
                            if (ok) saved++ else failed++
                        } finally {
                            partBitmap.recycle()
                        }
                    }
                }
            }
        }
        return PageBatchOutcome(totalPages = totalParts, succeededCount = saved, failedCount = failed)
    }

    private fun measureLongImagePageSizes(readable: File, targetWidth: Int): List<Pair<Int, Int>> {
        val pageSizes = mutableListOf<Pair<Int, Int>>()
        ParcelFileDescriptor.open(readable, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { renderer ->
                for (i in 0 until renderer.pageCount) {
                    renderer.openPage(i).use { page ->
                        val scale = targetWidth.toFloat() / page.width.coerceAtLeast(1)
                        val w = (page.width * scale).toInt().coerceAtLeast(1)
                        val h = (page.height * scale).toInt().coerceAtLeast(1)
                        pageSizes.add(w to h)
                    }
                }
            }
        }
        return pageSizes
    }

    private fun renderLongImagePart(
        renderer: PdfRenderer,
        slices: List<LongImageSlice>,
        dividerHeight: Int
    ): Bitmap {
        val partWidth = slices.maxOf { it.renderedWidthPx }.coerceAtLeast(1)
        var partHeight = 0
        slices.forEachIndexed { idx, slice ->
            if (idx > 0 && slices[idx - 1].pageIndex != slice.pageIndex) {
                partHeight += dividerHeight
            }
            partHeight += slice.sourceHeightPx
        }
        val partBitmap = Bitmap.createBitmap(partWidth, partHeight.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(partBitmap)
            canvas.drawColor(Color.parseColor("#E2E8F0"))
            var currentY = 0
            slices.forEachIndexed { idx, slice ->
                if (idx > 0 && slices[idx - 1].pageIndex != slice.pageIndex) {
                    currentY += dividerHeight
                }
                val sliceBmp = renderPageSlice(renderer, slice)
                try {
                    canvas.drawBitmap(sliceBmp, (partWidth - sliceBmp.width) / 2f, currentY.toFloat(), null)
                    currentY += sliceBmp.height
                } finally {
                    sliceBmp.recycle()
                }
            }
            return partBitmap
        } catch (e: Exception) {
            partBitmap.recycle()
            throw e
        }
    }

    private fun saveBitmapToGallery(context: Context, bitmap: Bitmap, fileName: String): Boolean {
        var insertedUri: Uri? = null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/BestScan")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return false
            insertedUri = uri
            val outStream = context.contentResolver.openOutputStream(uri)
                ?: throw IllegalStateException("Could not open MediaStore stream")
            outStream.use { out ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)) {
                    throw IllegalStateException("Failed to compress JPEG")
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            }
            true
        } catch (_: Exception) {
            insertedUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            false
        }
    }

    /**
     * Copies the PDF directly to the phone's Downloads/BestScan folder for easy File Manager access.
     */
    fun exportPdfToDownloads(context: Context, pdfFile: File, docName: String): Boolean {
        if (!pdfFile.exists()) return false
        val cleanName = sanitizeFileName(docName, 50)
        val fileName = "${cleanName}_${java.util.UUID.randomUUID().toString().take(6)}.pdf"
        var insertedUri: Uri? = null
        return try {
            withReadablePdf(context, pdfFile) { readable ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/BestScan")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: return@withReadablePdf false
                    insertedUri = uri
                    val outStream = context.contentResolver.openOutputStream(uri)
                        ?: throw IllegalStateException("Could not open Downloads stream")
                    outStream.use { out ->
                        FileInputStream(readable).use { input -> input.copyTo(out) }
                    }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    context.contentResolver.update(uri, values, null, null)
                    true
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "BestScan")
                    if (!dir.exists() && !dir.mkdirs()) return@withReadablePdf false
                    val dest = File(dir, fileName)
                    try {
                        readable.copyTo(dest, overwrite = true)
                    } catch (e: Exception) {
                        runCatching { dest.delete() }
                        throw e
                    }
                    true
                }
            }
        } catch (_: Exception) {
            insertedUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            false
        }
    }

    /**
     * Creates a valid Microsoft Word (.docx) OpenXML file offline:
     * - [WordExportMode.PRESERVE_LAYOUT_WITH_IMAGE]: embeds each A4-fitted page image plus
     *   bilingual extracted editable text below, streaming and deleting temp JPEGs safely.
     * - [WordExportMode.TEXT_ONLY]: formatted A4 editable text only with RTL Arabic support.
     */
    fun createWordDocx(
        context: Context,
        docName: String,
        extractedText: String,
        emptyFallback: String = "",
        mode: WordExportMode = WordExportMode.TEXT_ONLY,
        pdfFile: File? = null
    ): File {
        cleanupShareCache(context)
        val cleanName = sanitizeFileName(docName, 36)
        val outFile = File(shareTempDir(context), "${cleanName}_${java.util.UUID.randomUUID().toString().take(6)}.docx")
        var renderedImages: List<EmbeddedPageImage> = emptyList()
        return try {
            if (mode == WordExportMode.PRESERVE_LAYOUT_WITH_IMAGE && pdfFile != null && pdfFile.exists()) {
                val tmpImgDir = File(shareTempDir(context), "docx_img_${java.util.UUID.randomUUID().toString().take(6)}")
                try {
                    renderedImages = renderPdfPagesToTempImages(
                        context = context,
                        pdfFile = pdfFile,
                        targetDir = tmpImgDir,
                        maxWidth = 1400,
                        jpegQuality = 86
                    )
                    WordDocxBuilder.writeDocxWithPageImages(
                        outFile = outFile,
                        pageImages = renderedImages,
                        extractedText = extractedText,
                        emptyFallback = emptyFallback
                    )
                } finally {
                    renderedImages.forEach { runCatching { it.file.delete() } }
                    runCatching { tmpImgDir.deleteRecursively() }
                }
            } else {
                WordDocxBuilder.writeDocx(
                    outFile = outFile,
                    docName = docName,
                    extractedText = extractedText,
                    emptyFallback = emptyFallback,
                    includeTitle = false
                )
            }
        } catch (e: Exception) {
            runCatching { outFile.delete() }
            throw e
        }
    }

    /**
     * Creates a UTF-8 CSV spreadsheet file with formula-injection neutralization
     * (prefixes cells starting with =, +, -, @, tab, or CR with a single quote).
     */
    fun createExcelCsv(context: Context, docName: String, extractedText: String): File {
        val cleanName = sanitizeFileName(docName, 36)
        val outFile = File(shareTempDir(context), "${cleanName}_${java.util.UUID.randomUUID().toString().take(6)}.csv")
        return try {
            outFile.writeText(CsvFormatter.formatLinesAsCsv(extractedText), Charsets.UTF_8)
            outFile
        } catch (e: Exception) {
            runCatching { outFile.delete() }
            throw e
        }
    }

    fun safeStartActivity(context: Context, intent: Intent): Boolean {
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    fun shareFile(context: Context, file: File, mimeType: String, title: String): Boolean {
        if (!file.exists()) return false
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return safeStartActivity(context, Intent.createChooser(shareIntent, title))
    }

    fun shareMultipleFiles(context: Context, files: List<File>, mimeType: String, title: String): Boolean {
        val existing = files.filter { it.exists() }
        if (existing.isEmpty()) return false
        if (existing.size == 1) return shareFile(context, existing.first(), mimeType, title)
        val uris = ArrayList<Uri>(existing.size)
        existing.forEach { file ->
            uris.add(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file))
        }
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = mimeType
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return safeStartActivity(context, Intent.createChooser(intent, title))
    }

    fun sharePdf(context: Context, pdfFile: File, documentName: String): Boolean {
        if (!pdfFile.exists()) return false
        cleanupShareCache(context)
        var createdTempShare: File? = null
        val fileToShare = if (DocumentCrypto.isEncrypted(pdfFile)) {
            val clean = sanitizeFileName(documentName, 36)
            val tmp = File(shareTempDir(context), "${clean}_${java.util.UUID.randomUUID().toString().take(6)}.pdf")
            try {
                withReadablePdf(context, pdfFile) { readable -> readable.copyTo(tmp, overwrite = true) }
                createdTempShare = tmp
                tmp
            } catch (e: Exception) {
                runCatching { tmp.delete() }
                throw e
            }
        } else {
            pdfFile
        }
        val launched = shareFile(context, fileToShare, "application/pdf", "$documentName.pdf")
        if (!launched) {
            createdTempShare?.let { runCatching { it.delete() } }
        }
        return launched
    }

    fun sharePdfAsImages(context: Context, pdfFile: File, documentName: String): Boolean {
        cleanupShareCache(context)
        val cleanName = sanitizeFileName(documentName, 30)
        val uniqueTag = java.util.UUID.randomUUID().toString().take(6)
        val files = mutableListOf<File>()

        try {
            withReadablePdf(context, pdfFile) { readable ->
                forEachRenderedPage(readable, maxWidth = 1200) { idx, _, bmp ->
                    val imgFile = File(shareTempDir(context), "${cleanName}_share_${uniqueTag}_${idx + 1}.jpg")
                    try {
                        FileOutputStream(imgFile).use {
                            if (!bmp.compress(Bitmap.CompressFormat.JPEG, 90, it)) {
                                throw IllegalStateException("Failed to compress share image")
                            }
                        }
                        files.add(imgFile)
                    } catch (e: Exception) {
                        runCatching { imgFile.delete() }
                        throw e
                    }
                }
            }
            val launched = shareMultipleFiles(context, files, "image/jpeg", documentName)
            if (!launched) {
                files.forEach { runCatching { it.delete() } }
            }
            return launched
        } catch (e: Exception) {
            files.forEach { runCatching { it.delete() } }
            throw e
        }
    }

    /**
     * Decrypts/prepares a PDF for Android PrintManager strictly on [Dispatchers.IO]
     * so printing encrypted or large documents never blocks the UI thread.
     */
    suspend fun preparePdfForPrint(context: Context, pdfFile: File): PreparedPrintFile? =
        withContext(Dispatchers.IO) {
            if (!pdfFile.exists()) return@withContext null
            try {
                val (readable, isTemp) = DocumentCrypto.prepareReadableFile(context, pdfFile, "pdf")
                PreparedPrintFile(readable, isTemp)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                null
            }
        }

    /**
     * Starts an Android PrintManager job using an already-prepared file from [preparePdfForPrint].
     * Always deletes the temporary decrypted file in [PrintDocumentAdapter.onFinish] or on error.
     */
    fun startPreparedPrintJob(context: Context, prepared: PreparedPrintFile, jobName: String): Boolean {
        val printManager = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager
        if (printManager == null) {
            if (prepared.isTemp) runCatching { prepared.readablePdf.delete() }
            return false
        }
        val adapter = object : PrintDocumentAdapter() {
            override fun onLayout(
                oldAttributes: PrintAttributes?,
                newAttributes: PrintAttributes?,
                cancellationSignal: CancellationSignal?,
                callback: LayoutResultCallback?,
                extras: Bundle?
            ) {
                if (cancellationSignal?.isCanceled == true) {
                    callback?.onLayoutCancelled()
                    return
                }
                val info = PrintDocumentInfo.Builder("$jobName.pdf")
                    .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                    .setPageCount(PrintDocumentInfo.PAGE_COUNT_UNKNOWN)
                    .build()
                callback?.onLayoutFinished(info, true)
            }

            override fun onWrite(
                pages: Array<out PageRange>?,
                destination: ParcelFileDescriptor?,
                cancellationSignal: CancellationSignal?,
                callback: WriteResultCallback?
            ) {
                val fd = destination?.fileDescriptor
                if (fd == null) {
                    callback?.onWriteFailed("Invalid print destination")
                    return
                }
                try {
                    FileInputStream(prepared.readablePdf).use { input ->
                        FileOutputStream(fd).use { output ->
                            input.copyTo(output)
                        }
                    }
                    callback?.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (e: Exception) {
                    callback?.onWriteFailed(e.message)
                }
            }

            override fun onFinish() {
                if (prepared.isTemp) runCatching { prepared.readablePdf.delete() }
            }
        }
        return try {
            printManager.print("BestScan - $jobName", adapter, PrintAttributes.Builder().build())
            true
        } catch (_: Exception) {
            if (prepared.isTemp) runCatching { prepared.readablePdf.delete() }
            false
        }
    }

    suspend fun printPdfAsync(context: Context, pdfFile: File, jobName: String): Boolean {
        val prepared = preparePdfForPrint(context, pdfFile) ?: return false
        return withContext(Dispatchers.Main) {
            startPreparedPrintJob(context, prepared, jobName)
        }
    }

    fun formatFileSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024f)
        else -> String.format(Locale.US, "%.2f MB", bytes / (1024f * 1024f))
    }

    fun formatDate(timestamp: Long): String {
        return SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.US).format(Date(timestamp))
    }
}
