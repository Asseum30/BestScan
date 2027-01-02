package com.bestscan.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.math.max
import kotlin.math.min

enum class ScanFilter {
    ORIGINAL,
    MAGIC,
    BLACK_WHITE,
    GRAYSCALE,
    ENHANCE
}

/**
 * Normalized crop rectangle in [0f..1f] coordinates relative to the unrotated source image.
 */
data class NormalizedCropRect(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f
) {
    val isFull: Boolean
        get() = left <= 0.005f && top <= 0.005f && right >= 0.995f && bottom >= 0.995f

    fun clamped(): NormalizedCropRect {
        val minSpan = 0.15f
        val l = left.coerceIn(0f, 1f - minSpan)
        val t = top.coerceIn(0f, 1f - minSpan)
        val r = right.coerceIn(l + minSpan, 1f)
        val b = bottom.coerceIn(t + minSpan, 1f)
        return NormalizedCropRect(l, t, r, b)
    }
}

/**
 * Freehand brush or Smart Erase stroke stored in normalized [0f..1f] page coordinates.
 */
data class DrawStroke(
    val points: List<Pair<Float, Float>>,
    val colorArgb: Int,
    val widthFraction: Float = 0.016f,
    val isEraser: Boolean = false
)

/**
 * Text annotation placed on a page in normalized [0f..1f] coordinates.
 */
data class TextOverlay(
    val text: String,
    val xFraction: Float = 0.5f,
    val yFraction: Float = 0.25f,
    val colorArgb: Int = 0xFF0F172A.toInt(),
    val sizeFraction: Float = 0.040f
)

/**
 * Non-destructive per-page editing state inside the Post-Scan Studio Editor.
 */
data class StudioPageState(
    val id: String = UUID.randomUUID().toString(),
    val sourceFile: File,
    val sourcePageIndex: Int? = null,
    val filter: ScanFilter = ScanFilter.ORIGINAL,
    val rotationDegrees: Int = 0,
    val cropRect: NormalizedCropRect = NormalizedCropRect(),
    val strokes: List<DrawStroke> = emptyList(),
    val textOverlays: List<TextOverlay> = emptyList(),
    val signatureBitmap: Bitmap? = null,
    val signatureFilePath: String? = null,
    val watermarkText: String? = null,
    val pageTitle: String? = null
) {
    val hasVisualEdits: Boolean
        get() = filter != ScanFilter.ORIGINAL ||
            ((rotationDegrees % 360) + 360) % 360 != 0 ||
            !cropRect.isFull ||
            strokes.isNotEmpty() ||
            textOverlays.isNotEmpty() ||
            signatureBitmap != null ||
            !signatureFilePath.isNullOrBlank() ||
            !watermarkText.isNullOrBlank() ||
            !pageTitle.isNullOrBlank()
}

/**
 * Memory-bounded bitmap editing, filter, crop, markup, and studio cache helper.
 */
object ImageEditorUtils {

    fun studioCacheRoot(context: Context): File =
        File(context.cacheDir, "studio_tmp").apply { if (!exists()) mkdirs() }

    fun cleanupStudioCache(context: Context, maxAgeMillis: Long = 0L) {
        val dir = File(context.cacheDir, "studio_tmp")
        if (!dir.exists()) return
        val cutoff = System.currentTimeMillis() - maxAgeMillis
        dir.listFiles()?.forEach { child ->
            if (maxAgeMillis == 0L || child.lastModified() < cutoff) {
                runCatching { child.deleteRecursively() }
            }
        }
    }

