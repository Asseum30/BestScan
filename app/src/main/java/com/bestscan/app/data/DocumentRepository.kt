package com.bestscan.app.data

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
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
 * مستودع حفظ وإدارة المستندات محلياً داخل ذاكرة التطبيق (بدون أي سيرفر أو تكلفة).
 */
class DocumentRepository(private val context: Context) {

    private val docsDir: File
        get() = File(context.filesDir, "documents").apply {
            if (!exists()) mkdirs()
        }

    private val metadataFile: File
        get() = File(docsDir, "metadata.json")

    suspend fun loadDocuments(): List<ScannedDocument> = withContext(Dispatchers.IO) {
        if (!metadataFile.exists()) return@withContext emptyList()
        try {
            val content = metadataFile.readText()
            val array = JSONArray(content)
            val result = mutableListOf<ScannedDocument>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val pdfPath = obj.getString("pdfPath")
                if (File(pdfPath).exists()) {
                    result.add(
                        ScannedDocument(
                            id = obj.getString("id"),
                            name = obj.getString("name"),
                            pdfPath = pdfPath,
                            thumbnailPath = obj.optString("thumbnailPath", "").ifEmpty { null },
                            pageCount = obj.optInt("pageCount", 1),
                            createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                            scanMode = obj.optString("scanMode", "مستند"),
                            fileSizeBytes = File(pdfPath).length()
                        )
                    )
                }
            }
            result.sortedByDescending { it.createdAt }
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
            }
            array.put(obj)
        }
        metadataFile.writeText(array.toString())
    }

    suspend fun saveScannedPdf(
        sourcePdfUri: Uri,
        pageCount: Int,
        scanMode: String = "مستند"
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val timestampLabel = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
        val pdfFile = File(docsDir, "BestScan_$timestampLabel.pdf")
        val thumbFile = File(docsDir, "thumb_$id.jpg")

        val copied = context.contentResolver.openInputStream(sourcePdfUri)?.use { input ->
            FileOutputStream(pdfFile).use { output ->
                input.copyTo(output)
            }
            true
        } ?: false

        if (!copied || !pdfFile.exists()) return@withContext null

        val hasThumb = PdfTools.generateThumbnail(pdfFile, thumbFile)
        val actualPages = pageCount.takeIf { it > 0 } ?: PdfTools.getPdfPageCount(pdfFile).coerceAtLeast(1)

        val newDoc = ScannedDocument(
            id = id,
            name = "مستند $timestampLabel",
            pdfPath = pdfFile.absolutePath,
            thumbnailPath = if (hasThumb) thumbFile.absolutePath else null,
            pageCount = actualPages,
            createdAt = now,
            scanMode = scanMode,
            fileSizeBytes = pdfFile.length()
        )

        val existing = loadDocuments().toMutableList()
        existing.add(0, newDoc)
        saveMetadata(existing)
        newDoc
    }

    suspend fun saveIdCardDocument(pageImageUris: List<Uri>): ScannedDocument? = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val timestampLabel = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
        val pdfFile = File(docsDir, "BestScan_ID_$timestampLabel.pdf")
        val thumbFile = File(docsDir, "thumb_$id.jpg")

        val created = PdfTools.createIdCardPdf(context, pageImageUris, pdfFile)
        if (!created || !pdfFile.exists()) return@withContext null

        val hasThumb = PdfTools.generateThumbnail(pdfFile, thumbFile)
        val newDoc = ScannedDocument(
            id = id,
            name = "بطاقة هوية $timestampLabel",
            pdfPath = pdfFile.absolutePath,
            thumbnailPath = if (hasThumb) thumbFile.absolutePath else null,
            pageCount = 1,
            createdAt = now,
            scanMode = "بطاقة هوية 2×1",
            fileSizeBytes = pdfFile.length()
        )

        val existing = loadDocuments().toMutableList()
        existing.add(0, newDoc)
        saveMetadata(existing)
        newDoc
    }

    suspend fun saveSignedDocument(
        sourceDoc: ScannedDocument,
        signatureBitmap: Bitmap,
        targetPageIndex: Int
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val timestampLabel = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
        val pdfFile = File(docsDir, "BestScan_Signed_$timestampLabel.pdf")
        val thumbFile = File(docsDir, "thumb_$id.jpg")

        val pageCount = PdfTools.applySignatureToPdf(
            sourcePdf = File(sourceDoc.pdfPath),
            signatureBitmap = signatureBitmap,
            targetPageIndex = targetPageIndex,
            outputPdf = pdfFile
        )
        if (pageCount == 0 || !pdfFile.exists()) return@withContext null

        val hasThumb = PdfTools.generateThumbnail(pdfFile, thumbFile)
        val newDoc = ScannedDocument(
            id = id,
            name = "${sourceDoc.name} (موقّع)",
            pdfPath = pdfFile.absolutePath,
            thumbnailPath = if (hasThumb) thumbFile.absolutePath else null,
            pageCount = pageCount,
            createdAt = now,
            scanMode = "موقّع إلكترونياً",
            fileSizeBytes = pdfFile.length()
        )

        val existing = loadDocuments().toMutableList()
        existing.add(0, newDoc)
        saveMetadata(existing)
        newDoc
    }

    suspend fun mergeDocuments(
        docsToMerge: List<ScannedDocument>,
        mergedName: String
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        if (docsToMerge.size < 2) return@withContext null
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        val timestampLabel = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(now))
        val pdfFile = File(docsDir, "BestScan_Merged_$timestampLabel.pdf")
        val thumbFile = File(docsDir, "thumb_$id.jpg")

        val totalPages = PdfTools.mergePdfFiles(
            sourceFiles = docsToMerge.map { File(it.pdfPath) },
            outputPdf = pdfFile
        )
        if (totalPages == 0 || !pdfFile.exists()) return@withContext null

        val hasThumb = PdfTools.generateThumbnail(pdfFile, thumbFile)
        val newDoc = ScannedDocument(
            id = id,
            name = mergedName.ifBlank { "مستند مدمج $timestampLabel" },
            pdfPath = pdfFile.absolutePath,
            thumbnailPath = if (hasThumb) thumbFile.absolutePath else null,
            pageCount = totalPages,
            createdAt = now,
            scanMode = "PDF مدمج",
            fileSizeBytes = pdfFile.length()
        )

        val existing = loadDocuments().toMutableList()
        existing.add(0, newDoc)
        saveMetadata(existing)
        newDoc
    }

    suspend fun renameDocument(id: String, newName: String): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            val updated = loadDocuments().map { doc ->
                if (doc.id == id) doc.copy(name = newName.trim()) else doc
            }
            saveMetadata(updated)
            updated
        }

    suspend fun deleteDocument(id: String): List<ScannedDocument> =
        withContext(Dispatchers.IO) {
            val existing = loadDocuments()
            existing.find { it.id == id }?.let { target ->
                File(target.pdfPath).delete()
                target.thumbnailPath?.let { File(it).delete() }
            }
            val updated = existing.filterNot { it.id == id }
            saveMetadata(updated)
            updated
        }
}
