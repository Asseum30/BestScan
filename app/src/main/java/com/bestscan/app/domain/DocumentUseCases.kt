package com.bestscan.app.domain

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.bestscan.app.data.DocumentRepository
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.OcrHelper
import com.bestscan.app.util.PdfTools
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

enum class OperationErrorKind {
    CORRUPT_OR_ENCRYPTED_PDF,
    NO_APP_TO_HANDLE,
    METADATA_CORRUPTED,
    GENERIC
}

sealed class OperationResult<out T> {
    data class Success<T>(val value: T) : OperationResult<T>()
    data class Failure(val kind: OperationErrorKind) : OperationResult<Nothing>()
}

/**
 * Use cases encapsulating PDF, OCR, import, export, and repository workflows
 * with uniform exception classification so callers always receive clean errors.
 */
class DocumentUseCases(
    private val context: Context,
    val repository: DocumentRepository
) {
    private fun classifyError(t: Throwable): OperationErrorKind = when (t) {
        is InvalidPasswordException,
        is SecurityException -> OperationErrorKind.CORRUPT_OR_ENCRYPTED_PDF
        else -> {
            val msg = t.message?.lowercase().orEmpty()
            if (msg.contains("password") || msg.contains("pdf") || msg.contains("corrupt")) {
                OperationErrorKind.CORRUPT_OR_ENCRYPTED_PDF
            } else {
                OperationErrorKind.GENERIC
            }
        }
    }

    suspend fun saveScannedDocument(
        pdfUri: Uri,
        pageCount: Int,
        scanMode: String,
        applyTimestamp: Boolean
    ): OperationResult<ScannedDocument> = runSafely {
        repository.saveScannedPdf(pdfUri, pageCount, scanMode, applyTimestamp)
            ?: throw IllegalStateException("Save returned null")
    }

    suspend fun saveIdCard(pageUris: List<Uri>): OperationResult<ScannedDocument> = runSafely {
        repository.saveIdCardDocument(pageUris) ?: throw IllegalStateException("ID card save failed")
    }

    suspend fun importImages(imageUris: List<Uri>): OperationResult<ScannedDocument> = runSafely {
        repository.importImagesAsDocument(imageUris) ?: throw IllegalStateException("Import images failed")
    }

    suspend fun importPdf(pdfUri: Uri, displayName: String?): OperationResult<ScannedDocument> = runSafely {
        repository.importPdfFile(pdfUri, displayName)
            ?: return OperationResult.Failure(OperationErrorKind.CORRUPT_OR_ENCRYPTED_PDF)
    }

    suspend fun createCollage(imageUris: List<Uri>): OperationResult<ScannedDocument> = runSafely {
        repository.createCollageDocument(imageUris) ?: throw IllegalStateException("Collage failed")
    }

    suspend fun appendPages(doc: ScannedDocument, imageUris: List<Uri>): OperationResult<ScannedDocument> = runSafely {
        repository.appendPagesToDocument(doc, imageUris) ?: throw IllegalStateException("Append pages failed")
    }

    suspend fun signDocument(
        doc: ScannedDocument,
        signatureBitmap: Bitmap,
        pageIndex: Int
    ): OperationResult<ScannedDocument> = try {
        runSafely {
            repository.saveSignedDocument(doc, signatureBitmap, pageIndex)
                ?: throw IllegalStateException("Sign failed")
        }
    } finally {
        if (!signatureBitmap.isRecycled) signatureBitmap.recycle()
    }

    suspend fun watermarkDocument(doc: ScannedDocument, text: String): OperationResult<ScannedDocument> = runSafely {
        repository.saveWatermarkedDocument(doc, text) ?: throw IllegalStateException("Watermark failed")
    }

    suspend fun editPages(
        doc: ScannedDocument,
        indices: List<Int>,
        asNewCopy: Boolean
    ): OperationResult<ScannedDocument> = runSafely {
        repository.saveEditedPagesDocument(doc, indices, asNewCopy) ?: throw IllegalStateException("Page edit failed")
    }

    suspend fun mergeDocuments(docs: List<ScannedDocument>, name: String): OperationResult<ScannedDocument> = runSafely {
        repository.mergeDocuments(docs, name) ?: throw IllegalStateException("Merge failed")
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
        emptyFallback: String
    ): OperationResult<File> = runSafely {
        val text = OcrHelper.extractTextFromPdf(
            context = context,
            pdfFile = File(doc.pdfPath),
            preferArabic = language == AppLanguage.AR
        )
        withContext(Dispatchers.IO) {
            PdfTools.createWordDocx(context, doc.name, text, emptyFallback = emptyFallback)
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

    suspend fun exportGalleryImages(doc: ScannedDocument): OperationResult<Int> = runSafely {
        val count = withContext(Dispatchers.IO) {
            PdfTools.exportPdfToGalleryImages(context, File(doc.pdfPath), doc.name)
        }
        if (count <= 0) throw IllegalStateException("No gallery images exported")
        count
    }

    suspend fun exportLongImages(doc: ScannedDocument): OperationResult<List<File>> = runSafely {
        val files = withContext(Dispatchers.IO) {
            PdfTools.exportPdfToLongImages(context, File(doc.pdfPath), doc.name, saveToGallery = true)
        }
        if (files.isEmpty()) throw IllegalStateException("Long image export failed")
        files
    }

    suspend fun exportToDownloads(doc: ScannedDocument): OperationResult<Boolean> = runSafely {
        val ok = withContext(Dispatchers.IO) {
            PdfTools.exportPdfToDownloads(context, File(doc.pdfPath), doc.name)
        }
        if (!ok) throw IllegalStateException("Downloads export failed")
        true
    }

    private inline fun <T> runSafely(block: () -> T): OperationResult<T> {
        if (repository.hasCorruptedMetadata) {
            return OperationResult.Failure(OperationErrorKind.METADATA_CORRUPTED)
        }
        return try {
            OperationResult.Success(block())
        } catch (t: Throwable) {
            if (repository.hasCorruptedMetadata) {
                OperationResult.Failure(OperationErrorKind.METADATA_CORRUPTED)
            } else {
                OperationResult.Failure(classifyError(t))
            }
        }
    }
}
