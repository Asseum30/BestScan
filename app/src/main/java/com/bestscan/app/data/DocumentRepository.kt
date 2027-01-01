package com.bestscan.app.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.bestscan.app.model.DocumentFolder
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.DocumentCrypto
import com.bestscan.app.util.LockPolicy
import com.bestscan.app.util.PdfTools
import com.bestscan.app.util.PinManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Local persistent storage for BestScan documents & folders.
 * - Uses MetadataStore (Mutex + atomic writes + backup + read-failure guard).
 * - Encrypts locked documents and their thumbnails via Android Keystore AES-256-GCM (DocumentCrypto),
 *   including automatic migration of previously locked plaintext documents.
 * - Generates collision-free UUID-suffixed filenames.
 */
class DocumentRepository(private val context: Context) {

    private val docsDir: File
        get() = File(context.filesDir, "documents").apply {
            if (!exists()) mkdirs()
        }

    private val store: MetadataStore by lazy { MetadataStore(docsDir) }

    val hasCorruptedMetadata: Boolean
        get() = store.isMetadataCorrupted || store.isFoldersCorrupted

    private fun uniqueFileStamp(): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val shortUuid = UUID.randomUUID().toString().replace("-", "").take(8)
        return "${ts}_$shortUuid"
    }

    private fun displayStamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun encryptFilesIfLocked(pdfFile: File, thumbFile: File?, isLocked: Boolean) {
        if (!isLocked) return
        DocumentCrypto.encryptFileInPlace(pdfFile)
        if (thumbFile != null && thumbFile.exists()) {
            DocumentCrypto.encryptFileInPlace(thumbFile)
        }
    }

    private fun decryptFiles(pdfFile: File, thumbFile: File?) {
        DocumentCrypto.decryptFileInPlace(pdfFile)
        if (thumbFile != null && thumbFile.exists()) {
            DocumentCrypto.decryptFileInPlace(thumbFile)
        }
    }

    private inline fun <T> withReadablePdf(doc: ScannedDocument, block: (File) -> T): T {
        val (readable, isTemp) = DocumentCrypto.prepareReadableFile(context, File(doc.pdfPath), "pdf")
        return try {
            block(readable)
        } finally {
            if (isTemp) runCatching { readable.delete() }
        }
    }

    suspend fun loadDocuments(): List<ScannedDocument> = withContext(Dispatchers.IO) {
        when (val res = store.readDocuments()) {
            is StorageReadResult.Success -> {
                // Safe migration: encrypt any legacy locked documents & thumbnails that are still plaintext
                res.data.forEach { doc ->
                    if (doc.isLocked) {
                        encryptFilesIfLocked(
                            pdfFile = File(doc.pdfPath),
                            thumbFile = doc.thumbnailPath?.let { File(it) },
                            isLocked = true
                        )
                    }
                }
                res.data
            }
            is StorageReadResult.Corrupted -> emptyList()
        }
    }

    suspend fun loadFolders(): List<DocumentFolder> = withContext(Dispatchers.IO) {
        when (val res = store.readFolders()) {
            is StorageReadResult.Success -> res.data
            is StorageReadResult.Corrupted -> emptyList()
        }
    }

    suspend fun createFolder(name: String): List<DocumentFolder> = withContext(Dispatchers.IO) {
        val folder = DocumentFolder(UUID.randomUUID().toString(), name.trim(), System.currentTimeMillis())
        when (val res = store.mutateFolders { listOf(folder) + it }) {
            is StorageReadResult.Success -> res.data
            is StorageReadResult.Corrupted -> emptyList()
        }
    }

    suspend fun deleteFolder(folderId: String): Pair<List<DocumentFolder>, List<ScannedDocument>> =
        withContext(Dispatchers.IO) {
            val foldersRes = store.mutateFolders { list -> list.filterNot { it.id == folderId } }
            val docsRes = store.mutateDocuments { list ->
                list.map { doc -> if (doc.folderId == folderId) doc.copy(folderId = null) else doc }
            }
            val folders = (foldersRes as? StorageReadResult.Success)?.data ?: emptyList()
            val docs = (docsRes as? StorageReadResult.Success)?.data ?: emptyList()
            folders to docs
        }

    private suspend fun insertDocument(
        name: String,
        pdfFile: File,
        pageCount: Int,
        scanMode: String,
        folderId: String? = null,
        pinHash: String? = null
    ): ScannedDocument? {
        val id = UUID.randomUUID().toString()
        val thumbFile = File(docsDir, "thumb_$id.jpg")
        val hasThumb = PdfTools.generateThumbnail(pdfFile, thumbFile)
        val actualPages = pageCount.takeIf { it > 0 } ?: PdfTools.getPdfPageCount(pdfFile).coerceAtLeast(1)

        if (!pinHash.isNullOrBlank()) {
            encryptFilesIfLocked(pdfFile, if (hasThumb) thumbFile else null, isLocked = true)
        }

        val newDoc = ScannedDocument(
            id = id,
            name = name,
            pdfPath = pdfFile.absolutePath,
            thumbnailPath = if (hasThumb) thumbFile.absolutePath else null,
            pageCount = actualPages,
            createdAt = System.currentTimeMillis(),
            scanMode = scanMode,
            fileSizeBytes = pdfFile.length(),
            folderId = folderId,
            pinHash = pinHash
        )

        val res = store.mutateDocuments { listOf(newDoc) + it }
        return if (res is StorageReadResult.Success) {
            newDoc
        } else {
            pdfFile.delete()
            if (hasThumb) thumbFile.delete()
            null
        }
    }

    suspend fun saveScannedPdf(
        sourcePdfUri: Uri,
        pageCount: Int,
        scanMode: String = "PDF",
        applyTimestamp: Boolean = false
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val label = displayStamp()
        val tempPdf = File(docsDir, "BestScan_${stamp}_raw.pdf")
        val finalPdf = File(docsDir, "BestScan_$stamp.pdf")

        val copied = context.contentResolver.openInputStream(sourcePdfUri)?.use { input ->
            FileOutputStream(if (applyTimestamp) tempPdf else finalPdf).use { output ->
                input.copyTo(output)
            }
            true
        } ?: false

        if (!copied) return@withContext null

        val pages = if (applyTimestamp) {
            val count = try {
                PdfTools.applyTimestampToPdf(tempPdf, finalPdf)
            } finally {
                tempPdf.delete()
            }
            count
        } else {
            pageCount
        }

        if (!finalPdf.exists()) return@withContext null
        insertDocument("BestScan $label", finalPdf, pages, scanMode)
    }

    suspend fun saveIdCardDocument(pageImageUris: List<Uri>): ScannedDocument? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val pdfFile = File(docsDir, "BestScan_ID_$stamp.pdf")
        if (!PdfTools.createIdCardPdf(context, pageImageUris, pdfFile)) return@withContext null
        insertDocument("ID Card ${displayStamp()}", pdfFile, 1, "ID 2×1")
    }

    suspend fun importImagesAsDocument(imageUris: List<Uri>): ScannedDocument? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val pdfFile = File(docsDir, "BestScan_IMG_$stamp.pdf")
        val count = PdfTools.createPdfFromImages(context, imageUris, pdfFile)
        if (count == 0) return@withContext null
        insertDocument("Images ${displayStamp()}", pdfFile, count, "IMG→PDF")
    }

    suspend fun importPdfFile(pdfUri: Uri, displayName: String?): ScannedDocument? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val pdfFile = File(docsDir, "BestScan_IMP_$stamp.pdf")
        val copied = context.contentResolver.openInputStream(pdfUri)?.use { input ->
            FileOutputStream(pdfFile).use { output -> input.copyTo(output) }
            true
        } ?: false
        if (!copied || !pdfFile.exists()) return@withContext null
        val pageCount = PdfTools.getPdfPageCount(pdfFile)
        if (pageCount == 0) {
            pdfFile.delete()
            return@withContext null
        }
        val cleanTitle = displayName?.removeSuffix(".pdf")?.ifBlank { null } ?: "Imported ${displayStamp()}"
        insertDocument(cleanTitle, pdfFile, pageCount, "PDF")
    }

    suspend fun createCollageDocument(imageUris: List<Uri>): ScannedDocument? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val pdfFile = File(docsDir, "BestScan_Collage_$stamp.pdf")
        if (!PdfTools.createCollagePdf(context, imageUris, pdfFile)) return@withContext null
        insertDocument("Collage ${displayStamp()}", pdfFile, 1, "Collage")
    }

    suspend fun appendPagesToDocument(
        doc: ScannedDocument,
        newImageUris: List<Uri>
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val newPdf = File(docsDir, "BestScan_Updated_$stamp.pdf")
        val totalPages = withReadablePdf(doc) { readablePdf ->
            PdfTools.appendImagesToPdf(context, readablePdf, newImageUris, newPdf)
        }
        if (totalPages == 0 || !newPdf.exists()) return@withContext null

        val thumbFile = doc.thumbnailPath?.let { File(it) } ?: File(docsDir, "thumb_${doc.id}.jpg")
        val hasThumb = PdfTools.generateThumbnail(newPdf, thumbFile)
        if (doc.isLocked) {
            encryptFilesIfLocked(newPdf, if (hasThumb) thumbFile else null, isLocked = true)
        }

        val updatedDoc = doc.copy(
            pdfPath = newPdf.absolutePath,
            thumbnailPath = if (hasThumb) thumbFile.absolutePath else null,
            pageCount = totalPages,
            fileSizeBytes = newPdf.length()
        )
        val res = store.mutateDocuments { list -> list.map { if (it.id == doc.id) updatedDoc else it } }
        if (res is StorageReadResult.Success) {
            File(doc.pdfPath).delete()
            updatedDoc
        } else {
            newPdf.delete()
            null
        }
    }

    suspend fun saveSignedDocument(
        sourceDoc: ScannedDocument,
        signatureBitmap: Bitmap,
        targetPageIndex: Int
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val pdfFile = File(docsDir, "BestScan_Signed_$stamp.pdf")
        val count = withReadablePdf(sourceDoc) { readablePdf ->
            PdfTools.applySignatureToPdf(readablePdf, signatureBitmap, targetPageIndex, pdfFile)
        }
        if (count == 0) return@withContext null
        insertDocument(
            name = "${sourceDoc.name} (Signed)",
            pdfFile = pdfFile,
            pageCount = count,
            scanMode = "Signed",
            folderId = sourceDoc.folderId,
            pinHash = LockPolicy.inheritedPinHash(listOf(sourceDoc))
        )
    }

    suspend fun saveWatermarkedDocument(
        sourceDoc: ScannedDocument,
        watermarkText: String
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val pdfFile = File(docsDir, "BestScan_WM_$stamp.pdf")
        val count = withReadablePdf(sourceDoc) { readablePdf ->
            PdfTools.applyWatermarkToPdf(readablePdf, watermarkText, pdfFile)
        }
        if (count == 0) return@withContext null
        insertDocument(
            name = "${sourceDoc.name} (WM)",
            pdfFile = pdfFile,
            pageCount = count,
            scanMode = "Watermark",
            folderId = sourceDoc.folderId,
            pinHash = LockPolicy.inheritedPinHash(listOf(sourceDoc))
        )
    }

    suspend fun saveEditedPagesDocument(
        sourceDoc: ScannedDocument,
        pageIndices: List<Int>,
        asNewCopy: Boolean
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val newPdf = File(docsDir, "BestScan_Pages_$stamp.pdf")
        val count = withReadablePdf(sourceDoc) { readablePdf ->
            PdfTools.rebuildPdfWithPageOrder(readablePdf, pageIndices, newPdf)
        }
        if (count == 0) return@withContext null

        if (asNewCopy) {
            insertDocument(
                name = "${sourceDoc.name} (Extracted)",
                pdfFile = newPdf,
                pageCount = count,
                scanMode = "Extracted",
                folderId = sourceDoc.folderId,
                pinHash = LockPolicy.inheritedPinHash(listOf(sourceDoc))
            )
        } else {
            val thumbFile = sourceDoc.thumbnailPath?.let { File(it) } ?: File(docsDir, "thumb_${sourceDoc.id}.jpg")
            val hasThumb = PdfTools.generateThumbnail(newPdf, thumbFile)
            if (sourceDoc.isLocked) {
                encryptFilesIfLocked(newPdf, if (hasThumb) thumbFile else null, isLocked = true)
            }
            val updated = sourceDoc.copy(
                pdfPath = newPdf.absolutePath,
                thumbnailPath = if (hasThumb) thumbFile.absolutePath else null,
                pageCount = count,
                fileSizeBytes = newPdf.length()
            )
            val res = store.mutateDocuments { list -> list.map { if (it.id == sourceDoc.id) updated else it } }
            if (res is StorageReadResult.Success) {
                File(sourceDoc.pdfPath).delete()
                updated
            } else {
                newPdf.delete()
                null
            }
        }
    }

    suspend fun mergeDocuments(
        docsToMerge: List<ScannedDocument>,
        mergedName: String
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        if (docsToMerge.size < 2) return@withContext null
        val stamp = uniqueFileStamp()
        val pdfFile = File(docsDir, "BestScan_Merged_$stamp.pdf")
        val tempDecrypted = mutableListOf<File>()
        try {
            val readableFiles = docsToMerge.map { doc ->
                val (file, isTemp) = DocumentCrypto.prepareReadableFile(context, File(doc.pdfPath), "pdf")
                if (isTemp) tempDecrypted.add(file)
                file
            }
            val totalPages = PdfTools.mergePdfFiles(readableFiles, pdfFile)
            if (totalPages == 0) return@withContext null
            insertDocument(
                name = mergedName.ifBlank { "Merged ${displayStamp()}" },
                pdfFile = pdfFile,
                pageCount = totalPages,
                scanMode = "Merged",
                pinHash = LockPolicy.inheritedPinHash(docsToMerge)
            )
        } finally {
            tempDecrypted.forEach { runCatching { it.delete() } }
        }
    }

    suspend fun renameDocument(id: String, newName: String): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            val res = store.mutateDocuments { list ->
                list.map { if (it.id == id) it.copy(name = newName.trim()) else it }
            }
            (res as? StorageReadResult.Success)?.data ?: loadDocuments()
        }

    suspend fun moveDocumentsToFolder(ids: Set<String>, folderId: String?): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            val res = store.mutateDocuments { list ->
                list.map { if (ids.contains(it.id)) it.copy(folderId = folderId) else it }
            }
            (res as? StorageReadResult.Success)?.data ?: loadDocuments()
        }

    suspend fun updateDocumentTags(id: String, tags: List<String>): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            val res = store.mutateDocuments { list ->
                list.map { if (it.id == id) it.copy(tags = tags) else it }
            }
            (res as? StorageReadResult.Success)?.data ?: loadDocuments()
        }

    suspend fun updateDocumentPin(id: String, rawPin: String?): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            val hashed = rawPin?.takeIf { it.isNotBlank() }?.let { PinManager.hashPin(it) }
            val currentDocs = loadDocuments()
            val target = currentDocs.find { it.id == id }
            if (target != null) {
                val pdfFile = File(target.pdfPath)
                val thumbFile = target.thumbnailPath?.let { File(it) }
                if (hashed != null) {
                    encryptFilesIfLocked(pdfFile, thumbFile, isLocked = true)
                } else {
                    decryptFiles(pdfFile, thumbFile)
                }
            }
            val res = store.mutateDocuments { list ->
                list.map { doc ->
                    if (doc.id == id) {
                        doc.copy(pinHash = hashed, fileSizeBytes = File(doc.pdfPath).length())
                    } else {
                        doc
                    }
                }
            }
            (res as? StorageReadResult.Success)?.data ?: loadDocuments()
        }

    suspend fun deleteDocuments(ids: Set<String>): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            var toDelete: List<ScannedDocument> = emptyList()
            val res = store.mutateDocuments { list ->
                toDelete = list.filter { ids.contains(it.id) }
                list.filterNot { ids.contains(it.id) }
            }
            if (res is StorageReadResult.Success) {
                toDelete.forEach { target ->
                    File(target.pdfPath).delete()
                    target.thumbnailPath?.let { File(it).delete() }
                }
                res.data
            } else {
                loadDocuments()
            }
        }
}
