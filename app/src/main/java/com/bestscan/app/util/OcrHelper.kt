package com.bestscan.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.googlecode.tesseract.android.TessBaseAPI
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.coroutineContext

enum class OcrScript {
    AUTO,
    ARABIC,
    LATIN
}

/**
 * Dual-engine offline OCR with spatial layout preservation:
 * - Embedded digital PDF text is extracted directly via PdfBox when present.
 * - Scanned/image PDFs run BOTH:
 *   1. Google ML Kit Text Recognition (on-device Latin/French/English/German/Spanish/Turkish)
 *      with bounding-box row grouping via [OcrLayoutFormatter.formatLinesByRow].
 *   2. Tesseract4Android with bundled `tessdata_fast/ara.traineddata` (100% offline Arabic).
 * - In [OcrScript.AUTO], bilingual documents (e.g. Arabic + French bills) always preserve BOTH
 *   scripts regardless of the current app UI language.
 * - Streams and recycles ONE memory-bounded page bitmap at a time and honors coroutine cancellation.
 */
object OcrHelper {

    private fun ensureArabicTessdata(context: Context): File? {
        val tessDir = File(context.filesDir, "tessdata").apply { if (!exists()) mkdirs() }
        val araFile = File(tessDir, "ara.traineddata")
        if (araFile.exists() && araFile.length() > 100_000L) {
            return context.filesDir
        }
        val tmp = File(tessDir, "ara.traineddata.tmp")
        return try {
            context.assets.open("tessdata/ara.traineddata").use { input ->
                FileOutputStream(tmp).use { output -> input.copyTo(output) }
            }
            if (!tmp.renameTo(araFile)) {
                tmp.copyTo(araFile, overwrite = true)
                tmp.delete()
            }
            context.filesDir
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            null
        }
    }

    private fun initArabicTesseract(context: Context): TessBaseAPI? {
        val dataRoot = ensureArabicTessdata(context) ?: return null
        val api = TessBaseAPI()
        return if (api.init(dataRoot.absolutePath, "ara")) {
            api
        } else {
            api.recycle()
            null
        }
    }

