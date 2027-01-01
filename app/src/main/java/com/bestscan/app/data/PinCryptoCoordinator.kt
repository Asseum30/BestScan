package com.bestscan.app.data

import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.FileCryptoOperations
import com.bestscan.app.util.PinManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

enum class PinUpdateErrorKind {
    CRYPTO_FAILED,
    STORAGE_WRITE_FAILED,
    LOW_STORAGE,
    STORAGE_CORRUPTED,
    DOCUMENT_NOT_FOUND
}

sealed class PinUpdateResult {
    data class Success(
        val documents: List<ScannedDocument>,
        val pinRemoved: Boolean
    ) : PinUpdateResult()

    data class Failure(
        val documents: List<ScannedDocument>,
        val errorKind: PinUpdateErrorKind = PinUpdateErrorKind.CRYPTO_FAILED,
        val storageCorrupted: Boolean = false,
        val rollbackVerified: Boolean = true
    ) : PinUpdateResult()
}

data class LegacyMigrationReport(
    val migratedDocIds: List<String> = emptyList(),
    val failedDocIds: List<String> = emptyList()
) {
    val hasFailures: Boolean get() = failedDocIds.isNotEmpty()
}

/**
 * Coordinates document PIN lock transitions, per-document concurrency serialization,
 * legacy encryption migration, and crash-safe write-ahead transaction recovery:
 *
 * - Serializes conflicting operations on the same document via per-document Mutex locks.
 * - Persists an fsync'd transaction journal before mutating file encryption state so
 *   unexpected process termination can be reconciled cleanly on next startup.
 * - Never marks a document locked in metadata if file or thumbnail encryption failed.
 * - Never clears a document's pinHash in metadata if file or thumbnail decryption failed.
 * - Handles real I/O exceptions (including low storage) without crashing, rolls back file
 *   state, and verifies that rollback restored the original encrypted/plaintext state.
 */
