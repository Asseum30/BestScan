package com.bestscan.app.util

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

/**
 * أدوات معالجة ملفات PDF مجاناً بالكامل داخل الهاتف بدون أي علامة مائية:
 * - توليد صورة مصغّرة للمستند
 * - عرض صفحات الـ PDF داخل التطبيق
 * - دمج وجهي بطاقة الهوية في صفحة A4 واحدة
 * - إضافة التوقيع الإلكتروني فوق أي صفحة
 * - دمج عدة ملفات PDF في ملف واحد
 * - مشاركة الملف مع أي تطبيق آخر
 */
object PdfTools {

    // أبعاد صفحة A4 بجودة واضحة (150 DPI تقريباً)
    private const val A4_WIDTH = 1240
    private const val A4_HEIGHT = 1754

    /**
     * يحوّل الصفحة الأولى من ملف PDF إلى صورة مصغّرة لعرضها في قائمة المستندات.
     */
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

                        val bitmap = Bitmap.createBitmap(
                            targetWidth,
                            targetHeight,
                            Bitmap.Config.ARGB_8888
                        )
                        val canvas = Canvas(bitmap)
                        canvas.drawColor(Color.WHITE)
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

    /**
     * يحسب عدد صفحات ملف PDF.
     */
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

    /**
     * يقرأ كل صفحات ملف PDF ويحوّلها إلى صور عالية الوضوح للعرض داخل التطبيق أو للـ OCR.
     */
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

    /**
     * ميزة "بطاقة الهوية 2 في 1":
     * تضع الوجه الأمامي والوجه الخلفي للبطاقة بشكل أنيق في صفحة A4 واحدة جاهزة للطباعة.
     */
    fun createIdCardPdf(
        context: Context,
        imageUris: List<Uri>,
        outputPdf: File
    ): Boolean {
        if (imageUris.isEmpty()) return false
        val bitmaps = imageUris.take(2).mapNotNull { uri ->
            context.contentResolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream)
            }
        }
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
            FileOutputStream(outputPdf).use { out ->
                pdfDocument.writeTo(out)
            }
            return true
        } finally {
            pdfDocument.close()
            bitmaps.forEach { it.recycle() }
        }
    }

    /**
     * ميزة "التوقيع الإلكتروني":
     * تضع توقيع المستخدم المرسوم باللمس فوق الصفحة المحددة وتحفظ ملف PDF جديداً نظيفاً.
     */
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
                val pageInfo = PdfDocument.PageInfo.Builder(
                    pageBmp.width,
                    pageBmp.height,
                    index + 1
                ).create()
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

                    val sigRect = RectF(left, top, left + sigWidth, top + sigHeight)
                    canvas.drawBitmap(
                        signatureBitmap,
                        null,
                        sigRect,
                        Paint(Paint.FILTER_BITMAP_FLAG)
                    )
                }

                pdfDocument.finishPage(page)
            }

            FileOutputStream(outputPdf).use { out ->
                pdfDocument.writeTo(out)
            }
            return renderedPages.size
        } finally {
            pdfDocument.close()
            renderedPages.forEach { it.recycle() }
        }
    }

    /**
     * ميزة "دمج ملفات PDF":
     * تدمج عدة مستندات ممسوحة في ملف PDF واحد متكامل بدون علامة مائية.
     */
    fun mergePdfFiles(sourceFiles: List<File>, outputPdf: File): Int {
        val pdfDocument = PdfDocument()
        var totalPages = 0
        try {
            for (file in sourceFiles) {
                if (!file.exists()) continue
                val pages = renderPdfPages(file, maxWidth = A4_WIDTH)
                for (bmp in pages) {
                    totalPages++
                    val pageInfo = PdfDocument.PageInfo.Builder(
                        bmp.width,
                        bmp.height,
                        totalPages
                    ).create()
                    val page = pdfDocument.startPage(pageInfo)
                    page.canvas.drawColor(Color.WHITE)
                    page.canvas.drawBitmap(bmp, 0f, 0f, null)
                    pdfDocument.finishPage(page)
                    bmp.recycle()
                }
            }
            if (totalPages > 0) {
                FileOutputStream(outputPdf).use { out ->
                    pdfDocument.writeTo(out)
                }
            }
            return totalPages
        } finally {
            pdfDocument.close()
        }
    }

    /**
     * مشاركة ملف PDF عبر واتساب أو البريد الإلكتروني أو أي تطبيق آخر.
     */
    fun sharePdf(context: Context, pdfFile: File, documentName: String) {
        if (!pdfFile.exists()) return
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            pdfFile
        )
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "$documentName.pdf")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(shareIntent, "مشاركة المستند PDF"))
    }

    fun formatFileSize(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024f)
            else -> String.format(Locale.US, "%.2f MB", bytes / (1024f * 1024f))
        }
    }

    fun formatDate(timestamp: Long): String {
        val formatter = SimpleDateFormat("yyyy/MM/dd - HH:mm", Locale.US)
        return formatter.format(Date(timestamp))
    }
}
