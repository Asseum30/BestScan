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
    DRAFT_PERSIST_FAILED,
    LOCKED_DRAFT_ACTIVE,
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

    suspend fun stageUrisForStudio(
        uris: List<Uri>,
        sessionDir: File,
        encryptFiles: Boolean = false
    ): OperationResult<List<File>> = runSafely {
        withContext(Dispatchers.IO) {
            if (uris.isEmpty()) throw IOException("No images provided for studio")
            if (!sessionDir.exists() && !sessionDir.mkdirs()) {
                throw IOException("Failed to create studio staging directory")
            }
            val staged = mutableListOf<File>()
            try {
                uris.forEachIndexed { idx, uri ->
                    val out = File(sessionDir, "src_${idx + 1}_${java.util.UUID.randomUUID().toString().take(6)}.jpg")
                    val copied = context.contentResolver.openInputStream(uri)?.use { input ->
                        java.io.FileOutputStream(out).use { output ->
                            input.copyTo(output)
                            output.flush()
                            runCatching { output.fd.sync() }
                        }
                        true
                    } ?: false
                    if (!copied || !out.isFile || out.length() <= 0L || !com.bestscan.app.util.ImageEditorUtils.isValidImageFile(out)) {
                        runCatching { out.delete() }
                        throw IOException("Failed to stage image ${idx + 1} of ${uris.size}")
                    }
                    if (encryptFiles) {
                        if (!com.bestscan.app.util.DocumentCrypto.encryptFileInPlace(out) ||
                            !com.bestscan.app.util.DocumentCrypto.isEncrypted(out)
                        ) {
                            runCatching { out.delete() }
                            throw IOException("Failed to encrypt staged image ${idx + 1}")
                        }
                    }
                    staged.add(out)
                }
                if (staged.size != uris.size) {
                    throw IOException("Incomplete staging: expected ${uris.size}, got ${staged.size}")
                }
                staged
            } catch (t: Throwable) {
                staged.forEach { runCatching { it.delete() } }
                throw t
            }
        }
    }

    suspend fun stagePdfForStudio(doc: ScannedDocument, sessionDir: File): OperationResult<List<File>> = runSafely {
        withContext(Dispatchers.IO) {
            if (!sessionDir.exists() && !sessionDir.mkdirs()) {
                throw IOException("Failed to create studio PDF staging directory")
            }
            val images = PdfTools.renderPdfPagesToTempImages(
                context = context,
                pdfFile = File(doc.pdfPath),
                targetDir = sessionDir,
                maxWidth = 1800,
                jpegQuality = 90
            )
            if (images.isEmpty()) throw IOException("Failed to render pages for studio")
            val files = images.map { it.file }
            if (doc.isLocked) {
                try {
                    files.forEach { file ->
                        if (!com.bestscan.app.util.DocumentCrypto.encryptFileInPlace(file) ||
                            !com.bestscan.app.util.DocumentCrypto.isEncrypted(file)
                        ) {
                            throw IOException("Failed to encrypt staged studio preview")
                        }
                    }
                } catch (t: Throwable) {
                    files.forEach { runCatching { it.delete() } }
                    throw t
                }
            }
            files
        }
    }

    suspend fun saveStudioNewDocument(
        pages: List<com.bestscan.app.util.StudioPageState>,
        title: String,
        scanMode: String,
        applyTimestamp: Boolean,
        studioSessionId: String? = null
    ): OperationResult<ScannedDocument> = runSafely {
        withContext(Dispatchers.IO) {
            if (pages.isEmpty()) throw IOException("Cannot save empty studio document")
            // Fast-path idempotency check before rendering if this session already committed
            if (!studioSessionId.isNullOrBlank()) {
                repository.findDocumentByStudioSessionId(studioSessionId)?.let { existing ->
                    return@withContext existing
                }
            }
            val outDir = File(
                com.bestscan.app.util.ImageEditorUtils.studioCacheRoot(context),
                "render_${java.util.UUID.randomUUID().toString().take(8)}"
            )
            try {
                val jpegs = com.bestscan.app.util.ImageEditorUtils.renderPagesToJpegs(pages, outDir)
                if (jpegs.size != pages.size) {
                    throw IOException("Incomplete studio render: expected ${pages.size}, got ${jpegs.size}")
                }
                repository.saveDocumentFromImageFiles(
                    title = title,
                    imageFiles = jpegs,
                    scanMode = scanMode,
                    applyTimestamp = applyTimestamp,
                    studioSessionId = studioSessionId
                ) ?: throw IOException("Failed to save studio document")
            } finally {
                runCatching { outDir.deleteRecursively() }
            }
        }
    }

    suspend fun saveStudioEditedDocument(
        sourceDoc: ScannedDocument,
        pages: List<com.bestscan.app.util.StudioPageState>,
        newName: String,
        expectedSourcePdfPath: String? = null,
        expectedSourcePageCount: Int? = null,
        studioSessionId: String? = null
    ): OperationResult<ScannedDocument> = runSafely {
        withContext(Dispatchers.IO) {
            if (pages.isEmpty()) throw IOException("Cannot save empty studio document")
            repository.replaceDocumentFromStudioPages(
                sourceDoc = sourceDoc,
                pages = pages,
                newName = newName,
                expectedSourcePdfPath = expectedSourcePdfPath,
                expectedSourcePageCount = expectedSourcePageCount,
                studioSessionId = studioSessionId
            ) ?: throw IOException("Failed to save edited studio document")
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
