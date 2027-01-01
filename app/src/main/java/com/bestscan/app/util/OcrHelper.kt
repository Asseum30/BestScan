package com.bestscan.app.util

import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File

/**
 * استخراج النصوص من صفحات الـ PDF محلياً على الهاتف (On-Device OCR) مجاناً وبدون إنترنت
 * باستخدام Google ML Kit Text Recognition.
 */
object OcrHelper {

    suspend fun extractTextFromPdf(pdfFile: File): String = withContext(Dispatchers.IO) {
        val pages = PdfTools.renderPdfPages(pdfFile, maxWidth = 1400)
        if (pages.isEmpty()) return@withContext ""

        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val resultBuilder = StringBuilder()

        try {
            pages.forEachIndexed { index, bitmap ->
                val image = InputImage.fromBitmap(bitmap, 0)
                val visionText = recognizer.process(image).await()
                val pageText = visionText.text.trim()
                if (pageText.isNotEmpty()) {
                    if (pages.size > 1) {
                        resultBuilder.append("--- صفحة ${index + 1} ---\n")
                    }
                    resultBuilder.append(pageText).append("\n\n")
                }
            }
        } finally {
            recognizer.close()
            pages.forEach { it.recycle() }
        }

        resultBuilder.toString().trim()
    }
}