class PinCryptoCoordinator(
    private val store: MetadataStore,
    private val crypto: FileCryptoOperations,
    private val journalDir: File? = null
) {

    private val docLocks = ConcurrentHashMap<String, Mutex>()

    private fun lockFor(docId: String): Mutex =
        docLocks.computeIfAbsent(docId) { Mutex() }

    suspend fun <T> withDocumentLock(docId: String, block: suspend () -> T): T =
        lockFor(docId).withLock { block() }

    suspend fun <T> withDocumentLocks(docIds: Collection<String>, block: suspend () -> T): T {
        val sortedIds = docIds.distinct().sorted()
        return acquireLocksRecursive(sortedIds, 0, block)
    }

    private suspend fun <T> acquireLocksRecursive(
        sortedIds: List<String>,
        index: Int,
        block: suspend () -> T
    ): T {
        if (index >= sortedIds.size) return block()
        return lockFor(sortedIds[index]).withLock {
            acquireLocksRecursive(sortedIds, index + 1, block)
        }
    }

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

    /**
     * Reconciles any interrupted PIN lock/unlock transaction left behind by a sudden app crash
     * or process kill before metadata was committed.
     */
    suspend fun reconcileInterruptedTransactions(): Boolean {
        val dir = journalDir ?: return true
        if (!dir.exists()) return true
        val journals = dir.listFiles { file ->
            file.isFile && file.name.startsWith("pin_tx_") && file.name.endsWith(".json")
        } ?: return true
        if (journals.isEmpty()) return true

        val docsResult = store.readDocuments()
        if (docsResult !is StorageReadResult.Success) return false
        val docsById = docsResult.data.associateBy { it.id }

        var allRecovered = true
        for (journalFile in journals) {
            val recovered = runCatching {
                val obj = JSONObject(journalFile.readText(Charsets.UTF_8))
                val docId = obj.getString("docId")
                val targetLocked = obj.getBoolean("targetLocked")
                val prevPdfEnc = obj.getBoolean("prevPdfEncrypted")
                val prevThumbEnc = obj.getBoolean("prevThumbEncrypted")
                val pdfFile = File(obj.getString("pdfPath"))
                val thumbPath = obj.optString("thumbPath", "").ifEmpty { null }
                val thumbFile = thumbPath?.let { File(it) }

                withDocumentLock(docId) {
                    val currentDoc = docsById[docId]
                    val committed = currentDoc != null && currentDoc.isLocked == targetLocked
                    val ok = if (committed) {
                        if (targetLocked) {
                            encryptFilesAtomically(pdfFile, thumbFile)
                        } else {
                            decryptFilesAtomically(pdfFile, thumbFile)
                        }
                    } else {
                        restoreFileStates(pdfFile, thumbFile, prevPdfEnc, prevThumbEnc)
                    }
                    if (ok) {
                        runCatching { journalFile.delete() }
                    }
                    ok
                }
            }.getOrDefault(false)
            if (!recovered) allRecovered = false
        }
        return allRecovered
    }

    /**
     * Safely migrates legacy locked documents whose PDF or thumbnail is still stored in plaintext.
     * Reports every failed document ID and preserves original files and metadata on any failure.
     */
    suspend fun migrateLegacyLockedDocuments(documents: List<ScannedDocument>): LegacyMigrationReport {
        val migrated = mutableListOf<String>()
        val failed = mutableListOf<String>()

        for (doc in documents) {
            if (!doc.isLocked) continue
            withDocumentLock(doc.id) {
                val pdfFile = File(doc.pdfPath)
                val thumbFile = doc.thumbnailPath?.let { File(it) }
                val pdfNeedsEncryption = pdfFile.exists() && !crypto.isEncrypted(pdfFile)
                val thumbNeedsEncryption = thumbFile != null && thumbFile.exists() && !crypto.isEncrypted(thumbFile)
                if (!pdfNeedsEncryption && !thumbNeedsEncryption) return@withDocumentLock

                val ok = encryptFilesAtomically(pdfFile, thumbFile)
                if (ok) {
                    migrated.add(doc.id)
                } else {
                    failed.add(doc.id)
                }
            }
        }
        return LegacyMigrationReport(migratedDocIds = migrated, failedDocIds = failed)
    }

    suspend fun updateDocumentPin(id: String, rawPin: String?): PinUpdateResult = withDocumentLock(id) {
        val loaded = store.readDocuments()
        if (loaded is StorageReadResult.Corrupted) {
            return@withDocumentLock PinUpdateResult.Failure(
                documents = emptyList(),
                errorKind = PinUpdateErrorKind.STORAGE_CORRUPTED,
                storageCorrupted = true
            )
        }
        if (loaded is StorageReadResult.WriteFailed) {
            return@withDocumentLock PinUpdateResult.Failure(
                documents = emptyList(),
                errorKind = if (loaded.isLowStorage) PinUpdateErrorKind.LOW_STORAGE else PinUpdateErrorKind.STORAGE_WRITE_FAILED
            )
        }

        val currentDocs = (loaded as StorageReadResult.Success).data
        val target = currentDocs.find { it.id == id }
            ?: return@withDocumentLock PinUpdateResult.Failure(
                documents = currentDocs,
                errorKind = PinUpdateErrorKind.DOCUMENT_NOT_FOUND
            )

        val hashed = try {
            rawPin?.takeIf { it.isNotBlank() }?.let { PinManager.hashPin(it) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return@withDocumentLock PinUpdateResult.Failure(
                documents = currentDocs,
                errorKind = PinUpdateErrorKind.CRYPTO_FAILED
            )
        }

        val pdfFile = File(target.pdfPath)
        val thumbFile = target.thumbnailPath?.let { File(it) }
        val wasPdfEncrypted = crypto.isEncrypted(pdfFile)
        val wasThumbEncrypted = thumbFile != null && thumbFile.exists() && crypto.isEncrypted(thumbFile)
        val targetLocked = hashed != null

        val journalFile = writeTransactionJournal(
            docId = id,
            targetLocked = targetLocked,
            prevPdfEncrypted = wasPdfEncrypted,
            prevThumbEncrypted = wasThumbEncrypted,
            pdfPath = pdfFile.absolutePath,
            thumbPath = thumbFile?.absolutePath
        )

        val cryptoOk = if (targetLocked) {
            encryptFilesAtomically(pdfFile, thumbFile)
        } else {
            decryptFilesAtomically(pdfFile, thumbFile)
        }
        if (!cryptoOk) {
            val verified = restoreFileStates(pdfFile, thumbFile, wasPdfEncrypted, wasThumbEncrypted)
            journalFile?.let { runCatching { it.delete() } }
            return@withDocumentLock PinUpdateResult.Failure(
                documents = currentDocs,
                errorKind = PinUpdateErrorKind.CRYPTO_FAILED,
                rollbackVerified = verified
            )
        }

        val mutateResult = try {
            store.mutateDocuments { list ->
                list.map { doc ->
                    if (doc.id == id) {
                        doc.copy(pinHash = hashed, fileSizeBytes = pdfFile.length())
                    } else {
                        doc
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            StorageReadResult.WriteFailed(
                fileName = "metadata.json",
                cause = e,
                isLowStorage = MetadataStore.isLowStorageError(e)
            )
        }

        return@withDocumentLock when (mutateResult) {
            is StorageReadResult.Success -> {
                journalFile?.let { runCatching { it.delete() } }
                PinUpdateResult.Success(mutateResult.data, pinRemoved = !targetLocked)
            }
            is StorageReadResult.Corrupted -> {
                val verified = restoreFileStates(pdfFile, thumbFile, wasPdfEncrypted, wasThumbEncrypted)
                if (verified) journalFile?.let { runCatching { it.delete() } }
                PinUpdateResult.Failure(
                    documents = currentDocs,
                    errorKind = PinUpdateErrorKind.STORAGE_CORRUPTED,
                    storageCorrupted = true,
                    rollbackVerified = verified
                )
            }
            is StorageReadResult.WriteFailed -> {
                val verified = restoreFileStates(pdfFile, thumbFile, wasPdfEncrypted, wasThumbEncrypted)
                if (verified) journalFile?.let { runCatching { it.delete() } }
                PinUpdateResult.Failure(
                    documents = currentDocs,
                    errorKind = if (mutateResult.isLowStorage) {
                        PinUpdateErrorKind.LOW_STORAGE
                    } else {
                        PinUpdateErrorKind.STORAGE_WRITE_FAILED
                    },
                    storageCorrupted = store.isMetadataCorrupted,
                    rollbackVerified = verified
                )
            }
        }
    }

    private fun restoreFileStates(
        pdfFile: File,
        thumbFile: File?,
        expectPdfEncrypted: Boolean,
        expectThumbEncrypted: Boolean
    ): Boolean {
        val pdfOk = if (!pdfFile.exists()) {
            true
        } else if (expectPdfEncrypted) {
            crypto.encryptFileInPlace(pdfFile) && crypto.isEncrypted(pdfFile)
        } else {
            crypto.decryptFileInPlace(pdfFile) && !crypto.isEncrypted(pdfFile)
        }

        val thumbOk = if (thumbFile == null || !thumbFile.exists()) {
            true
        } else if (expectThumbEncrypted) {
            crypto.encryptFileInPlace(thumbFile) && crypto.isEncrypted(thumbFile)
        } else {
            crypto.decryptFileInPlace(thumbFile) && !crypto.isEncrypted(thumbFile)
        }

        return pdfOk && thumbOk
    }

    private fun writeTransactionJournal(
        docId: String,
        targetLocked: Boolean,
        prevPdfEncrypted: Boolean,
        prevThumbEncrypted: Boolean,
        pdfPath: String,
        thumbPath: String?
    ): File? {
        val dir = journalDir ?: return null
        return try {
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, "pin_tx_$docId.json")
            val json = JSONObject().apply {
                put("docId", docId)
                put("targetLocked", targetLocked)
                put("prevPdfEncrypted", prevPdfEncrypted)
                put("prevThumbEncrypted", prevThumbEncrypted)
                put("pdfPath", pdfPath)
                put("thumbPath", thumbPath ?: "")
            }.toString()
            FileOutputStream(file).use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            file
        } catch (_: IOException) {
            null
        }
    }
}
