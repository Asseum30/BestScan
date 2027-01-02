package com.bestscan.app.domain

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.bestscan.app.data.DocumentRepository
import com.bestscan.app.data.MetadataStore
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.OcrHelper
import com.bestscan.app.util.PageBatchOutcome
import com.bestscan.app.util.PdfTools
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

enum class OperationErrorKind {
    CORRUPT_OR_ENCRYPTED_PDF,
    NO_APP_TO_HANDLE,
    METADATA_CORRUPTED,
    LOW_STORAGE,
    CRYPTO_UNAVAILABLE,
    PROTECTION_RECOVERY_REQUIRED,
    GENERIC
}

sealed class OperationResult<out T> {
    data class Success<T>(val value: T) : OperationResult<T>()
    data class Failure(val kind: OperationErrorKind) : OperationResult<Nothing>()
}

/**
 * Use cases encapsulating PDF, OCR, import, export, and repository workflows:
 * - Strictly propagates Kotlin [CancellationException] without swallowing it.
 * - Avoids catching broad [Throwable] (only catches [Exception] / [OutOfMemoryError]).
 * - Differentiates low-storage errors from corrupted/encrypted PDFs.
 * - Separates private Long Image sharing (`saveToGallery = false`) from explicit Gallery saves.
 */
class DocumentUseCases(
    private val context: Context,
    val repository: DocumentRepository
) {
    internal fun classifyError(e: Exception): OperationErrorKind = when {
        MetadataStore.isLowStorageError(e) -> OperationErrorKind.LOW_STORAGE
        e is InvalidPasswordException -> OperationErrorKind.CORRUPT_OR_ENCRYPTED_PDF
        e is SecurityException -> OperationErrorKind.CORRUPT_OR_ENCRYPTED_PDF
        e is IOException && isCorruptPdfMessage(e.message) -> OperationErrorKind.CORRUPT_OR_ENCRYPTED_PDF
        else -> {
            if (isCorruptPdfMessage(e.message)) {
                OperationErrorKind.CORRUPT_OR_ENCRYPTED_PDF
            } else {
                OperationErrorKind.GENERIC
            }
        }
    }

    private fun isCorruptPdfMessage(raw: String?): Boolean {
        val msg = raw?.lowercase().orEmpty()
        return msg.contains("password") ||
            msg.contains("corrupt") ||
            msg.contains("missing root object") ||
            msg.contains("header doesn't contain versioninfo") ||
            msg.contains("cannot create renderer") ||
            msg.contains("invalid pdf")
    }

    suspend fun saveScannedDocument(
        pdfUri: Uri,
        pageCount: Int,
        scanMode: String,
        applyTimestamp: Boolean
    ): OperationResult<ScannedDocument> = runSafely {
        repository.saveScannedPdf(pdfUri, pageCount, scanMode, applyTimestamp)
            ?: throw IOException("Save returned null")
    }

    suspend fun saveIdCard(pageUris: List<Uri>): OperationResult<ScannedDocument> = runSafely {
        repository.saveIdCardDocument(pageUris) ?: throw IOException("ID card save failed")
    }

    suspend fun importImages(imageUris: List<Uri>): OperationResult<DocumentRepository.DocumentBatchResult> = runSafely {
        repository.importImagesAsDocument(imageUris) ?: throw IOException("Import images failed")
    }

    suspend fun importPdf(pdfUri: Uri, displayName: String?): OperationResult<ScannedDocument> = runSafely {
        repository.importPdfFile(pdfUri, displayName)
            ?: return OperationResult.Failure(OperationErrorKind.CORRUPT_OR_ENCRYPTED_PDF)
    }

    suspend fun createCollage(imageUris: List<Uri>): OperationResult<ScannedDocument> = runSafely {
        repository.createCollageDocument(imageUris) ?: throw IOException("Collage failed")
    }

    suspend fun appendPages(
        doc: ScannedDocument,
        imageUris: List<Uri>
    ): OperationResult<DocumentRepository.DocumentBatchResult> = runSafely {
        repository.appendPagesToDocument(doc, imageUris) ?: throw IOException("Append pages failed")
    }

    suspend fun signDocument(
        doc: ScannedDocument,
        signatureBitmap: Bitmap,
        pageIndex: Int
    ): OperationResult<ScannedDocument> = try {
        runSafely {
            repository.saveSignedDocument(doc, signatureBitmap, pageIndex)
                ?: throw IOException("Sign failed")
        }
    } finally {
        if (!signatureBitmap.isRecycled) signatureBitmap.recycle()
    }

    suspend fun watermarkDocument(doc: ScannedDocument, text: String): OperationResult<ScannedDocument> = runSafely {
        repository.saveWatermarkedDocument(doc, text) ?: throw IOException("Watermark failed")
    }

    suspend fun editPages(
        doc: ScannedDocument,
        indices: List<Int>,
        asNewCopy: Boolean
    ): OperationResult<ScannedDocument> = runSafely {
        repository.saveEditedPagesDocument(doc, indices, asNewCopy) ?: throw IOException("Page edit failed")
    }

    suspend fun mergeDocuments(docs: List<ScannedDocument>, name: String): OperationResult<ScannedDocument> = runSafely {
        repository.mergeDocuments(docs, name) ?: throw IOException("Merge failed")
    }

    suspend fun extractOcrText(doc: ScannedDocument, language: AppLanguage): OperationResult<String> = runSafely {
        OcrHelper.extractTextFromPdf(
            context = context,
            pdfFile = File(doc.pdfPath),
            preferArabic = language == AppLanguage.AR
        )
    }

    suspend fun exportWordFile(
        doc: ScannedDocument,
        language: AppLanguage,
        emptyFallback: String,
        mode: com.bestscan.app.util.WordExportMode = com.bestscan.app.util.WordExportMode.PRESERVE_LAYOUT_WITH_IMAGE
    ): OperationResult<File> = runSafely {
        val pdfFile = File(doc.pdfPath)
        val text = OcrHelper.extractTextFromPdf(
            context = context,
            pdfFile = pdfFile,
            preferArabic = language == AppLanguage.AR
        )
        withContext(Dispatchers.IO) {
            PdfTools.createWordDocx(
                context = context,
                docName = doc.name,
                extractedText = text,
                emptyFallback = emptyFallback,
                mode = mode,
                pdfFile = pdfFile
            )
        }
    }

    suspend fun exportExcelFile(doc: ScannedDocument, language: AppLanguage): OperationResult<File> = runSafely {
        val text = OcrHelper.extractTextFromPdf(
            context = context,
            pdfFile = File(doc.pdfPath),
            preferArabic = language == AppLanguage.AR
        )
        withContext(Dispatchers.IO) {
            PdfTools.createExcelCsv(context, doc.name, text)
        }
    }

    suspend fun exportGalleryImages(doc: ScannedDocument): OperationResult<PageBatchOutcome> = runSafely {
        val outcome = withContext(Dispatchers.IO) {
            PdfTools.exportPdfToGalleryImages(context, File(doc.pdfPath), doc.name)
        }
        if (outcome.succeededCount <= 0) throw IOException("No gallery images exported")
        outcome
    }

    /**
     * Generates private cached Long Image file(s) strictly for sharing (`saveToGallery = false`).
     * Never writes to the public Gallery and never requires external storage permission.
     */
    suspend fun createLongImagesForShare(doc: ScannedDocument): OperationResult<List<File>> = runSafely {
        val files = withContext(Dispatchers.IO) {
            PdfTools.exportPdfToLongImages(context, File(doc.pdfPath), doc.name, saveToGallery = false)
        }
        if (files.isEmpty()) throw IOException("Long image share generation failed")
        files
    }

    /**
     * Explicitly saves tiled/split Long Image part(s) to the public Gallery.
     */
    suspend fun saveLongImagesToGallery(doc: ScannedDocument): OperationResult<PageBatchOutcome> = runSafely {
        val outcome = withContext(Dispatchers.IO) {
            PdfTools.saveLongImagesToGallery(context, File(doc.pdfPath), doc.name)
        }
        if (outcome.succeededCount <= 0) throw IOException("Long image gallery save failed")
        outcome
    }

    suspend fun exportToDownloads(doc: ScannedDocument): OperationResult<Boolean> = runSafely {
        val ok = withContext(Dispatchers.IO) {
            PdfTools.exportPdfToDownloads(context, File(doc.pdfPath), doc.name)
        }
        if (!ok) throw IOException("Downloads export failed")
        true
    }

    suspend fun stageUrisForStudio(uris: List<Uri>, sessionDir: File): OperationResult<List<File>> = runSafely {
        withContext(Dispatchers.IO) {
            if (!sessionDir.exists()) sessionDir.mkdirs()
            val staged = mutableListOf<File>()
            uris.forEachIndexed { idx, uri ->
                val out = File(sessionDir, "src_${idx + 1}_${java.util.UUID.randomUUID().toString().take(6)}.jpg")
                val copied = runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        java.io.FileOutputStream(out).use { output -> input.copyTo(output) }
                        true
                    } ?: false
                }.getOrDefault(false)
                if (copied && out.exists() && out.length() > 0L) {
                    staged.add(out)
                } else {
                    runCatching { out.delete() }
                }
            }
            if (staged.isEmpty()) throw IOException("No valid images staged for studio")
            staged
        }
    }

    suspend fun stagePdfForStudio(doc: ScannedDocument, sessionDir: File): OperationResult<List<File>> = runSafely {
        withContext(Dispatchers.IO) {
            val images = PdfTools.renderPdfPagesToTempImages(
                context = context,
                pdfFile = File(doc.pdfPath),
                targetDir = sessionDir,
                maxWidth = 1800,
                jpegQuality = 90
            )
            if (images.isEmpty()) throw IOException("Failed to render pages for studio")
            images.map { it.file }
        }
    }

    suspend fun saveStudioNewDocument(
        pages: List<com.bestscan.app.util.StudioPageState>,
        title: String,
        scanMode: String,
        applyTimestamp: Boolean
    ): OperationResult<ScannedDocument> = runSafely {
        withContext(Dispatchers.IO) {
            val outDir = File(
                com.bestscan.app.util.ImageEditorUtils.studioCacheRoot(context),
                "render_${java.util.UUID.randomUUID().toString().take(8)}"
            )
            try {
                val jpegs = com.bestscan.app.util.ImageEditorUtils.renderPagesToJpegs(pages, outDir)
                repository.saveDocumentFromImageFiles(title, jpegs, scanMode, applyTimestamp)
                    ?: throw IOException("Failed to save studio document")
            } finally {
                runCatching { outDir.deleteRecursively() }
            }
        }
    }

    suspend fun saveStudioEditedDocument(
        sourceDoc: ScannedDocument,
        pages: List<com.bestscan.app.util.StudioPageState>,
        newName: String
    ): OperationResult<ScannedDocument> = runSafely {
        withContext(Dispatchers.IO) {
            val outDir = File(
                com.bestscan.app.util.ImageEditorUtils.studioCacheRoot(context),
                "render_${java.util.UUID.randomUUID().toString().take(8)}"
            )
            try {
                val jpegs = com.bestscan.app.util.ImageEditorUtils.renderPagesToJpegs(pages, outDir)
                repository.replaceDocumentFromImageFiles(sourceDoc, jpegs, newName)
                    ?: throw IOException("Failed to save edited studio document")
            } finally {
                runCatching { outDir.deleteRecursively() }
            }
        }
    }

    private inline fun <T> runSafely(block: () -> T): OperationResult<T> {
        if (repository.hasCorruptedMetadata) {
            return OperationResult.Failure(OperationErrorKind.METADATA_CORRUPTED)
        }
        return try {
            OperationResult.Success(block())
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: OutOfMemoryError) {
            OperationResult.Failure(OperationErrorKind.GENERIC)
        } catch (e: Exception) {
            if (repository.hasCorruptedMetadata) {
                OperationResult.Failure(OperationErrorKind.METADATA_CORRUPTED)
            } else {
                OperationResult.Failure(classifyError(e))
            }
        }
    }
}
