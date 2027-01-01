package com.bestscan.app.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.bestscan.app.util.DocumentCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

private object ThumbnailCache {
    private val maxKb = ((Runtime.getRuntime().maxMemory() / 1024L).toInt() / 24).coerceIn(4 * 1024, 10 * 1024)
    val cache = object : LruCache<String, Bitmap>(maxKb) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
}

/**
 * Decodes document thumbnail bitmaps asynchronously on Dispatchers.IO with an LruCache,
 * keeping the UI main thread completely jank-free. Never exposes thumbnails of locked documents.
 */
@Composable
fun AsyncDocumentThumbnail(
    thumbnailPath: String?,
    isLocked: Boolean,
    contentDescription: String,
    iconSize: Dp = 28.dp
) {
    if (isLocked) {
        Icon(
            imageVector = Icons.Default.Lock,
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(iconSize)
        )
        return
    }

    var bitmap by remember(thumbnailPath) {
        mutableStateOf(thumbnailPath?.let { ThumbnailCache.cache.get(it) })
    }

    LaunchedEffect(thumbnailPath) {
        if (thumbnailPath == null) {
            bitmap = null
            return@LaunchedEffect
        }
        ThumbnailCache.cache.get(thumbnailPath)?.let {
            bitmap = it
            return@LaunchedEffect
        }
        val decoded = withContext(Dispatchers.IO) {
            val file = File(thumbnailPath)
            if (!file.exists() || DocumentCrypto.isEncrypted(file)) {
                null
            } else {
                runCatching { BitmapFactory.decodeFile(thumbnailPath) }.getOrNull()
            }
        }
        if (decoded != null) {
            ThumbnailCache.cache.put(thumbnailPath, decoded)
        }
        bitmap = decoded
    }

    val loaded = bitmap
    if (loaded != null) {
        Image(
            bitmap = loaded.asImageBitmap(),
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize()
        )
    } else {
        Icon(
            imageVector = Icons.Default.Description,
            contentDescription = contentDescription,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(iconSize)
        )
    }
}
