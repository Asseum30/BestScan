package com.bestscan.app.util

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

/**
 * Memory-safe, lazy, single-page PDF renderer for PdfViewerScreen.
 *
 * - Opens PdfRenderer once and serializes single-page access with a Mutex.
 * - Caches only a bounded slice of visible/nearby pages in an LruCache (~16 MB max).
 * - Never manually recycles bitmaps that Compose ImageBitmap may still be drawing,
 *   letting GC reclaim evicted bitmaps safely without "trying to use a recycled bitmap" crashes.
 */
class PdfPageLoader(
    context: android.content.Context,
    private val pdfFile: File
) : Closeable {

    private val mutex = Mutex()
    private var fileDescriptor: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var decryptedTempFile: File? = null

    @Volatile
    private var isClosed: Boolean = false

    val pageCount: Int

    private val maxCacheKb: Int = run {
        val heapKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        (heapKb / 12).coerceIn(8 * 1024, 24 * 1024)
    }

    private val cache = object : LruCache<Int, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: Int, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    init {
        var count = 0
        if (pdfFile.exists()) {
            try {
                val (readable, isTemp) = DocumentCrypto.prepareReadableFile(context, pdfFile, "pdf")
                if (isTemp) decryptedTempFile = readable
                val fd = ParcelFileDescriptor.open(readable, ParcelFileDescriptor.MODE_READ_ONLY)
                val r = PdfRenderer(fd)
                fileDescriptor = fd
                renderer = r
                count = r.pageCount
            } catch (_: Exception) {
                closeQuietly()
            }
        }
        pageCount = count
    }

    suspend fun loadPage(pageIndex: Int, maxWidth: Int = 1100): Bitmap? {
        if (isClosed || pageIndex < 0 || pageIndex >= pageCount) return null
        cache.get(pageIndex)?.let { return it }

        return withContext(Dispatchers.IO) {
            mutex.withLock {
                if (isClosed) return@withLock null
                cache.get(pageIndex)?.let { return@withLock it }
                val activeRenderer = renderer ?: return@withLock null
                if (pageIndex >= activeRenderer.pageCount) return@withLock null

                try {
                    activeRenderer.openPage(pageIndex).use { page ->
                        val scale = maxWidth.toFloat() / page.width.coerceAtLeast(1)
                        val width = (page.width * scale).toInt().coerceAtLeast(1)
                        val height = (page.height * scale).toInt().coerceAtLeast(1)
                        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        Canvas(bitmap).drawColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        cache.put(pageIndex, bitmap)
                        bitmap
                    }
                } catch (_: Throwable) {
                    null
                }
            }
        }
    }

    override fun close() {
        isClosed = true
        cache.evictAll()
        closeQuietly()
    }

    private fun closeQuietly() {
        try {
            renderer?.close()
        } catch (_: Exception) {
        }
        renderer = null
        try {
            fileDescriptor?.close()
        } catch (_: Exception) {
        }
        fileDescriptor = null
        decryptedTempFile?.let { runCatching { it.delete() } }
        decryptedTempFile = null
    }
}