    fun createColorMatrix(filter: ScanFilter): ColorMatrix? = when (filter) {
        ScanFilter.ORIGINAL -> null
        ScanFilter.MAGIC -> {
            val contrast = 1.35f
            val brightness = 16f
            val t = (-0.5f * contrast + 0.5f) * 255f + brightness
            ColorMatrix().apply {
                setSaturation(1.15f)
                postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            contrast, 0f, 0f, 0f, t,
                            0f, contrast, 0f, 0f, t,
                            0f, 0f, contrast, 0f, t,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
        }
        ScanFilter.BLACK_WHITE -> {
            val contrast = 2.35f
            val t = (-0.5f * contrast + 0.5f) * 255f + 22f
            ColorMatrix().apply {
                setSaturation(0f)
                postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            contrast, 0f, 0f, 0f, t,
                            0f, contrast, 0f, 0f, t,
                            0f, 0f, contrast, 0f, t,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
        }
        ScanFilter.GRAYSCALE -> {
            val contrast = 1.12f
            val t = (-0.5f * contrast + 0.5f) * 255f + 6f
            ColorMatrix().apply {
                setSaturation(0f)
                postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            contrast, 0f, 0f, 0f, t,
                            0f, contrast, 0f, 0f, t,
                            0f, 0f, contrast, 0f, t,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
        }
        ScanFilter.ENHANCE -> {
            val contrast = 1.22f
            val t = (-0.5f * contrast + 0.5f) * 255f + 8f
            ColorMatrix().apply {
                setSaturation(1.28f)
                postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            contrast, 0f, 0f, 0f, t,
                            0f, contrast, 0f, 0f, t,
                            0f, 0f, contrast, 0f, t,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
        }
    }

    fun isValidImageFile(file: File): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (DocumentCrypto.isEncrypted(file)) {
                val bytes = DocumentCrypto.decryptToBytes(file)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            } else {
                BitmapFactory.decodeFile(file.absolutePath, bounds)
            }
            bounds.outWidth > 0 && bounds.outHeight > 0
        } catch (_: Exception) {
            false
        }
    }

    fun decodeBoundedBitmap(
        file: File,
        maxDimension: Int = 1800,
        maxPixels: Long = BitmapBudget.safeSingleBitmapMaxPixels()
    ): Bitmap? {
        if (!file.exists() || file.length() <= 0L) return null
        return try {
            val encryptedBytes = if (DocumentCrypto.isEncrypted(file)) {
                DocumentCrypto.decryptToBytes(file)
            } else {
                null
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            if (encryptedBytes != null) {
                BitmapFactory.decodeByteArray(encryptedBytes, 0, encryptedBytes.size, bounds)
            } else {
                BitmapFactory.decodeFile(file.absolutePath, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            val (targetW, targetH) = BitmapBudget.computeRenderDimensions(
                pageWidthPt = bounds.outWidth,
                pageHeightPt = bounds.outHeight,
                targetWidth = min(bounds.outWidth, maxDimension),
                maxDimensionPx = maxDimension,
                maxTotalPixels = maxPixels
            )
            var sampleSize = 1
            while (bounds.outWidth / (sampleSize * 2) >= targetW &&
                bounds.outHeight / (sampleSize * 2) >= targetH
            ) {
                sampleSize *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            if (encryptedBytes != null) {
                BitmapFactory.decodeByteArray(encryptedBytes, 0, encryptedBytes.size, opts)
            } else {
                BitmapFactory.decodeFile(file.absolutePath, opts)
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Renders a [StudioPageState] with crop, rotation, filter, and optional markup/annotations
     * into a bounded ARGB_8888 bitmap. Caller owns the returned bitmap.
     */
    fun renderPageBitmap(
        page: StudioPageState,
        maxDimension: Int = 1800,
        includeAnnotations: Boolean = true
    ): Bitmap? {
        val raw = decodeBoundedBitmap(page.sourceFile, maxDimension = maxDimension) ?: return null
        var cropped: Bitmap? = null
        var rotated: Bitmap? = null
        try {
            val crop = page.cropRect.clamped()
            val srcLeft = (crop.left * raw.width).toInt().coerceIn(0, (raw.width - 1).coerceAtLeast(0))
            val srcTop = (crop.top * raw.height).toInt().coerceIn(0, (raw.height - 1).coerceAtLeast(0))
            val srcW = ((crop.right - crop.left) * raw.width).toInt().coerceIn(1, raw.width - srcLeft)
            val srcH = ((crop.bottom - crop.top) * raw.height).toInt().coerceIn(1, raw.height - srcTop)

            val workingBase = if (!crop.isFull && srcW > 0 && srcH > 0) {
                Bitmap.createBitmap(raw, srcLeft, srcTop, srcW, srcH).also { cropped = it }
            } else {
                raw
            }

            val normRot = ((page.rotationDegrees % 360) + 360) % 360
            val oriented = if (normRot != 0) {
                val matrix = Matrix().apply { postRotate(normRot.toFloat()) }
                Bitmap.createBitmap(
                    workingBase,
                    0,
                    0,
                    workingBase.width,
                    workingBase.height,
                    matrix,
                    true
                ).also { rotated = it }
            } else {
                workingBase
            }

            val outW = oriented.width.coerceAtLeast(1)
            val outH = oriented.height.coerceAtLeast(1)
            val output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            canvas.drawColor(Color.WHITE)

            val filterPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            createColorMatrix(page.filter)?.let { cm ->
                filterPaint.colorFilter = ColorMatrixColorFilter(cm)
            }
            canvas.drawBitmap(oriented, 0f, 0f, filterPaint)

            if (includeAnnotations) {
                drawAnnotations(canvas, outW, outH, page)
            }
            return output
        } catch (_: Exception) {
            return null
        } finally {
            if (rotated != null && rotated !== cropped && rotated !== raw) {
                runCatching { rotated?.recycle() }
            }
            if (cropped != null && cropped !== raw) {
                runCatching { cropped?.recycle() }
            }
            runCatching { raw.recycle() }
        }
    }

    private fun drawAnnotations(canvas: Canvas, width: Int, height: Int, page: StudioPageState) {
        val minDim = min(width, height).toFloat().coerceAtLeast(1f)

        // 1. Page Title Header Banner
        page.pageTitle?.trim()?.takeIf { it.isNotEmpty() }?.let { title ->
            val headerH = max(48f, height * 0.065f)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(230, 248, 250, 252)
            }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(255, 203, 213, 225)
                strokeWidth = max(2f, minDim * 0.002f)
            }
            canvas.drawRect(0f, 0f, width.toFloat(), headerH, bgPaint)
            canvas.drawLine(0f, headerH, width.toFloat(), headerH, borderPaint)
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.rgb(15, 23, 42)
                textSize = headerH * 0.48f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val fm = textPaint.fontMetrics
            val baseline = headerH / 2f - (fm.ascent + fm.descent) / 2f
            canvas.drawText(title, width / 2f, baseline, textPaint)
        }

        // 2. Smart Erase & Brush Strokes
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        page.strokes.forEach { stroke ->
            if (stroke.points.isEmpty()) return@forEach
            strokePaint.color = if (stroke.isEraser) Color.WHITE else stroke.colorArgb
            strokePaint.strokeWidth = (stroke.widthFraction * minDim).coerceAtLeast(4f)
            if (stroke.points.size == 1) {
                val (nx, ny) = stroke.points.first()
                val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.FILL
                    color = strokePaint.color
                }
                canvas.drawCircle(nx * width, ny * height, strokePaint.strokeWidth / 2f, dotPaint)
            } else {
                val path = Path()
                stroke.points.forEachIndexed { idx, (nx, ny) ->
                    val px = nx * width
                    val py = ny * height
                    if (idx == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                canvas.drawPath(path, strokePaint)
            }
        }

        // 3. Text Overlays
        page.textOverlays.forEach { overlay ->
            if (overlay.text.isBlank()) return@forEach
            val textSizePx = (overlay.sizeFraction * minDim).coerceAtLeast(18f)
            val txtPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = overlay.colorArgb
                textSize = textSizePx
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            val cx = overlay.xFraction.coerceIn(0.08f, 0.92f) * width
            val cy = overlay.yFraction.coerceIn(0.08f, 0.92f) * height
            val bounds = Rect()
            txtPaint.getTextBounds(overlay.text, 0, overlay.text.length, bounds)
            val padX = textSizePx * 0.4f
            val padY = textSizePx * 0.3f
            val pillRect = RectF(
                cx - bounds.width() / 2f - padX,
                cy - bounds.height() / 2f - padY,
                cx + bounds.width() / 2f + padX,
                cy + bounds.height() / 2f + padY
            )
            val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(215, 255, 255, 255)
            }
            canvas.drawRoundRect(pillRect, 12f, 12f, pillPaint)
            val fm = txtPaint.fontMetrics
            canvas.drawText(overlay.text, cx, cy - (fm.ascent + fm.descent) / 2f, txtPaint)
        }

        // 4. Signature Overlay (bottom-right) — supports both in-memory Bitmap and persisted (possibly encrypted) signatureFilePath
        val inMemorySig = page.signatureBitmap?.takeIf { !it.isRecycled }
        val loadedSig = if (inMemorySig == null && !page.signatureFilePath.isNullOrBlank()) {
            decodeBoundedBitmap(File(page.signatureFilePath), maxDimension = 900)
        } else {
            null
        }
        val sig = inMemorySig ?: loadedSig
        try {
            if (sig != null && !sig.isRecycled) {
                val sigW = width * 0.30f
                val sigH = sigW * (sig.height.toFloat() / sig.width.coerceAtLeast(1))
                val dst = RectF(
                    width - sigW - width * 0.07f,
                    height - sigH - height * 0.06f,
                    width - width * 0.07f,
                    height - height * 0.06f
                )
                canvas.drawBitmap(sig, null, dst, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            }
        } finally {
            if (loadedSig != null && !loadedSig.isRecycled) {
                loadedSig.recycle()
            }
        }

        // 5. Diagonal Translucent Watermark
        page.watermarkText?.trim()?.takeIf { it.isNotEmpty() }?.let { wm ->
            val wmPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(60, 100, 116, 139)
                textSize = (minDim * 0.065f).coerceAtLeast(24f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                textAlign = Paint.Align.CENTER
            }
            canvas.save()
            canvas.rotate(-32f, width / 2f, height / 2f)
            val stepX = max(260f, width * 0.48f)
            val stepY = max(180f, height * 0.24f)
            var y = -height * 0.2f
            while (y < height * 1.2f) {
                var x = -width * 0.2f
                while (x < width * 1.2f) {
                    canvas.drawText(wm, x, y, wmPaint)
                    x += stepX
                }
                y += stepY
            }
            canvas.restore()
        }
    }

    /**
     * Renders EVERY edited page one at a time to JPEG files in [outputDir] and recycles each bitmap immediately.
     * Fails completely and cleans up all rendered outputs if [pages] is empty or ANY page fails to render/write.
     */
    fun renderPagesToJpegs(
        pages: List<StudioPageState>,
        outputDir: File,
        maxDimension: Int = 2000,
        jpegQuality: Int = 90
    ): List<File> {
        if (pages.isEmpty()) {
            throw IllegalArgumentException("Cannot render empty studio document")
        }
        if (!outputDir.exists() && !outputDir.mkdirs()) {
            throw java.io.IOException("Failed to create studio render directory")
        }
        val files = mutableListOf<File>()
        try {
            pages.forEachIndexed { idx, page ->
                if (Thread.currentThread().isInterrupted) {
                    throw InterruptedException("Studio page rendering interrupted")
                }
                val rendered = renderPageBitmap(page, maxDimension = maxDimension, includeAnnotations = true)
                    ?: throw java.io.IOException("Failed to render studio page ${idx + 1}")
                val outFile = File(outputDir, "edited_${idx + 1}_${UUID.randomUUID().toString().take(6)}.jpg")
                try {
                    FileOutputStream(outFile).use { fos ->
                        if (!rendered.compress(Bitmap.CompressFormat.JPEG, jpegQuality, fos)) {
                            throw java.io.IOException("Failed to compress studio page ${idx + 1}")
                        }
                        fos.flush()
                    }
                    if (!outFile.isFile || outFile.length() <= 0L) {
                        throw java.io.IOException("Rendered studio page ${idx + 1} is empty")
                    }
                    files.add(outFile)
                } finally {
                    rendered.recycle()
                }
            }
            if (files.size != pages.size) {
                throw java.io.IOException("Rendered page count mismatch: expected ${pages.size}, got ${files.size}")
            }
            return files
        } catch (t: Throwable) {
            files.forEach { runCatching { it.delete() } }
            throw t
        }
    }
}
