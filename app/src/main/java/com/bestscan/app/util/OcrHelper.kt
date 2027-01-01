package com.bestscan.app.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File

/**
 * On-device OCR via Google ML Kit Text Recognition.
 * Streams and recycles ONE rendered PDF page at a time to prevent OutOfMemoryError on large documents.
 */
object OcrHelper {

    suspend fun extractTextFromPdf(pdfFile: File): String = withContext(Dispatchers.IO) {
        if (!pdfFile.exists()) return@withContext ""

        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val resultBuilder = StringBuilder()

        try {
            ParcelFileDescriptor.open(pdfFile, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { renderer ->
                    val totalPages = renderer.pageCount
                    for (index in 0 until totalPages) {
                        var bitmap: Bitmap? = null
                        try {
                            bitmap = renderer.openPage(index).use { page ->
                                val scale = 1400f / page.width.coerceAtLeast(1)
                                val width = (page.width * scale).toInt().coerceAtLeast(1)
                                val height = (page.height * scale).toInt().coerceAtLeast(1)
                                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bmp ->
                                    Canvas(bmp).drawColor(Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                }
                            }
                            val visionText = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
                            val pageText = visionText.text.trim()
                            if (pageText.isNotEmpty()) {
                                if (totalPages > 1) {
                                    resultBuilder.append("--- ${index + 1} ---\n")
                                }
                                resultBuilder.append(pageText).append("\n\n")
                            }
                        } finally {
                            bitmap?.recycle()
                        }
                    }
                }
            }
        } finally {
            recognizer.close()
        }

        resultBuilder.toString().trim()
    }
}
