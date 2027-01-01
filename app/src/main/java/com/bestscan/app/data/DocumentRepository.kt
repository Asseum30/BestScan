package com.bestscan.app.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.bestscan.app.model.DocumentFolder
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.DocumentCrypto
import com.bestscan.app.util.LockPolicy
import com.bestscan.app.util.PdfTools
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
    private val pinCrypto: PinCryptoCoordinator by lazy { PinCryptoCoordinator(store, DocumentCrypto, docsDir) }

    val hasCorruptedMetadata: Boolean
        get() = store.isMetadataCorrupted || store.isFoldersCorrupted

    @Volatile
    var failedMigrationDocIds: Set<String> = emptySet()
        private set

    private fun uniqueFileStamp(): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val shortUuid = UUID.randomUUID().toString().replace("-", "").take(8)
        return "${ts}_$shortUuid"
    }

    private fun displayStamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun encryptFilesIfLocked(pdfFile: File, thumbFile: File?, isLocked: Boolean): Boolean {
        if (!isLocked) return true
        return pinCrypto.encryptFilesAtomically(pdfFile, thumbFile)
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
        pinCrypto.reconcileInterruptedTransactions()
        when (val res = store.readDocuments()) {
            is StorageReadResult.Success -> {
                val report = pinCrypto.migrateLegacyLockedDocuments(res.data)
                failedMigrationDocIds = report.failedDocIds.toSet()
                res.data
            }
            is StorageReadResult.Corrupted,
            is StorageReadResult.WriteFailed -> emptyList()
        }
    }

    suspend fun retryLegacyEncryptionMigration(): LegacyMigrationReport = withContext(Dispatchers.IO) {
        pinCrypto.reconcileInterruptedTransactions()
        when (val res = store.readDocuments()) {
            is StorageReadResult.Success -> {
                val report = pinCrypto.migrateLegacyLockedDocuments(res.data)
                failedMigrationDocIds = report.failedDocIds.toSet()
                report
            }
            is StorageReadResult.Corrupted,
            is StorageReadResult.WriteFailed -> LegacyMigrationReport(failedDocIds = failedMigrationDocIds.toList())
        }
    }

    suspend fun loadFolders(): List<DocumentFolder> = withContext(Dispatchers.IO) {
        when (val res = store.readFolders()) {
            is StorageReadResult.Success -> res.data
            is StorageReadResult.Corrupted,
            is StorageReadResult.WriteFailed -> emptyList()
        }
    }

    suspend fun createFolder(name: String): List<DocumentFolder> = withContext(Dispatchers.IO) {
        val folder = DocumentFolder(UUID.randomUUID().toString(), name.trim(), System.currentTimeMillis())
        when (val res = store.mutateFolders { listOf(folder) + it }) {
            is StorageReadResult.Success -> res.data
            is StorageReadResult.Corrupted,
            is StorageReadResult.WriteFailed -> loadFolders()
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
            val encrypted = encryptFilesIfLocked(pdfFile, if (hasThumb) thumbFile else null, isLocked = true)
            if (!encrypted) {
                pdfFile.delete()
                if (hasThumb) thumbFile.delete()
                return null
            }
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

    data class DocumentBatchResult(
        val document: ScannedDocument,
        val succeededPages: Int,
        val failedPages: Int
    ) {
        val hasPartialFailure: Boolean get() = failedPages > 0
    }

    suspend fun importImagesAsDocument(imageUris: List<Uri>): DocumentBatchResult? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val pdfFile = File(docsDir, "BestScan_IMG_$stamp.pdf")
        val outcome = PdfTools.createPdfFromImages(context, imageUris, pdfFile)
        if (outcome.succeededCount == 0 || !pdfFile.exists()) {
            runCatching { pdfFile.delete() }
            return@withContext null
        }
        val doc = insertDocument("Images ${displayStamp()}", pdfFile, outcome.totalPages, "IMG→PDF")
            ?: return@withContext null
        DocumentBatchResult(doc, outcome.succeededCount, outcome.failedCount)
    }

    suspend fun importPdfFile(pdfUri: Uri, displayName: String?): ScannedDocument? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val pdfFile = File(docsDir, "BestScan_IMP_$stamp.pdf")
        val copied = context.contentResolver.openInputStream(pdfUri)?.use { input ->
            FileOutputStream(pdfFile).use { output -> input.copyTo(output) }
            true
        } ?: false
        if (!copied || !pdfFile.exists()) {
            runCatching { pdfFile.delete() }
            return@withContext null
        }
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
        if (!PdfTools.createCollagePdf(context, imageUris, pdfFile)) {
            runCatching { pdfFile.delete() }
            return@withContext null
        }
        insertDocument("Collage ${displayStamp()}", pdfFile, 1, "Collage")
    }

    suspend fun appendPagesToDocument(
        doc: ScannedDocument,
        newImageUris: List<Uri>
    ): DocumentBatchResult? = withContext(Dispatchers.IO) {
        pinCrypto.withDocumentLock(doc.id) {
            val latestDoc = (store.readDocuments() as? StorageReadResult.Success)
                ?.data?.find { it.id == doc.id } ?: return@withDocumentLock null
            val stamp = uniqueFileStamp()
            val newPdf = File(docsDir, "BestScan_Updated_$stamp.pdf")
            val outcome = withReadablePdf(latestDoc) { readablePdf ->
                PdfTools.appendImagesToPdf(context, readablePdf, newImageUris, newPdf)
            }
            // Never replace the original PDF when zero new pages were appended successfully
            if (outcome.succeededCount == 0 || outcome.totalPages == 0 || !newPdf.exists()) {
                runCatching { newPdf.delete() }
                return@withDocumentLock null
            }

            val newThumbFile = File(docsDir, "thumb_${latestDoc.id}_$stamp.jpg")
            val hasThumb = PdfTools.generateThumbnail(newPdf, newThumbFile)
            if (latestDoc.isLocked) {
                val encrypted = encryptFilesIfLocked(newPdf, if (hasThumb) newThumbFile else null, isLocked = true)
                if (!encrypted) {
                    newPdf.delete()
                    if (hasThumb) newThumbFile.delete()
                    return@withDocumentLock null
                }
            }

            val updatedDoc = latestDoc.copy(
                pdfPath = newPdf.absolutePath,
                thumbnailPath = if (hasThumb) newThumbFile.absolutePath else latestDoc.thumbnailPath,
                pageCount = outcome.totalPages,
                fileSizeBytes = newPdf.length()
            )
            val res = store.mutateDocuments { list -> list.map { if (it.id == latestDoc.id) updatedDoc else it } }
            if (res is StorageReadResult.Success) {
                File(latestDoc.pdfPath).delete()
                if (hasThumb && latestDoc.thumbnailPath != null && latestDoc.thumbnailPath != newThumbFile.absolutePath) {
                    File(latestDoc.thumbnailPath).delete()
                }
                DocumentBatchResult(updatedDoc, outcome.succeededCount, outcome.failedCount)
            } else {
                newPdf.delete()
                if (hasThumb) newThumbFile.delete()
                null
            }
        }
    }

    suspend fun saveSignedDocument(
        sourceDoc: ScannedDocument,
        signatureBitmap: Bitmap,
        targetPageIndex: Int
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        pinCrypto.withDocumentLock(sourceDoc.id) {
            val latestSource = (store.readDocuments() as? StorageReadResult.Success)
                ?.data?.find { it.id == sourceDoc.id } ?: sourceDoc
            val stamp = uniqueFileStamp()
            val pdfFile = File(docsDir, "BestScan_Signed_$stamp.pdf")
            val count = withReadablePdf(latestSource) { readablePdf ->
                PdfTools.applySignatureToPdf(readablePdf, signatureBitmap, targetPageIndex, pdfFile)
            }
            if (count == 0) {
                runCatching { pdfFile.delete() }
                return@withDocumentLock null
            }
            insertDocument(
                name = "${latestSource.name} (Signed)",
                pdfFile = pdfFile,
                pageCount = count,
                scanMode = "Signed",
                folderId = latestSource.folderId,
                pinHash = LockPolicy.inheritedPinHash(listOf(latestSource))
            )
        }
    }

    suspend fun saveWatermarkedDocument(
        sourceDoc: ScannedDocument,
        watermarkText: String
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        pinCrypto.withDocumentLock(sourceDoc.id) {
            val latestSource = (store.readDocuments() as? StorageReadResult.Success)
                ?.data?.find { it.id == sourceDoc.id } ?: sourceDoc
            val stamp = uniqueFileStamp()
            val pdfFile = File(docsDir, "BestScan_WM_$stamp.pdf")
            val count = withReadablePdf(latestSource) { readablePdf ->
                PdfTools.applyWatermarkToPdf(readablePdf, watermarkText, pdfFile)
            }
            if (count == 0) {
                runCatching { pdfFile.delete() }
                return@withDocumentLock null
            }
            insertDocument(
                name = "${latestSource.name} (WM)",
                pdfFile = pdfFile,
                pageCount = count,
                scanMode = "Watermark",
                folderId = latestSource.folderId,
                pinHash = LockPolicy.inheritedPinHash(listOf(latestSource))
            )
        }
    }

    suspend fun saveEditedPagesDocument(
        sourceDoc: ScannedDocument,
        pageIndices: List<Int>,
        asNewCopy: Boolean
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        pinCrypto.withDocumentLock(sourceDoc.id) {
            val latestSource = (store.readDocuments() as? StorageReadResult.Success)
                ?.data?.find { it.id == sourceDoc.id } ?: return@withDocumentLock null
            val stamp = uniqueFileStamp()
            val newPdf = File(docsDir, "BestScan_Pages_$stamp.pdf")
            val count = withReadablePdf(latestSource) { readablePdf ->
                PdfTools.rebuildPdfWithPageOrder(readablePdf, pageIndices, newPdf)
            }
            if (count == 0) {
                runCatching { newPdf.delete() }
                return@withDocumentLock null
            }

            if (asNewCopy) {
                insertDocument(
                    name = "${latestSource.name} (Extracted)",
                    pdfFile = newPdf,
                    pageCount = count,
                    scanMode = "Extracted",
                    folderId = latestSource.folderId,
                    pinHash = LockPolicy.inheritedPinHash(listOf(latestSource))
                )
            } else {
                val newThumbFile = File(docsDir, "thumb_${latestSource.id}_$stamp.jpg")
                val hasThumb = PdfTools.generateThumbnail(newPdf, newThumbFile)
                if (latestSource.isLocked) {
                    val encrypted = encryptFilesIfLocked(newPdf, if (hasThumb) newThumbFile else null, isLocked = true)
                    if (!encrypted) {
                        newPdf.delete()
                        if (hasThumb) newThumbFile.delete()
                        return@withDocumentLock null
                    }
                }
                val updated = latestSource.copy(
                    pdfPath = newPdf.absolutePath,
                    thumbnailPath = if (hasThumb) newThumbFile.absolutePath else latestSource.thumbnailPath,
                    pageCount = count,
                    fileSizeBytes = newPdf.length()
                )
                val res = store.mutateDocuments { list -> list.map { if (it.id == latestSource.id) updated else it } }
                if (res is StorageReadResult.Success) {
                    File(latestSource.pdfPath).delete()
                    if (hasThumb && latestSource.thumbnailPath != null && latestSource.thumbnailPath != newThumbFile.absolutePath) {
                        File(latestSource.thumbnailPath).delete()
                    }
                    updated
                } else {
                    newPdf.delete()
                    if (hasThumb) newThumbFile.delete()
                    null
                }
            }
        }
    }

    suspend fun mergeDocuments(
        docsToMerge: List<ScannedDocument>,
        mergedName: String
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        if (docsToMerge.size < 2) return@withContext null
        pinCrypto.withDocumentLocks(docsToMerge.map { it.id }) {
            val freshById = (store.readDocuments() as? StorageReadResult.Success)
                ?.data?.associateBy { it.id }.orEmpty()
            val latestDocs = docsToMerge.map { freshById[it.id] ?: it }
            val stamp = uniqueFileStamp()
            val pdfFile = File(docsDir, "BestScan_Merged_$stamp.pdf")
            val tempDecrypted = mutableListOf<File>()
            try {
                val readableFiles = latestDocs.map { doc ->
                    val (file, isTemp) = DocumentCrypto.prepareReadableFile(context, File(doc.pdfPath), "pdf")
                    if (isTemp) tempDecrypted.add(file)
                    file
                }
                val totalPages = PdfTools.mergePdfFiles(readableFiles, pdfFile)
                if (totalPages == 0) {
                    runCatching { pdfFile.delete() }
                    return@withDocumentLocks null
                }
                insertDocument(
                    name = mergedName.ifBlank { "Merged ${displayStamp()}" },
                    pdfFile = pdfFile,
                    pageCount = totalPages,
                    scanMode = "Merged",
                    pinHash = LockPolicy.inheritedPinHash(latestDocs)
                )
            } finally {
                tempDecrypted.forEach { runCatching { it.delete() } }
            }
        }
    }

    suspend fun renameDocument(id: String, newName: String): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            pinCrypto.withDocumentLock(id) {
                val res = store.mutateDocuments { list ->
                    list.map { if (it.id == id) it.copy(name = newName.trim()) else it }
                }
                (res as? StorageReadResult.Success)?.data ?: loadDocuments()
            }
        }

    suspend fun moveDocumentsToFolder(ids: Set<String>, folderId: String?): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            pinCrypto.withDocumentLocks(ids) {
                val res = store.mutateDocuments { list ->
                    list.map { if (ids.contains(it.id)) it.copy(folderId = folderId) else it }
                }
                (res as? StorageReadResult.Success)?.data ?: loadDocuments()
            }
        }

    suspend fun updateDocumentTags(id: String, tags: List<String>): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            pinCrypto.withDocumentLock(id) {
                val res = store.mutateDocuments { list ->
                    list.map { if (it.id == id) it.copy(tags = tags) else it }
                }
                (res as? StorageReadResult.Success)?.data ?: loadDocuments()
            }
        }

    suspend fun updateDocumentPin(id: String, rawPin: String?): PinUpdateResult =
        withContext(Dispatchers.IO) {
            pinCrypto.updateDocumentPin(id, rawPin)
        }

    suspend fun deleteDocuments(ids: Set<String>): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            pinCrypto.withDocumentLocks(ids) {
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
                    failedMigrationDocIds = failedMigrationDocIds - ids
                    res.data
                } else {
                    loadDocuments()
                }
            }
        }
}
