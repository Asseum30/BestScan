package com.bestscan.app.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.bestscan.app.model.DocumentFolder
import com.bestscan.app.model.ScannedDocument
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
 * Delegates all metadata persistence to MetadataStore (Mutex + atomic write + backup + corruption guard).
 */
class DocumentRepository(private val context: Context) {

    private val docsDir: File
        get() = File(context.filesDir, "documents").apply {
            if (!exists()) mkdirs()
        }

    private val store: MetadataStore by lazy { MetadataStore(docsDir) }

    val hasCorruptedMetadata: Boolean
        get() = store.isMetadataCorrupted || store.isFoldersCorrupted

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    suspend fun loadDocuments(): List<ScannedDocument> = withContext(Dispatchers.IO) {
        when (val res = store.readDocuments()) {
            is StorageReadResult.Success -> res.data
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
            // Do not leave orphaned files when metadata store refuses write due to corruption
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
        val ts = timestamp()
        val tempPdf = File(docsDir, "BestScan_${ts}_raw.pdf")
        val finalPdf = File(docsDir, "BestScan_$ts.pdf")

        val copied = context.contentResolver.openInputStream(sourcePdfUri)?.use { input ->
            FileOutputStream(if (applyTimestamp) tempPdf else finalPdf).use { output ->
                input.copyTo(output)
            }
            true
        } ?: false

        if (!copied) return@withContext null

        val pages = if (applyTimestamp) {
            val count = PdfTools.applyTimestampToPdf(tempPdf, finalPdf)
            tempPdf.delete()
            count
        } else {
            pageCount
        }

        if (!finalPdf.exists()) return@withContext null
        insertDocument("BestScan $ts", finalPdf, pages, scanMode)
    }

    suspend fun saveIdCardDocument(pageImageUris: List<Uri>): ScannedDocument? = withContext(Dispatchers.IO) {
        val ts = timestamp()
        val pdfFile = File(docsDir, "BestScan_ID_$ts.pdf")
        if (!PdfTools.createIdCardPdf(context, pageImageUris, pdfFile)) return@withContext null
        insertDocument("ID Card $ts", pdfFile, 1, "ID 2×1")
    }

    suspend fun importImagesAsDocument(imageUris: List<Uri>): ScannedDocument? = withContext(Dispatchers.IO) {
        val ts = timestamp()
        val pdfFile = File(docsDir, "BestScan_IMG_$ts.pdf")
        val count = PdfTools.createPdfFromImages(context, imageUris, pdfFile)
        if (count == 0) return@withContext null
        insertDocument("Images $ts", pdfFile, count, "IMG→PDF")
    }

    suspend fun importPdfFile(pdfUri: Uri, displayName: String?): ScannedDocument? = withContext(Dispatchers.IO) {
        val ts = timestamp()
        val pdfFile = File(docsDir, "BestScan_IMP_$ts.pdf")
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
        val cleanTitle = displayName?.removeSuffix(".pdf")?.ifBlank { null } ?: "Imported $ts"
        insertDocument(cleanTitle, pdfFile, pageCount, "PDF")
    }

    suspend fun createCollageDocument(imageUris: List<Uri>): ScannedDocument? = withContext(Dispatchers.IO) {
        val ts = timestamp()
        val pdfFile = File(docsDir, "BestScan_Collage_$ts.pdf")
        if (!PdfTools.createCollagePdf(context, imageUris, pdfFile)) return@withContext null
        insertDocument("Collage $ts", pdfFile, 1, "Collage")
    }

    suspend fun appendPagesToDocument(
        doc: ScannedDocument,
        newImageUris: List<Uri>
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        val ts = timestamp()
        val newPdf = File(docsDir, "BestScan_Updated_$ts.pdf")
        val totalPages = PdfTools.appendImagesToPdf(context, File(doc.pdfPath), newImageUris, newPdf)
        if (totalPages == 0 || !newPdf.exists()) return@withContext null

        val thumbFile = doc.thumbnailPath?.let { File(it) } ?: File(docsDir, "thumb_${doc.id}.jpg")
        val hasThumb = PdfTools.generateThumbnail(newPdf, thumbFile)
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
        val ts = timestamp()
        val pdfFile = File(docsDir, "BestScan_Signed_$ts.pdf")
        val count = PdfTools.applySignatureToPdf(File(sourceDoc.pdfPath), signatureBitmap, targetPageIndex, pdfFile)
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
        val ts = timestamp()
        val pdfFile = File(docsDir, "BestScan_WM_$ts.pdf")
        val count = PdfTools.applyWatermarkToPdf(File(sourceDoc.pdfPath), watermarkText, pdfFile)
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
        val ts = timestamp()
        val newPdf = File(docsDir, "BestScan_Pages_$ts.pdf")
        val count = PdfTools.rebuildPdfWithPageOrder(File(sourceDoc.pdfPath), pageIndices, newPdf)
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
        val ts = timestamp()
        val pdfFile = File(docsDir, "BestScan_Merged_$ts.pdf")
        val totalPages = PdfTools.mergePdfFiles(docsToMerge.map { File(it.pdfPath) }, pdfFile)
        if (totalPages == 0) return@withContext null
        insertDocument(
            name = mergedName.ifBlank { "Merged $ts" },
            pdfFile = pdfFile,
            pageCount = totalPages,
            scanMode = "Merged",
            pinHash = LockPolicy.inheritedPinHash(docsToMerge)
        )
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
            val res = store.mutateDocuments { list ->
                list.map { if (it.id == id) it.copy(pinHash = hashed) else it }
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
