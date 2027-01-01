package com.bestscan.app.util

import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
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
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

/**
 * BestScan On-Device PDF & Conversion Engine.
 *
 * - Uses PdfBox-Android to preserve original vector/selectable text pages during merge,
 *   reorder, extract, append, sign, watermark, and timestamp operations.
 * - Uses exact ISO 216 A4 page dimensions (595 x 842 PDF points) while embedding
 *   high-resolution images (up to 2200px) so prints remain sharp.
 * - Streams and recycles one rendered page at a time when raster export (Gallery / OCR / Share JPG) is requested.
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
                            FileOutputStream(outputThumbFile).use { out ->
                                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                            }
                            true
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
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
            val scale = maxWidth.toFloat() / page.width.coerceAtLeast(1)
            val width = (page.width * scale).toInt().coerceAtLeast(1)
            val height = (page.height * scale).toInt().coerceAtLeast(1)
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bmp ->
                Canvas(bmp).drawColor(Color.WHITE)
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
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
    ): Int {
        if (imageUris.isEmpty()) return 0
        var pageCount = 0
        val tsBitmap = if (addTimestamp) createTimestampBitmap(formatDate(System.currentTimeMillis())) else null
        val pdDoc = PDDocument()
        try {
            imageUris.forEach { uri ->
                val bmp = decodeScaledBitmap(context, uri, maxDim = 2200) ?: return@forEach
                try {
                    addImagePageToPdDocument(pdDoc, bmp, tsBitmap)
                    pageCount++
                } finally {
                    bmp.recycle()
                }
            }
            if (pageCount > 0) {
                pdDoc.save(outputPdf)
            }
            return pageCount
        } finally {
            pdDoc.close()
            tsBitmap?.recycle()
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
     */
    fun appendImagesToPdf(
        context: Context,
        existingPdf: File,
        newImageUris: List<Uri>,
        outputPdf: File
    ): Int {
        if (!existingPdf.exists()) return 0
        PDDocument.load(existingPdf).use { pdDoc ->
            newImageUris.forEach { uri ->
                val bmp = decodeScaledBitmap(context, uri, maxDim = 2200) ?: return@forEach
                try {
                    addImagePageToPdDocument(pdDoc, bmp)
                } finally {
                    bmp.recycle()
                }
            }
            val total = pdDoc.numberOfPages
            if (total > 0) {
                pdDoc.save(outputPdf)
            }
            return total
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
     * Deletes stale temporary shared/exported files under `cacheDir/share_tmp/`.
     */
    fun cleanupShareCache(context: Context, maxAgeMillis: Long = 12L * 60L * 60L * 1000L) {
        val dir = File(context.cacheDir, "share_tmp")
        if (!dir.exists()) return
        val cutoff = System.currentTimeMillis() - maxAgeMillis
        dir.listFiles()?.forEach { file ->
            if (maxAgeMillis == 0L || file.lastModified() < cutoff) {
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
     * Saves every page of a PDF to the phone's Gallery (Pictures/BestScan) one page at a time.
     */
    fun exportPdfToGalleryImages(context: Context, pdfFile: File, baseName: String): Int {
        val cleanName = sanitizeFileName(baseName, 40)
        var saved = 0
        withReadablePdf(context, pdfFile) { readable ->
            forEachRenderedPage(readable, maxWidth = 1400) { idx, _, bmp ->
                val fileName = "${cleanName}_p${idx + 1}_${java.util.UUID.randomUUID().toString().take(6)}.jpg"
                if (saveBitmapToGallery(context, bmp, fileName)) saved++
            }
        }
        return saved
    }

    /**
     * Stitches pages vertically into one or more Long Image JPEGs without ever silently dropping pages.
     * If total height exceeds [MAX_LONG_IMAGE_HEIGHT], splits cleanly into sequential parts.
     */
    fun exportPdfToLongImages(
        context: Context,
        pdfFile: File,
        baseName: String,
        saveToGallery: Boolean = true
    ): List<File> {
        if (!pdfFile.exists()) return emptyList()
        val targetWidth = 1080
        val dividerHeight = 16
        val maxPartHeight = 10_000
        val cleanName = sanitizeFileName(baseName, 36)

        return withReadablePdf(context, pdfFile) { readable ->
            // Pass 1: measure dimensions without allocating bitmaps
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
            if (pageSizes.isEmpty()) return@withReadablePdf emptyList()

            // Partition page indices into height-bounded chunks so zero pages are truncated
            val chunks = mutableListOf<List<Int>>()
            var currentChunk = mutableListOf<Int>()
            var currentHeight = 0
            pageSizes.forEachIndexed { idx, (_, h) ->
                val needed = if (currentChunk.isEmpty()) h else h + dividerHeight
                if (currentChunk.isNotEmpty() && currentHeight + needed > maxPartHeight) {
                    chunks.add(currentChunk)
                    currentChunk = mutableListOf(idx)
                    currentHeight = h
                } else {
                    currentChunk.add(idx)
                    currentHeight += needed
                }
            }
            if (currentChunk.isNotEmpty()) chunks.add(currentChunk)

            val outputFiles = mutableListOf<File>()
            ParcelFileDescriptor.open(readable, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { renderer ->
                    chunks.forEachIndexed { partIdx, indices ->
                        val partWidth = indices.maxOf { pageSizes[it].first }
                        val partHeight = indices.sumOf { pageSizes[it].second } +
                            dividerHeight * (indices.size - 1).coerceAtLeast(0)
                        val safePartHeight = partHeight.coerceAtMost(14_000)

                        val partBitmap = Bitmap.createBitmap(partWidth, safePartHeight, Bitmap.Config.ARGB_8888)
                        try {
                            val canvas = Canvas(partBitmap)
                            canvas.drawColor(Color.parseColor("#E2E8F0"))
                            var currentY = 0
                            indices.forEach { pageIndex ->
                                val bmp = renderSinglePage(renderer, pageIndex, targetWidth)
                                try {
                                    if (currentY < safePartHeight) {
                                        canvas.drawBitmap(bmp, (partWidth - bmp.width) / 2f, currentY.toFloat(), null)
                                        currentY += bmp.height + dividerHeight
                                    }
                                } finally {
                                    bmp.recycle()
                                }
                            }
                            val suffix = if (chunks.size > 1) "_part${partIdx + 1}" else ""
                            val uniqueTag = java.util.UUID.randomUUID().toString().take(6)
                            val cacheFile = File(shareTempDir(context), "${cleanName}_long${suffix}_$uniqueTag.jpg")
                            FileOutputStream(cacheFile).use { out ->
                                partBitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
                            }
                            if (saveToGallery) {
                                saveBitmapToGallery(context, partBitmap, "${cleanName}_Long${suffix}_$uniqueTag.jpg")
                            }
                            outputFiles.add(cacheFile)
                        } finally {
                            partBitmap.recycle()
                        }
                    }
                }
            }
            outputFiles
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
                    readable.copyTo(File(dir, fileName), overwrite = true)
                    true
                }
            }
        } catch (_: Exception) {
            insertedUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
            false
        }
    }

    /**
     * Creates a valid Microsoft Word (.docx) OpenXML file offline from extracted OCR text
     * with RTL Arabic paragraph formatting and XML 1.0 control-character sanitization.
     */
    fun createWordDocx(
        context: Context,
        docName: String,
        extractedText: String,
        emptyFallback: String = ""
    ): File {
        val cleanName = sanitizeFileName(docName, 36)
        val outFile = File(shareTempDir(context), "${cleanName}_${java.util.UUID.randomUUID().toString().take(6)}.docx")
        return WordDocxBuilder.writeDocx(outFile, docName, extractedText, emptyFallback)
    }

    /**
     * Creates a UTF-8 CSV spreadsheet file with formula-injection neutralization
     * (prefixes cells starting with =, +, -, @, tab, or CR with a single quote).
     */
    fun createExcelCsv(context: Context, docName: String, extractedText: String): File {
        val cleanName = sanitizeFileName(docName, 36)
        val outFile = File(shareTempDir(context), "${cleanName}_${java.util.UUID.randomUUID().toString().take(6)}.csv")
        outFile.writeText(CsvFormatter.formatLinesAsCsv(extractedText), Charsets.UTF_8)
        return outFile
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
        val fileToShare = if (DocumentCrypto.isEncrypted(pdfFile)) {
            val clean = sanitizeFileName(documentName, 36)
            val tmp = File(shareTempDir(context), "${clean}_${java.util.UUID.randomUUID().toString().take(6)}.pdf")
            withReadablePdf(context, pdfFile) { readable -> readable.copyTo(tmp, overwrite = true) }
            tmp
        } else {
            pdfFile
        }
        return shareFile(context, fileToShare, "application/pdf", "$documentName.pdf")
    }

    fun sharePdfAsImages(context: Context, pdfFile: File, documentName: String): Boolean {
        val cleanName = sanitizeFileName(documentName, 30)
        val uniqueTag = java.util.UUID.randomUUID().toString().take(6)
        val files = mutableListOf<File>()

        withReadablePdf(context, pdfFile) { readable ->
            forEachRenderedPage(readable, maxWidth = 1200) { idx, _, bmp ->
                val imgFile = File(shareTempDir(context), "${cleanName}_share_${uniqueTag}_${idx + 1}.jpg")
                FileOutputStream(imgFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                files.add(imgFile)
            }
        }
        return shareMultipleFiles(context, files, "image/jpeg", documentName)
    }

    fun printPdf(context: Context, pdfFile: File, jobName: String): Boolean {
        if (!pdfFile.exists()) return false
        val printManager = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return false
        val (readablePdf, isTemp) = try {
            DocumentCrypto.prepareReadableFile(context, pdfFile, "pdf")
        } catch (_: Exception) {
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
                    FileInputStream(readablePdf).use { input ->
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
                if (isTemp) runCatching { readablePdf.delete() }
            }
        }
        return try {
            printManager.print("BestScan - $jobName", adapter, PrintAttributes.Builder().build())
            true
        } catch (_: Exception) {
            if (isTemp) runCatching { readablePdf.delete() }
            false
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
