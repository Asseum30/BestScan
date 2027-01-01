package com.bestscan.app.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.bestscan.app.model.DocumentFolder
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.PdfTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Local persistent storage for BestScan documents & folders (100% private & offline).
 */
class DocumentRepository(private val context: Context) {

    private val docsDir: File
        get() = File(context.filesDir, "documents").apply {
            if (!exists()) mkdirs()
        }

    private val metadataFile: File
        get() = File(docsDir, "metadata.json")

    private val foldersFile: File
        get() = File(docsDir, "folders.json")

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    suspend fun loadDocuments(): List<ScannedDocument> = withContext(Dispatchers.IO) {
        if (!metadataFile.exists()) return@withContext emptyList()
        try {
            val array = JSONArray(metadataFile.readText())
            val result = mutableListOf<ScannedDocument>()
            var migratedLegacyPin = false
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val pdfPath = obj.getString("pdfPath")
                if (File(pdfPath).exists()) {
                    val tagsArray = obj.optJSONArray("tags")
                    val tags = mutableListOf<String>()
                    if (tagsArray != null) {
                        for (t in 0 until tagsArray.length()) {
                            tags.add(tagsArray.getString(t))
                        }
                    }
                    val storedHash = obj.optString("pinHash", "").ifEmpty { null }
                    val legacyPlainPin = obj.optString("pinCode", "").ifEmpty { null }
                    val effectiveHash = when {
                        storedHash != null -> storedHash
                        legacyPlainPin != null -> {
                            migratedLegacyPin = true
                            com.bestscan.app.util.PinManager.migrateIfNeeded(legacyPlainPin)
                        }
                        else -> null
                    }
                    result.add(
                        ScannedDocument(
                            id = obj.getString("id"),
                            name = obj.getString("name"),
                            pdfPath = pdfPath,
                            thumbnailPath = obj.optString("thumbnailPath", "").ifEmpty { null },
                            pageCount = obj.optInt("pageCount", 1),
                            createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                            scanMode = obj.optString("scanMode", "PDF"),
                            fileSizeBytes = File(pdfPath).length(),
                            folderId = obj.optString("folderId", "").ifEmpty { null },
                            tags = tags,
                            pinHash = effectiveHash
                        )
                    )
                }
            }
            val sorted = result.sortedByDescending { it.createdAt }
            if (migratedLegacyPin) {
                saveMetadata(sorted)
            }
            sorted
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun saveMetadata(documents: List<ScannedDocument>) {
        val array = JSONArray()
        documents.forEach { doc ->
            val obj = JSONObject().apply {
                put("id", doc.id)
                put("name", doc.name)
                put("pdfPath", doc.pdfPath)
                put("thumbnailPath", doc.thumbnailPath ?: "")
                put("pageCount", doc.pageCount)
                put("createdAt", doc.createdAt)
                put("scanMode", doc.scanMode)
                put("fileSizeBytes", doc.fileSizeBytes)
                put("folderId", doc.folderId ?: "")
                put("pinHash", doc.pinHash ?: "")
                put("tags", JSONArray(doc.tags))
            }
            array.put(obj)
        }
        metadataFile.writeText(array.toString())
    }

    suspend fun loadFolders(): List<DocumentFolder> = withContext(Dispatchers.IO) {
        if (!foldersFile.exists()) return@withContext emptyList()
        try {
            val array = JSONArray(foldersFile.readText())
            val list = mutableListOf<DocumentFolder>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                list.add(
                    DocumentFolder(
                        id = obj.getString("id"),
                        name = obj.getString("name"),
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
            list.sortedByDescending { it.createdAt }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun saveFolders(folders: List<DocumentFolder>) {
        val array = JSONArray()
        folders.forEach { folder ->
            array.put(
                JSONObject().apply {
                    put("id", folder.id)
                    put("name", folder.name)
                    put("createdAt", folder.createdAt)
                }
            )
        }
        foldersFile.writeText(array.toString())
    }

    suspend fun createFolder(name: String): List<DocumentFolder> = withContext(Dispatchers.IO) {
        val existing = loadFolders().toMutableList()
        existing.add(0, DocumentFolder(UUID.randomUUID().toString(), name.trim(), System.currentTimeMillis()))
        saveFolders(existing)
        existing
    }

    suspend fun deleteFolder(folderId: String): Pair<List<DocumentFolder>, List<ScannedDocument>> =
        withContext(Dispatchers.IO) {
            val updatedFolders = loadFolders().filterNot { it.id == folderId }
            saveFolders(updatedFolders)
            val updatedDocs = loadDocuments().map { doc ->
                if (doc.folderId == folderId) doc.copy(folderId = null) else doc
            }
            saveMetadata(updatedDocs)
            updatedFolders to updatedDocs
        }

    private suspend fun insertDocument(
        name: String,
        pdfFile: File,
        pageCount: Int,
        scanMode: String,
        folderId: String? = null,
        pinHash: String? = null
    ): ScannedDocument {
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

        val existing = loadDocuments().toMutableList()
        existing.add(0, newDoc)
        saveMetadata(existing)
        return newDoc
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

        // Replace old file safely
        File(doc.pdfPath).delete()
        val thumbFile = doc.thumbnailPath?.let { File(it) } ?: File(docsDir, "thumb_${doc.id}.jpg")
        val hasThumb = PdfTools.generateThumbnail(newPdf, thumbFile)

        val updatedDoc = doc.copy(
            pdfPath = newPdf.absolutePath,
            thumbnailPath = if (hasThumb) thumbFile.absolutePath else null,
            pageCount = totalPages,
            fileSizeBytes = newPdf.length()
        )
        val all = loadDocuments().map { if (it.id == doc.id) updatedDoc else it }
        saveMetadata(all)
        updatedDoc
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
            pinHash = com.bestscan.app.util.LockPolicy.inheritedPinHash(listOf(sourceDoc))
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
            pinHash = com.bestscan.app.util.LockPolicy.inheritedPinHash(listOf(sourceDoc))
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
                pinHash = com.bestscan.app.util.LockPolicy.inheritedPinHash(listOf(sourceDoc))
            )
        } else {
            File(sourceDoc.pdfPath).delete()
            val thumbFile = sourceDoc.thumbnailPath?.let { File(it) } ?: File(docsDir, "thumb_${sourceDoc.id}.jpg")
            val hasThumb = PdfTools.generateThumbnail(newPdf, thumbFile)
            val updated = sourceDoc.copy(
                pdfPath = newPdf.absolutePath,
                thumbnailPath = if (hasThumb) thumbFile.absolutePath else null,
                pageCount = count,
                fileSizeBytes = newPdf.length()
            )
            val all = loadDocuments().map { if (it.id == sourceDoc.id) updated else it }
            saveMetadata(all)
            updated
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
            pinHash = com.bestscan.app.util.LockPolicy.inheritedPinHash(docsToMerge)
        )
    }

    suspend fun renameDocument(id: String, newName: String): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            val updated = loadDocuments().map { if (it.id == id) it.copy(name = newName.trim()) else it }
            saveMetadata(updated)
            updated
        }

    suspend fun moveDocumentsToFolder(ids: Set<String>, folderId: String?): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            val updated = loadDocuments().map { if (ids.contains(it.id)) it.copy(folderId = folderId) else it }
            saveMetadata(updated)
            updated
        }

    suspend fun updateDocumentTags(id: String, tags: List<String>): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            val updated = loadDocuments().map { if (it.id == id) it.copy(tags = tags) else it }
            saveMetadata(updated)
            updated
        }

    suspend fun updateDocumentPin(id: String, rawPin: String?): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            val hashed = rawPin?.takeIf { it.isNotBlank() }?.let {
                com.bestscan.app.util.PinManager.hashPin(it)
            }
            val updated = loadDocuments().map { if (it.id == id) it.copy(pinHash = hashed) else it }
            saveMetadata(updated)
            updated
        }

    suspend fun deleteDocuments(ids: Set<String>): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            val existing = loadDocuments()
            existing.filter { ids.contains(it.id) }.forEach { target ->
                File(target.pdfPath).delete()
                target.thumbnailPath?.let { File(it).delete() }
            }
            val updated = existing.filterNot { ids.contains(it.id) }
            saveMetadata(updated)
            updated
        }
}