    private fun extractEmbeddedPdfText(readablePdf: File): String? {
        return try {
            PDDocument.load(readablePdf).use { doc ->
                if (doc.numberOfPages <= 0) return null
                val stripper = PDFTextStripper().apply {
                    sortByPosition = true
                }
                val raw = stripper.getText(doc).orEmpty()
                val cleaned = OcrLayoutFormatter.cleanOcrNoise(raw)
                val nonWs = cleaned.count { !it.isWhitespace() }
                if (nonWs >= 20) cleaned else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun formatMlKitTextSpatially(visionText: Text): String {
        val positioned = mutableListOf<PositionedLine>()
        for (block in visionText.textBlocks) {
            for (line in block.lines) {
                val box = line.boundingBox ?: continue
                val txt = line.text.trim()
                if (txt.isNotEmpty()) {
                    positioned.add(
                        PositionedLine(
                            text = txt,
                            left = box.left,
                            top = box.top,
                            right = box.right,
                            bottom = box.bottom
                        )
                    )
                }
            }
        }
        return if (positioned.isNotEmpty()) {
            OcrLayoutFormatter.formatLinesByRow(positioned)
        } else {
            OcrLayoutFormatter.cleanOcrNoise(visionText.text)
        }
    }

    suspend fun extractTextFromBitmap(
        context: Context,
        bitmap: Bitmap,
        script: OcrScript = OcrScript.AUTO,
        preferArabic: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        val mlKitRecognizer = if (script != OcrScript.ARABIC) {
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        } else {
            null
        }
        val tess = if (script == OcrScript.ARABIC || script == OcrScript.AUTO) {
            initArabicTesseract(context)
        } else {
            null
        }
        try {
            recognizePage(
                bitmap = bitmap,
                script = script,
                preferArabicOrder = preferArabic,
                tess = tess,
                mlKitRecognizer = mlKitRecognizer
            )
        } finally {
            mlKitRecognizer?.close()
            tess?.recycle()
        }
    }

    suspend fun extractTextFromPdf(
        context: Context,
        pdfFile: File,
        script: OcrScript = OcrScript.AUTO,
        preferArabic: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        if (!pdfFile.exists()) return@withContext ""
        coroutineContext.ensureActive()

        val (readablePdf, isTempPdf) = DocumentCrypto.prepareReadableFile(context, pdfFile, "pdf")
        var mlKitRecognizer: com.google.mlkit.vision.text.TextRecognizer? = null
        var tess: TessBaseAPI? = null

        try {
            // Fast path: if the PDF already contains a real embedded text layer, use it directly.
            if (script == OcrScript.AUTO) {
                val embedded = extractEmbeddedPdfText(readablePdf)
                if (!embedded.isNullOrBlank()) {
                    return@withContext embedded
                }
            }

            if (script != OcrScript.ARABIC) {
                mlKitRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            }
            if (script == OcrScript.ARABIC || script == OcrScript.AUTO) {
                tess = initArabicTesseract(context)
            }

            val resultBuilder = StringBuilder()
            val maxPixels = BitmapBudget.safeSingleBitmapMaxPixels(
                hardCapPixels = BitmapBudget.DEFAULT_OCR_MAX_PIXELS
            )

            ParcelFileDescriptor.open(readablePdf, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                PdfRenderer(fd).use { renderer ->
                    val totalPages = renderer.pageCount
                    for (index in 0 until totalPages) {
                        coroutineContext.ensureActive()
                        var bitmap: Bitmap? = null
                        try {
                            bitmap = renderer.openPage(index).use { page ->
                                val (width, height) = BitmapBudget.computeRenderDimensions(
                                    pageWidthPt = page.width,
                                    pageHeightPt = page.height,
                                    targetWidth = 1800,
                                    maxTotalPixels = maxPixels
                                )
                                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { bmp ->
                                    Canvas(bmp).drawColor(Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                }
                            }

                            val pageText = recognizePage(
                                bitmap = bitmap,
                                script = script,
                                preferArabicOrder = preferArabic,
                                tess = tess,
                                mlKitRecognizer = mlKitRecognizer
                            )
                            if (pageText.isNotEmpty()) {
                                if (totalPages > 1) {
                                    resultBuilder.append("--- ${index + 1} ---\n")
                                }
                                resultBuilder.append(pageText).append("\n\n")
                            }
                        } catch (ce: CancellationException) {
                            throw ce
                        } finally {
                            bitmap?.recycle()
                        }
                    }
                }
            }
            resultBuilder.toString().trim()
        } finally {
            mlKitRecognizer?.close()
            tess?.recycle()
            if (isTempPdf) runCatching { readablePdf.delete() }
        }
    }

    private suspend fun recognizePage(
        bitmap: Bitmap,
        script: OcrScript,
        preferArabicOrder: Boolean,
        tess: TessBaseAPI?,
        mlKitRecognizer: com.google.mlkit.vision.text.TextRecognizer?
    ): String {
        suspend fun runLatin(): String {
            val recognizer = mlKitRecognizer ?: return ""
            return try {
                val visionText = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
                formatMlKitTextSpatially(visionText)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                ""
            }
        }

        fun runArabic(): String {
            val api = tess ?: return ""
            return try {
                api.setImage(bitmap)
                OcrLayoutFormatter.cleanOcrNoise(api.utF8Text ?: "")
            } catch (_: Exception) {
                ""
            }
        }

        return when (script) {
            OcrScript.ARABIC -> runArabic()
            OcrScript.LATIN -> runLatin()
            OcrScript.AUTO -> {
                // Always evaluate both engines on scanned pages so bilingual Arabic+French/English
                // documents never drop Arabic when the UI is in English/French, or drop Latin when in Arabic.
                val latin = runLatin()
                val arabic = runArabic()
                OcrLayoutFormatter.mergeBilingualOcr(
                    arabicRaw = arabic,
                    latinRaw = latin,
                    preferArabicOrder = preferArabicOrder
                )
            }
        }
    }
}
