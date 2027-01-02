package com.bestscan.app.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.LruCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

sealed class PdfLoadState {
    data object Loading : PdfLoadState()
    data class Ready(val pageCount: Int) : PdfLoadState()
    data object Error : PdfLoadState()
}

/**
 * Memory-safe, fully asynchronous, lazy single-page PDF renderer for PdfViewerScreen.
 *
 * - Performs ZERO disk I/O or decryption on the UI thread (constructor is instant; call [open]
 *   from a coroutine to decrypt and open `PdfRenderer` on `Dispatchers.IO`).
 * - Synchronizes `open()`, `loadPage()`, and `close()` under a single `Mutex` so native
 *   `PdfRenderer` resources are never closed while a page render is active and decrypted temp
 *   files are always deleted cleanly with zero leaks.
 * - Bounds rendered page dimensions via [BitmapBudget] and caches nearby pages in an `LruCache`.
 * - Never manually recycles bitmaps that Compose `ImageBitmap` may still be drawing.
 */
class PdfPageLoader(
    context: Context,
    private val pdfFile: File
) : Closeable {

    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var fileDescriptor: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var decryptedTempFile: File? = null

    @Volatile
    private var isClosed: Boolean = false

    private val _state = MutableStateFlow<PdfLoadState>(PdfLoadState.Loading)
    val state: StateFlow<PdfLoadState> = _state.asStateFlow()

    val pageCount: Int
        get() = (_state.value as? PdfLoadState.Ready)?.pageCount ?: 0

    private val maxCacheKb: Int = run {
        val heapKb = (Runtime.getRuntime().maxMemory() / 1024L).toInt()
        (heapKb / 12).coerceIn(8 * 1024, 24 * 1024)
    }

    private val cache = object : LruCache<Int, Bitmap>(maxCacheKb) {
        override fun sizeOf(key: Int, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    /**
     * Opens (and decrypts if needed) the PDF on [Dispatchers.IO]. Safe to call multiple times.
     */
    suspend fun open(): PdfLoadState = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (isClosed) {
                return@withLock PdfLoadState.Error
            }
            val current = _state.value
            if (current is PdfLoadState.Ready) {
                return@withLock current
            }
            if (!pdfFile.exists()) {
                _state.value = PdfLoadState.Error
                return@withLock PdfLoadState.Error
            }

            var tempFile: File? = null
            var fd: ParcelFileDescriptor? = null
            var r: PdfRenderer? = null
            try {
                val (readable, isTemp) = DocumentCrypto.prepareReadableFile(appContext, pdfFile, "pdf")
                if (isTemp) tempFile = readable
                if (isClosed) {
                    tempFile?.let { runCatching { it.delete() } }
                    return@withLock PdfLoadState.Error
                }
                fd = ParcelFileDescriptor.open(readable, ParcelFileDescriptor.MODE_READ_ONLY)
                r = PdfRenderer(fd)
                if (isClosed) {
                    runCatching { r.close() }
                    runCatching { fd.close() }
                    tempFile?.let { runCatching { it.delete() } }
                    return@withLock PdfLoadState.Error
                }
                decryptedTempFile = tempFile
                fileDescriptor = fd
                renderer = r
                val ready = PdfLoadState.Ready(r.pageCount)
                _state.value = ready
                ready
            } catch (ce: CancellationException) {
                runCatching { r?.close() }
                runCatching { fd?.close() }
                tempFile?.let { runCatching { it.delete() } }
                throw ce
            } catch (_: Exception) {
                runCatching { r?.close() }
                runCatching { fd?.close() }
                tempFile?.let { runCatching { it.delete() } }
                _state.value = PdfLoadState.Error
                PdfLoadState.Error
            }
        }
    }

    suspend fun loadPage(pageIndex: Int, maxWidth: Int = 1100): Bitmap? {
        if (isClosed || pageIndex < 0) return null
        cache.get(pageIndex)?.let { return it }

        return withContext(Dispatchers.IO) {
            mutex.withLock {
                if (isClosed) return@withLock null
                cache.get(pageIndex)?.let { return@withLock it }
                val activeRenderer = renderer ?: return@withLock null
                if (pageIndex >= activeRenderer.pageCount) return@withLock null

                try {
                    activeRenderer.openPage(pageIndex).use { page ->
                        val maxPixels = BitmapBudget.safeSingleBitmapMaxPixels(
                            hardCapPixels = BitmapBudget.DEFAULT_VIEWER_MAX_PIXELS
                        )
                        val (width, height) = BitmapBudget.computeRenderDimensions(
                            pageWidthPt = page.width,
                            pageHeightPt = page.height,
                            targetWidth = maxWidth,
                            maxTotalPixels = maxPixels
                        )
                        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                        Canvas(bitmap).drawColor(Color.WHITE)
                        page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        if (isClosed) {
                            bitmap.recycle()
                            return@withLock null
                        }
                        cache.put(pageIndex, bitmap)
                        bitmap
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: OutOfMemoryError) {
                    cache.evictAll()
                    null
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    /**
     * Marks this loader closed immediately and releases native PdfRenderer, FD, and
     * decrypted temporary file safely under [mutex] so active rendering completes cleanly.
     */
    override fun close() {
        if (isClosed) return
        isClosed = true
        cache.evictAll()
        cleanupScope.launch {
            mutex.withLock {
                closeResourcesLocked()
            }
        }
    }

    private fun closeResourcesLocked() {
        runCatching { renderer?.close() }
        renderer = null
        runCatching { fileDescriptor?.close() }
        fileDescriptor = null
        decryptedTempFile?.let { runCatching { it.delete() } }
        decryptedTempFile = null
    }
}
