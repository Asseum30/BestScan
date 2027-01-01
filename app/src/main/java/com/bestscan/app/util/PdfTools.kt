package com.bestscan.app.util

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
import android.graphics.pdf.PdfDocument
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
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.min

/**
 * BestScan On-Device PDF & Conversion Engine (100% Free, Offline, Zero Forced Watermark).
 * Supports:
 * - Thumbnails & In-App PDF Page Rendering
 * - ID Card 2-in-1 A4 PDF & Multi-Image Collage
 * - Import Images -> PDF & Append Pages to Existing PDF
 * - Custom Text Watermark, E-Signature & Timestamp Stamp
 * - Merge PDFs, Reorder/Delete Pages & Extract Selected Pages
 * - Export to Gallery Images, Single Long Image, Downloads, Word (.docx) & Excel (.csv)
 * - Smart Share (PDF, JPG Images, Long Image, Word, Excel) via WhatsApp/Messenger/Bluetooth/etc.
 * - Native Android PrintManager Support
 */
object PdfTools {

    private const val A4_WIDTH = 1240
    private const val A4_HEIGHT = 1754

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
                        Canvas(bitmap).drawColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                        FileOutputStream(outputThumbFile).use { out ->
                            bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
                        }
                        bitmap.recycle()
                        true
                    }
                }
            }
        } catch (e: Exception) {
            false
        }
    }

    fun getPdfPageCount(pdfFile: File): Int {
        if (!pdfFile.exists()) return 0
        return try {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { renderer -> renderer.pageCount }
            }
        } catch (e: Exception) {
            0
        }
    }

    fun renderPdfPages(pdfFile: File, maxWidth: Int = 1200): List<Bitmap> {
        val pages = mutableListOf<Bitmap>()
        if (!pdfFile.exists()) return pages

        ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            PdfRenderer(fd).use { renderer ->
                for (index in 0 until renderer.pageCount) {
                    renderer.openPage(index).use { page ->
                        val scale = maxWidth.toFloat() / page.width.coerceAtLeast(1)
                        val width = (page.width * scale).toInt().coerceAtLeast(1)
                        val height = (page.height * scale).toInt().coerceAtLeast(1)
                        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        Canvas(bitmap).drawColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        pages.add(bitmap)
                    }
                }
            }
        }
        return pages
    }

    private fun decodeScaledBitmap(context: Context, uri: Uri, maxDim: Int = 1600): Bitmap? {
        return try {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, boundsOpts)
            }
            var sampleSize = 1
            while (boundsOpts.outWidth / sampleSize > maxDim || boundsOpts.outHeight / sampleSize > maxDim) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            }
        } catch (e: Exception) {
            null
        }
    }

    fun createPdfFromImages(
        context: Context,
        imageUris: List<Uri>,
        outputPdf: File,
        addTimestamp: Boolean = false
    ): Int {
        if (imageUris.isEmpty()) return 0
        val pdfDocument = PdfDocument()
        var pageCount = 0
        val timestampText = formatDate(System.currentTimeMillis())

        try {
            imageUris.forEach { uri ->
                val bmp = decodeScaledBitmap(context, uri) ?: return@forEach
                pageCount++
                val pageInfo = PdfDocument.PageInfo.Builder(A4_WIDTH, A4_HEIGHT, pageCount).create()
                val page = pdfDocument.startPage(pageInfo)
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)

                val margin = 40f
                val availW = A4_WIDTH - margin * 2
                val availH = A4_HEIGHT - margin * 2
                val scale = min(availW / bmp.width, availH / bmp.height)
                val drawW = bmp.width * scale
                val drawH = bmp.height * scale
                val left = (A4_WIDTH - drawW) / 2f
                val top = (A4_HEIGHT - drawH) / 2f

                canvas.drawBitmap(bmp, null, RectF(left, top, left + drawW, top + drawH), Paint(Paint.FILTER_BITMAP_FLAG))

                if (addTimestamp) {
                    drawTimestampOverlay(canvas, A4_WIDTH.toFloat(), A4_HEIGHT.toFloat(), timestampText)
                }

                pdfDocument.finishPage(page)
                bmp.recycle()
            }

            if (pageCount > 0) {
                FileOutputStream(outputPdf).use { pdfDocument.writeTo(it) }
            }
            return pageCount
        } finally {
            pdfDocument.close()
        }
    }

    fun createIdCardPdf(
        context: Context,
        imageUris: List<Uri>,
        outputPdf: File
    ): Boolean {
        if (imageUris.isEmpty()) return false
        val bitmaps = imageUris.take(2).mapNotNull { decodeScaledBitmap(context, it) }
        if (bitmaps.isEmpty()) return false

        val pdfDocument = PdfDocument()
        try {
            val pageInfo = PdfDocument.PageInfo.Builder(A4_WIDTH, A4_HEIGHT, 1).create()
            val page = pdfDocument.startPage(pageInfo)
            val canvas = page.canvas
            canvas.drawColor(Color.WHITE)

            val margin = 90f
            val availableWidth = A4_WIDTH - margin * 2
            val slotHeight = (A4_HEIGHT - margin * 3) / 2f

            val borderPaint = Paint().apply {
                color = Color.LTGRAY
                style = Paint.Style.STROKE
                strokeWidth = 3f
            }

            bitmaps.forEachIndexed { idx, bmp ->
                val top = margin + idx * (slotHeight + margin)
                val scale = min(availableWidth / bmp.width, slotHeight / bmp.height)
                val drawW = bmp.width * scale
                val drawH = bmp.height * scale
                val left = (A4_WIDTH - drawW) / 2f
                val topCentered = top + (slotHeight - drawH) / 2f

                val destRect = RectF(left, topCentered, left + drawW, topCentered + drawH)
                canvas.drawBitmap(bmp, null, destRect, Paint(Paint.FILTER_BITMAP_FLAG))
                canvas.drawRect(destRect, borderPaint)
            }

            pdfDocument.finishPage(page)
            FileOutputStream(outputPdf).use { pdfDocument.writeTo(it) }
            return true
        } finally {
            pdfDocument.close()
            bitmaps.forEach { it.recycle() }
        }
    }

    /**
     * Collage: places 2 to 4 images cleanly in a grid on a single A4 PDF page.
     */
    fun createCollagePdf(
        context: Context,
        imageUris: List<Uri>,
        outputPdf: File
    ): Boolean {
        val bitmaps = imageUris.take(4).mapNotNull { decodeScaledBitmap(context, it, maxDim = 1200) }
        if (bitmaps.isEmpty()) return false

        val pdfDocument = PdfDocument()
        try {
            val pageInfo = PdfDocument.PageInfo.Builder(A4_WIDTH, A4_HEIGHT, 1).create()
            val page = pdfDocument.startPage(pageInfo)
            val canvas = page.canvas
            canvas.drawColor(Color.WHITE)

            val margin = 48f
            val gap = 36f
            val cols = if (bitmaps.size <= 2) 1 else 2
            val rows = if (bitmaps.size == 1) 1 else 2

            val cellW = (A4_WIDTH - margin * 2 - gap * (cols - 1)) / cols
            val cellH = (A4_HEIGHT - margin * 2 - gap * (rows - 1)) / rows

            val borderPaint = Paint().apply {
                color = Color.parseColor("#CBD5E1")
                style = Paint.Style.STROKE
                strokeWidth = 2.5f
            }

            bitmaps.forEachIndexed { idx, bmp ->
                val col = idx % cols
                val row = idx / cols
                val cellLeft = margin + col * (cellW + gap)
                val cellTop = margin + row * (cellH + gap)

                val scale = min(cellW / bmp.width, cellH / bmp.height)
                val drawW = bmp.width * scale
                val drawH = bmp.height * scale
                val left = cellLeft + (cellW - drawW) / 2f
                val top = cellTop + (cellH - drawH) / 2f

                val dest = RectF(left, top, left + drawW, top + drawH)
                canvas.drawBitmap(bmp, null, dest, Paint(Paint.FILTER_BITMAP_FLAG))
                canvas.drawRect(dest, borderPaint)
            }

            pdfDocument.finishPage(page)
            FileOutputStream(outputPdf).use { pdfDocument.writeTo(it) }
            return true
        } finally {
            pdfDocument.close()
            bitmaps.forEach { it.recycle() }
        }
    }

    /**
     * Appends new scanned/gallery pages to the end of an existing PDF document.
     */
    fun appendImagesToPdf(
        context: Context,
        existingPdf: File,
        newImageUris: List<Uri>,
        outputPdf: File
    ): Int {
        val existingPages = renderPdfPages(existingPdf, maxWidth = A4_WIDTH)
        val pdfDocument = PdfDocument()
        var pageNum = 0

        try {
            existingPages.forEach { bmp ->
                pageNum++
                val pageInfo = PdfDocument.PageInfo.Builder(bmp.width, bmp.height, pageNum).create()
                val page = pdfDocument.startPage(pageInfo)
                page.canvas.drawColor(Color.WHITE)
                page.canvas.drawBitmap(bmp, 0f, 0f, null)
                pdfDocument.finishPage(page)
                bmp.recycle()
            }

            newImageUris.forEach { uri ->
                val bmp = decodeScaledBitmap(context, uri) ?: return@forEach
                pageNum++
                val pageInfo = PdfDocument.PageInfo.Builder(A4_WIDTH, A4_HEIGHT, pageNum).create()
                val page = pdfDocument.startPage(pageInfo)
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)

                val margin = 40f
                val scale = min((A4_WIDTH - margin * 2) / bmp.width, (A4_HEIGHT - margin * 2) / bmp.height)
                val drawW = bmp.width * scale
                val drawH = bmp.height * scale
                val left = (A4_WIDTH - drawW) / 2f
                val top = (A4_HEIGHT - drawH) / 2f
                canvas.drawBitmap(bmp, null, RectF(left, top, left + drawW, top + drawH), Paint(Paint.FILTER_BITMAP_FLAG))
                pdfDocument.finishPage(page)
                bmp.recycle()
            }

            if (pageNum > 0) {
                FileOutputStream(outputPdf).use { pdfDocument.writeTo(it) }
            }
            return pageNum
        } finally {
            pdfDocument.close()
        }
    }

    fun applyTimestampToPdf(sourcePdf: File, outputPdf: File): Int {
        val renderedPages = renderPdfPages(sourcePdf, maxWidth = A4_WIDTH)
        if (renderedPages.isEmpty()) return 0
        val timestampText = formatDate(System.currentTimeMillis())

        val pdfDocument = PdfDocument()
        try {
            renderedPages.forEachIndexed { index, pageBmp ->
                val pageInfo = PdfDocument.PageInfo.Builder(pageBmp.width, pageBmp.height, index + 1).create()
                val page = pdfDocument.startPage(pageInfo)
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(pageBmp, 0f, 0f, null)
                drawTimestampOverlay(canvas, pageBmp.width.toFloat(), pageBmp.height.toFloat(), timestampText)
                pdfDocument.finishPage(page)
            }
            FileOutputStream(outputPdf).use { pdfDocument.writeTo(it) }
            return renderedPages.size
        } finally {
            pdfDocument.close()
            renderedPages.forEach { it.recycle() }
        }
    }

    private fun drawTimestampOverlay(canvas: Canvas, width: Float, height: Float, text: String) {
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 32f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val textW = textPaint.measureText(text)
        val padX = 24f
        val padY = 14f
        val rect = RectF(
            width - textW - padX * 2 - 36f,
            height - 64f - padY,
            width - 36f,
            height - 24f
        )
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(175, 15, 23, 42)
        }
        canvas.drawRoundRect(rect, 12f, 12f, bgPaint)
        canvas.drawText(text, rect.left + padX, rect.bottom - 14f, textPaint)
    }

    fun applySignatureToPdf(
        sourcePdf: File,
        signatureBitmap: Bitmap,
        targetPageIndex: Int,
        outputPdf: File
    ): Int {
        val renderedPages = renderPdfPages(sourcePdf, maxWidth = A4_WIDTH)
        if (renderedPages.isEmpty()) return 0

        val pdfDocument = PdfDocument()
        try {
            renderedPages.forEachIndexed { index, pageBmp ->
                val pageInfo = PdfDocument.PageInfo.Builder(pageBmp.width, pageBmp.height, index + 1).create()
                val page = pdfDocument.startPage(pageInfo)
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(pageBmp, 0f, 0f, null)

                if (index == targetPageIndex) {
                    val sigWidth = pageBmp.width * 0.32f
                    val sigScale = sigWidth / signatureBitmap.width.coerceAtLeast(1)
                    val sigHeight = signatureBitmap.height * sigScale
                    val marginX = pageBmp.width * 0.08f
                    val marginY = pageBmp.height * 0.07f
                    val left = pageBmp.width - sigWidth - marginX
                    val top = pageBmp.height - sigHeight - marginY

                    canvas.drawBitmap(
                        signatureBitmap,
                        null,
                        RectF(left, top, left + sigWidth, top + sigHeight),
                        Paint(Paint.FILTER_BITMAP_FLAG)
                    )
                }

                pdfDocument.finishPage(page)
            }
            FileOutputStream(outputPdf).use { pdfDocument.writeTo(it) }
            return renderedPages.size
        } finally {
            pdfDocument.close()
            renderedPages.forEach { it.recycle() }
        }
    }

    /**
     * Adds an optional, user-defined diagonal watermark across all pages (e.g., "OFFICIAL COPY").
     */
    fun applyWatermarkToPdf(
        sourcePdf: File,
        watermarkText: String,
        outputPdf: File
    ): Int {
        val renderedPages = renderPdfPages(sourcePdf, maxWidth = A4_WIDTH)
        if (renderedPages.isEmpty()) return 0

        val pdfDocument = PdfDocument()
        try {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(65, 100, 116, 139)
                textSize = 64f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }

            renderedPages.forEachIndexed { index, pageBmp ->
                val pageInfo = PdfDocument.PageInfo.Builder(pageBmp.width, pageBmp.height, index + 1).create()
                val page = pdfDocument.startPage(pageInfo)
                val canvas = page.canvas
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(pageBmp, 0f, 0f, null)

                canvas.save()
                canvas.rotate(-32f, pageBmp.width / 2f, pageBmp.height / 2f)
                val stepY = 320f
                val stepX = 520f
                var y = -pageBmp.height.toFloat() * 0.3f
                while (y < pageBmp.height * 1.3f) {
                    var x = -pageBmp.width.toFloat() * 0.2f
                    while (x < pageBmp.width * 1.3f) {
                        canvas.drawText(watermarkText, x, y, paint)
                        x += stepX
                    }
                    y += stepY
                }
                canvas.restore()
                pdfDocument.finishPage(page)
            }
            FileOutputStream(outputPdf).use { pdfDocument.writeTo(it) }
            return renderedPages.size
        } finally {
            pdfDocument.close()
            renderedPages.forEach { it.recycle() }
        }
    }

    /**
     * Reorders, deletes, or extracts specific page indices (0-based) into a new PDF.
     */
    fun rebuildPdfWithPageOrder(
        sourcePdf: File,
        pageIndices: List<Int>,
        outputPdf: File
    ): Int {
        if (pageIndices.isEmpty()) return 0
        val allPages = renderPdfPages(sourcePdf, maxWidth = A4_WIDTH)
        if (allPages.isEmpty()) return 0

        val pdfDocument = PdfDocument()
        var written = 0
        try {
            pageIndices.forEach { idx ->
                val bmp = allPages.getOrNull(idx) ?: return@forEach
                written++
                val pageInfo = PdfDocument.PageInfo.Builder(bmp.width, bmp.height, written).create()
                val page = pdfDocument.startPage(pageInfo)
                page.canvas.drawColor(Color.WHITE)
                page.canvas.drawBitmap(bmp, 0f, 0f, null)
                pdfDocument.finishPage(page)
            }
            if (written > 0) {
                FileOutputStream(outputPdf).use { pdfDocument.writeTo(it) }
            }
            return written
        } finally {
            pdfDocument.close()
            allPages.forEach { it.recycle() }
        }
    }

    fun mergePdfFiles(sourceFiles: List<File>, outputPdf: File): Int {
        val pdfDocument = PdfDocument()
        var totalPages = 0
        try {
            for (file in sourceFiles) {
                if (!file.exists()) continue
                val pages = renderPdfPages(file, maxWidth = A4_WIDTH)
                for (bmp in pages) {
                    totalPages++
                    val pageInfo = PdfDocument.PageInfo.Builder(bmp.width, bmp.height, totalPages).create()
                    val page = pdfDocument.startPage(pageInfo)
                    page.canvas.drawColor(Color.WHITE)
                    page.canvas.drawBitmap(bmp, 0f, 0f, null)
                    pdfDocument.finishPage(page)
                    bmp.recycle()
                }
            }
            if (totalPages > 0) {
                FileOutputStream(outputPdf).use { pdfDocument.writeTo(it) }
            }
            return totalPages
        } finally {
            pdfDocument.close()
        }
    }

    /**
     * Saves every page of a PDF to the phone's Gallery (Pictures/BestScan) and returns count saved.
     */
    fun exportPdfToGalleryImages(context: Context, pdfFile: File, baseName: String): Int {
        val pages = renderPdfPages(pdfFile, maxWidth = 1400)
        if (pages.isEmpty()) return 0
        val cleanName = baseName.replace(Regex("[^a-zA-Z0-9\\u0600-\\u06FF _-]"), "_").take(40)
        var saved = 0

        try {
            pages.forEachIndexed { idx, bmp ->
                val fileName = "${cleanName}_p${idx + 1}_${System.currentTimeMillis()}.jpg"
                if (saveBitmapToGallery(context, bmp, fileName)) saved++
            }
            return saved
        } finally {
            pages.forEach { it.recycle() }
        }
    }

    /**
     * Stitches all pages vertically into ONE single Long Image (JPEG), saves it to Gallery & cache.
     */
    fun exportPdfToLongImage(context: Context, pdfFile: File, baseName: String, saveToGallery: Boolean = true): File? {
        val pages = renderPdfPages(pdfFile, maxWidth = 1080)
        if (pages.isEmpty()) return null

        val width = pages.maxOf { it.width }
        val dividerHeight = 16
        val totalHeight = pages.sumOf { it.height } + dividerHeight * (pages.size - 1).coerceAtLeast(0)
        val safeHeight = totalHeight.coerceAtMost(14000)

        val longBitmap = Bitmap.createBitmap(width, safeHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(longBitmap)
        canvas.drawColor(Color.parseColor("#E2E8F0"))

        var currentY = 0
        for (bmp in pages) {
            if (currentY >= safeHeight) break
            canvas.drawBitmap(bmp, ((width - bmp.width) / 2f), currentY.toFloat(), null)
            currentY += bmp.height + dividerHeight
            bmp.recycle()
        }

        val cleanName = baseName.replace(Regex("[^a-zA-Z0-9\\u0600-\\u06FF _-]"), "_").take(40)
        val cacheFile = File(context.cacheDir, "${cleanName}_long.jpg")
        FileOutputStream(cacheFile).use { out ->
            longBitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
        }
        if (saveToGallery) {
            saveBitmapToGallery(context, longBitmap, "${cleanName}_Long_${System.currentTimeMillis()}.jpg")
        }
        longBitmap.recycle()
        return cacheFile
    }

    private fun saveBitmapToGallery(context: Context, bitmap: Bitmap, fileName: String): Boolean {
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
            context.contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Copies the PDF directly to the phone's Downloads/BestScan folder for easy File Manager access.
     */
    fun exportPdfToDownloads(context: Context, pdfFile: File, docName: String): Boolean {
        if (!pdfFile.exists()) return false
        val cleanName = docName.replace(Regex("[^a-zA-Z0-9\\u0600-\\u06FF _-]"), "_").take(50)
        val fileName = "${cleanName}.pdf"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/BestScan")
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return false
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(pdfFile).use { input -> input.copyTo(out) }
                }
                true
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "BestScan")
                if (!dir.exists()) dir.mkdirs()
                pdfFile.copyTo(File(dir, fileName), overwrite = true)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Creates a valid Microsoft Word (.docx) OpenXML file offline from extracted OCR text.
     */
    fun createWordDocx(context: Context, docName: String, extractedText: String): File {
        val cleanName = docName.replace(Regex("[^a-zA-Z0-9\\u0600-\\u06FF _-]"), "_").take(40)
        val outFile = File(context.cacheDir, "${cleanName}.docx")

        fun escapeXml(s: String): String = s
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

        val paragraphsXml = buildString {
            append("<w:p><w:r><w:rPr><w:b/><w:sz w:val=\"32\"/></w:rPr><w:t>${escapeXml(docName)}</w:t></w:r></w:p>")
            val lines = extractedText.ifBlank { "(No OCR text detected in this scanned document)" }.lines()
            lines.forEach { line ->
                append("<w:p><w:r><w:t xml:space=\"preserve\">${escapeXml(line)}</w:t></w:r></w:p>")
            }
        }

        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>"""

        val rels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""

        val documentXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:body>
    $paragraphsXml
    <w:sectPr/>
  </w:body>
</w:document>"""

        ZipOutputStream(FileOutputStream(outFile)).use { zip ->
            fun putText(path: String, text: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            putText("[Content_Types].xml", contentTypes)
            putText("_rels/.rels", rels)
            putText("word/document.xml", documentXml)
        }
        return outFile
    }

    /**
     * Creates a UTF-8 CSV spreadsheet file (opens cleanly in Excel & Google Sheets) from extracted lines.
     */
    fun createExcelCsv(context: Context, docName: String, extractedText: String): File {
        val cleanName = docName.replace(Regex("[^a-zA-Z0-9\\u0600-\\u06FF _-]"), "_").take(40)
        val outFile = File(context.cacheDir, "${cleanName}.csv")
        val sb = StringBuilder()
        // UTF-8 BOM so Excel displays Arabic & European accents properly
        sb.append('\uFEFF')
        sb.append("Line,Content\n")
        extractedText.lines().filter { it.isNotBlank() }.forEachIndexed { idx, line ->
            val escaped = line.replace("\"", "\"\"")
            sb.append("${idx + 1},\"$escaped\"\n")
        }
        outFile.writeText(sb.toString(), Charsets.UTF_8)
        return outFile
    }

    fun shareFile(context: Context, file: File, mimeType: String, title: String) {
        if (!file.exists()) return
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(shareIntent, title))
    }

    fun sharePdf(context: Context, pdfFile: File, documentName: String) {
        shareFile(context, pdfFile, "application/pdf", "$documentName.pdf")
    }

    /**
     * Renders PDF pages to temporary JPEGs and shares them via Messenger, WhatsApp, Bluetooth, etc.
     */
    fun sharePdfAsImages(context: Context, pdfFile: File, documentName: String) {
        val pages = renderPdfPages(pdfFile, maxWidth = 1200)
        if (pages.isEmpty()) return
        val cleanName = documentName.replace(Regex("[^a-zA-Z0-9\\u0600-\\u06FF _-]"), "_").take(30)
        val uris = ArrayList<Uri>()

        try {
            pages.forEachIndexed { idx, bmp ->
                val imgFile = File(context.cacheDir, "${cleanName}_share_${idx + 1}.jpg")
                FileOutputStream(imgFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                uris.add(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", imgFile))
            }
        } finally {
            pages.forEach { it.recycle() }
        }

        if (uris.size == 1) {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "image/jpeg"
                putExtra(Intent.EXTRA_STREAM, uris.first())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, documentName))
        } else if (uris.size > 1) {
            val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "image/jpeg"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, documentName))
        }
    }

    /**
     * Native Android PrintManager integration (works with Wi-Fi / Bluetooth / Mopria printers).
     */
    fun printPdf(context: Context, pdfFile: File, jobName: String) {
        if (!pdfFile.exists()) return
        val printManager = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return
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
                try {
                    FileInputStream(pdfFile).use { input ->
                        FileOutputStream(destination?.fileDescriptor).use { output ->
                            input.copyTo(output)
                        }
                    }
                    callback?.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (e: Exception) {
                    callback?.onWriteFailed(e.message)
                }
            }
        }
        printManager.print("BestScan - $jobName", adapter, PrintAttributes.Builder().build())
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
