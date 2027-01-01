package com.bestscan.app.data

import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.FileCryptoOperations
import com.bestscan.app.util.PinManager
import java.io.File

sealed class PinUpdateResult {
    data class Success(
        val documents: List<ScannedDocument>,
        val pinRemoved: Boolean
    ) : PinUpdateResult()

    data class Failure(
        val documents: List<ScannedDocument>,
        val storageCorrupted: Boolean = false
    ) : PinUpdateResult()
}

/**
 * Coordinates document PIN lock transitions with atomic file encryption/decryption and rollback:
 * - Never marks a document locked in metadata if file or thumbnail encryption failed.
 * - Never clears a document's pinHash in metadata if file or thumbnail decryption failed.
 * - Rolls back partial file crypto when thumbnail crypto or metadata persistence fails.
 */
class PinCryptoCoordinator(
    private val store: MetadataStore,
    private val crypto: FileCryptoOperations
) {

    fun encryptFilesAtomically(pdfFile: File, thumbFile: File?): Boolean {
        val pdfWasEncrypted = crypto.isEncrypted(pdfFile)
        if (!crypto.encryptFileInPlace(pdfFile)) {
            return false
        }
        if (thumbFile != null && thumbFile.exists()) {
            if (!crypto.encryptFileInPlace(thumbFile)) {
                if (!pdfWasEncrypted) {
                    crypto.decryptFileInPlace(pdfFile)
                }
                return false
            }
        }
        return true
    }

    fun decryptFilesAtomically(pdfFile: File, thumbFile: File?): Boolean {
        val pdfWasEncrypted = crypto.isEncrypted(pdfFile)
        if (!crypto.decryptFileInPlace(pdfFile)) {
            return false
        }
        if (thumbFile != null && thumbFile.exists()) {
            if (!crypto.decryptFileInPlace(thumbFile)) {
                if (pdfWasEncrypted) {
                    crypto.encryptFileInPlace(pdfFile)
                }
                return false
            }
        }
        return true
    }

    suspend fun updateDocumentPin(id: String, rawPin: String?): PinUpdateResult {
        val loaded = store.readDocuments()
        if (loaded is StorageReadResult.Corrupted) {
            return PinUpdateResult.Failure(emptyList(), storageCorrupted = true)
        }
        val currentDocs = (loaded as StorageReadResult.Success).data
        val target = currentDocs.find { it.id == id }
            ?: return PinUpdateResult.Failure(currentDocs)

        val hashed = rawPin?.takeIf { it.isNotBlank() }?.let { PinManager.hashPin(it) }
        val pdfFile = File(target.pdfPath)
        val thumbFile = target.thumbnailPath?.let { File(it) }
        val wasPdfEncrypted = crypto.isEncrypted(pdfFile)

        if (hashed != null) {
            if (!encryptFilesAtomically(pdfFile, thumbFile)) {
                return PinUpdateResult.Failure(currentDocs)
            }
            val res = store.mutateDocuments { list ->
                list.map { doc ->
                    if (doc.id == id) {
                        doc.copy(pinHash = hashed, fileSizeBytes = pdfFile.length())
                    } else {
                        doc
                    }
                }
            }
            return if (res is StorageReadResult.Success) {
                PinUpdateResult.Success(res.data, pinRemoved = false)
            } else {
                if (!wasPdfEncrypted) {
                    decryptFilesAtomically(pdfFile, thumbFile)
                }
                PinUpdateResult.Failure(currentDocs, storageCorrupted = store.isMetadataCorrupted)
            }
        } else {
            if (!decryptFilesAtomically(pdfFile, thumbFile)) {
                return PinUpdateResult.Failure(currentDocs)
            }
            val res = store.mutateDocuments { list ->
                list.map { doc ->
                    if (doc.id == id) {
                        doc.copy(pinHash = null, fileSizeBytes = pdfFile.length())
                    } else {
                        doc
                    }
                }
            }
            return if (res is StorageReadResult.Success) {
                PinUpdateResult.Success(res.data, pinRemoved = true)
            } else {
                if (wasPdfEncrypted) {
                    encryptFilesAtomically(pdfFile, thumbFile)
                }
                PinUpdateResult.Failure(currentDocs, storageCorrupted = store.isMetadataCorrupted)
            }
        }
    }
}
