package com.bestscan.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.googlecode.tesseract.android.TessBaseAPI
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
 * Dual-engine offline OCR:
 * - Arabic script: Tesseract4Android with bundled `tessdata_fast/ara.traineddata` (100% offline).
 * - Latin script (EN/FR/DE/ES/TR): Google ML Kit Text Recognition (on-device).
 * - AUTO: prioritizes Arabic when preferred (or when app UI is Arabic) and falls back across engines
 *   so bilingual documents (e.g. Arabic + French/English) extract cleanly.
 * Streams and recycles ONE memory-bounded page bitmap at a time and honors coroutine cancellation.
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

    suspend fun extractTextFromPdf(
        context: Context,
        pdfFile: File,
        script: OcrScript = OcrScript.AUTO,
        preferArabic: Boolean = false
    ): String = withContext(Dispatchers.IO) {
        if (!pdfFile.exists()) return@withContext ""
        coroutineContext.ensureActive()

        val useArabicPrimary = script == OcrScript.ARABIC || (script == OcrScript.AUTO && preferArabic)
        val mlKitRecognizer = if (script != OcrScript.ARABIC) {
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        } else {
            null
        }

        var tess: TessBaseAPI? = null
        if (script == OcrScript.ARABIC || script == OcrScript.AUTO) {
            val dataRoot = ensureArabicTessdata(context)
            if (dataRoot != null) {
                val api = TessBaseAPI()
                if (api.init(dataRoot.absolutePath, "ara")) {
                    tess = api
                } else {
                    api.recycle()
                }
            }
        }

        val (readablePdf, isTempPdf) = DocumentCrypto.prepareReadableFile(context, pdfFile, "pdf")
        val resultBuilder = StringBuilder()
        val maxPixels = BitmapBudget.safeSingleBitmapMaxPixels(
            hardCapPixels = BitmapBudget.DEFAULT_OCR_MAX_PIXELS
        )
        try {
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
                                    targetWidth = 1500,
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
                                useArabicPrimary = useArabicPrimary,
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
        } finally {
            mlKitRecognizer?.close()
            tess?.recycle()
            if (isTempPdf) runCatching { readablePdf.delete() }
        }

        resultBuilder.toString().trim()
    }

    private suspend fun recognizePage(
        bitmap: Bitmap,
        script: OcrScript,
        useArabicPrimary: Boolean,
        tess: TessBaseAPI?,
        mlKitRecognizer: com.google.mlkit.vision.text.TextRecognizer?
    ): String {
        suspend fun runLatin(): String {
            val recognizer = mlKitRecognizer ?: return ""
            return try {
                recognizer.process(InputImage.fromBitmap(bitmap, 0)).await().text.trim()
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
                (api.utF8Text ?: "").trim()
            } catch (_: Exception) {
                ""
            }
        }

        return when (script) {
            OcrScript.ARABIC -> runArabic()
            OcrScript.LATIN -> runLatin()
            OcrScript.AUTO -> {
                if (useArabicPrimary) {
                    val ar = runArabic()
                    val latin = runLatin()
                    when {
                        ar.length >= 12 && latin.length >= 12 && !WordDocxBuilder.containsRtlChars(latin) ->
                            "$ar\n\n$latin"
                        ar.length >= latin.length -> ar
                        else -> latin
                    }
                } else {
                    val latin = runLatin()
                    if (latin.length >= 12) latin else runArabic().ifBlank { latin }
                }
            }
        }
    }
}
