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
import java.util.UUID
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

data class ReconciliationReport(
    val recoveredCount: Int = 0,
    val failedCount: Int = 0,
    val pendingCount: Int = 0
) {
    val hasPendingRecovery: Boolean get() = failedCount > 0 || pendingCount > 0
}

/**
 * Coordinates document PIN lock transitions, per-document concurrency serialization,
 * legacy encryption migration, and crash-safe write-ahead transaction recovery:
 *
 * - Serializes conflicting operations on the same document via per-document Mutex locks.
 * - When journaling is enabled (`journalDir != null`), writes and fsyncs the transaction journal
 *   atomically BEFORE touching any file or metadata, aborting immediately if journaling fails.
 * - Never removes the transaction journal if rollback verification fails (including crypto failures),
 *   preserving recovery state for retry/restart reconciliation.
 * - Re-reads current metadata inside each document lock before migrating legacy plaintext files,
 *   skipping deleted or now-unlocked documents and always using live paths.
 */
class PinCryptoCoordinator(
    private val store: MetadataStore,
    private val crypto: FileCryptoOperations,
    private val journalDir: File? = null
) {

    private sealed class JournalWriteResult {
        data object Disabled : JournalWriteResult()
        data class Written(val file: File) : JournalWriteResult()
        data class Failed(val isLowStorage: Boolean) : JournalWriteResult()
    }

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

    private fun listJournalFiles(): List<File> {
        val dir = journalDir ?: return emptyList()
        if (!dir.exists()) return emptyList()
        return dir.listFiles { file ->
            file.isFile && file.name.startsWith("pin_tx_") && file.name.endsWith(".json")
        }?.toList().orEmpty()
    }

    fun pendingRecoveryCount(): Int = listJournalFiles().size

    fun journalReferencedPaths(): Set<String> {
        val refs = HashSet<String>()
        for (journalFile in listJournalFiles()) {
            runCatching {
                val obj = JSONObject(journalFile.readText(Charsets.UTF_8))
                obj.optString("pdfPath", "").takeIf { it.isNotEmpty() }?.let { refs.add(it) }
                obj.optString("thumbPath", "").takeIf { it.isNotEmpty() }?.let { refs.add(it) }
            }
        }
        return refs
    }

    /**
     * Identifies documents whose on-disk file protection disagrees with metadata (e.g., an encrypted
     * file whose metadata says unlocked, or a document with an unresolved PIN transaction journal).
     * Callers must fail closed and refuse unauthenticated access to any returned document ID.
     */
    fun inconsistentProtectionDocIds(documents: List<ScannedDocument>): Set<String> {
        val pendingJournalIds = listJournalFiles().mapNotNull { file ->
            file.name.removePrefix("pin_tx_").removeSuffix(".json").takeIf { it.isNotEmpty() }
        }.toSet()
        val mismatched = documents.filter { doc ->
            val pdfFile = File(doc.pdfPath)
            val pdfEncryptedOnDisk = pdfFile.exists() && crypto.isEncrypted(pdfFile)
            val thumbEncryptedOnDisk = doc.thumbnailPath?.let { path ->
                val thumbFile = File(path)
                thumbFile.exists() && crypto.isEncrypted(thumbFile)
            } == true
            (!doc.isLocked && (pdfEncryptedOnDisk || thumbEncryptedOnDisk)) || pendingJournalIds.contains(doc.id)
        }.map { it.id }
        return (mismatched + pendingJournalIds).toSet()
    }

    /**
     * Reconciles any interrupted PIN lock/unlock transaction left behind by a sudden app crash,
     * process kill, or previously failed rollback. Never removes a journal until BOTH file state
     * AND backup synchronization are verified complete.
     */
    suspend fun reconcileInterruptedTransactions(): ReconciliationReport {
        val journals = listJournalFiles()
        if (journals.isEmpty()) {
            if (store.isBackupSyncPending) {
                store.syncBackupToPrimary()
            }
            return ReconciliationReport(
                recoveredCount = 0,
                failedCount = if (store.isBackupSyncPending) 1 else 0,
                pendingCount = if (store.isBackupSyncPending) 1 else 0
            )
        }

        val initialDocsResult = store.readDocuments()
        if (initialDocsResult !is StorageReadResult.Success) {
            return ReconciliationReport(recoveredCount = 0, failedCount = journals.size, pendingCount = journals.size)
        }

        var recoveredCount = 0
        var failedCount = 0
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
                    val freshDocs = (store.readDocuments() as? StorageReadResult.Success)?.data
                        ?: return@withDocumentLock false
                    val currentDoc = freshDocs.find { it.id == docId }
                    val committed = currentDoc != null && currentDoc.isLocked == targetLocked
                    val filesOk = if (committed) {
                        restoreFileStates(pdfFile, thumbFile, expectPdfEncrypted = targetLocked, expectThumbEncrypted = targetLocked)
                    } else {
                        restoreFileStates(pdfFile, thumbFile, expectPdfEncrypted = prevPdfEnc, expectThumbEncrypted = prevThumbEnc)
                    }
                    val backupOk = if (filesOk) store.syncBackupToPrimary() else false
                    val ok = filesOk && backupOk
                    if (ok) {
                        runCatching { journalFile.delete() }
                    }
                    ok
                }
            }.getOrDefault(false)
            if (recovered) recoveredCount++ else failedCount++
        }
        return ReconciliationReport(
            recoveredCount = recoveredCount,
            failedCount = failedCount,
            pendingCount = pendingRecoveryCount() + if (store.isBackupSyncPending) 1 else 0
        )
    }

    /**
     * Safely migrates legacy locked documents whose PDF or thumbnail is still stored in plaintext.
     * Re-reads authoritative metadata inside each document lock so deleted, unlocked, or replaced
     * documents are never touched using an obsolete snapshot.
     */
    suspend fun migrateLegacyLockedDocuments(documents: List<ScannedDocument>): LegacyMigrationReport {
        val migrated = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val candidateIds = documents.filter { it.isLocked }.map { it.id }.distinct()

        for (docId in candidateIds) {
            withDocumentLock(docId) {
                // Do not race with a pending transaction journal for this document
                val pendingJournal = journalDir?.let { File(it, "pin_tx_$docId.json") }
                if (pendingJournal != null && pendingJournal.isFile) {
                    return@withDocumentLock
                }

                // Re-read current metadata inside the lock to avoid acting on an obsolete snapshot
                val latestRes = store.readDocuments()
                if (latestRes !is StorageReadResult.Success) {
                    return@withDocumentLock
                }
                val currentDoc = latestRes.data.find { it.id == docId } ?: return@withDocumentLock
                if (!currentDoc.isLocked) {
                    return@withDocumentLock
                }

                val pdfFile = File(currentDoc.pdfPath)
                val thumbFile = currentDoc.thumbnailPath?.let { File(it) }
                val pdfNeedsEncryption = pdfFile.exists() && !crypto.isEncrypted(pdfFile)
                val thumbNeedsEncryption = thumbFile != null && thumbFile.exists() && !crypto.isEncrypted(thumbFile)
                if (!pdfNeedsEncryption && !thumbNeedsEncryption) return@withDocumentLock

                val ok = encryptFilesAtomically(pdfFile, thumbFile)
                if (ok) {
                    migrated.add(currentDoc.id)
                } else {
                    failed.add(currentDoc.id)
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

        // Fail closed if an unresolved transaction journal already exists for this document
        val existingJournal = journalDir?.let { File(it, "pin_tx_$id.json") }
        if (existingJournal != null && existingJournal.isFile) {
            return@withDocumentLock PinUpdateResult.Failure(
                documents = currentDocs,
                errorKind = PinUpdateErrorKind.STORAGE_WRITE_FAILED,
                rollbackVerified = false
            )
        }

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
        // Fail closed if metadata claims document is unlocked while the file on disk is encrypted
        if (!target.isLocked && wasPdfEncrypted) {
            return@withDocumentLock PinUpdateResult.Failure(
                documents = currentDocs,
                errorKind = PinUpdateErrorKind.CRYPTO_FAILED,
                rollbackVerified = false
            )
        }
        val targetLocked = hashed != null

        // When journaling is configured (journalDir != null), write and sync the journal atomically
        // BEFORE mutating any file or metadata; abort cleanly if the journal cannot be persisted.
        val journalFile: File? = when (
            val journalResult = writeTransactionJournal(
                docId = id,
                targetLocked = targetLocked,
                prevPdfEncrypted = wasPdfEncrypted,
                prevThumbEncrypted = wasThumbEncrypted,
                pdfPath = pdfFile.absolutePath,
                thumbPath = thumbFile?.absolutePath
            )
        ) {
            is JournalWriteResult.Disabled -> null
            is JournalWriteResult.Written -> journalResult.file
            is JournalWriteResult.Failed -> {
                return@withDocumentLock PinUpdateResult.Failure(
                    documents = currentDocs,
                    errorKind = if (journalResult.isLowStorage) {
                        PinUpdateErrorKind.LOW_STORAGE
                    } else {
                        PinUpdateErrorKind.STORAGE_WRITE_FAILED
                    },
                    rollbackVerified = true
                )
            }
        }

        val cryptoOk = if (targetLocked) {
            encryptFilesAtomically(pdfFile, thumbFile)
        } else {
            decryptFilesAtomically(pdfFile, thumbFile)
        }
        if (!cryptoOk) {
            val verified = restoreFileStates(pdfFile, thumbFile, wasPdfEncrypted, wasThumbEncrypted)
            // Keep the transaction journal intact whenever rollback verification fails!
            if (verified) {
                journalFile?.let { runCatching { it.delete() } }
            }
            return@withDocumentLock PinUpdateResult.Failure(
                documents = currentDocs,
                errorKind = PinUpdateErrorKind.CRYPTO_FAILED,
                rollbackVerified = verified
            )
        }

        val mutateResult = try {
            // Synchronize BOTH primary metadata.json and metadata.json.bak atomically so backup
            // recovery always agrees with committed file protection across setup, change, and removal.
            store.mutateDocuments(syncBackup = true) { list ->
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
                // Only remove the transaction journal once BOTH primary and backup are durably synced
                if (!mutateResult.backupSyncPending) {
                    journalFile?.let { runCatching { it.delete() } }
                }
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
    ): JournalWriteResult {
        val dir = journalDir ?: return JournalWriteResult.Disabled
        val target = File(dir, "pin_tx_$docId.json")
        if (target.exists() && !target.isFile) {
            return JournalWriteResult.Failed(isLowStorage = false)
        }
        val tmp = File(dir, "pin_tx_${docId}.${UUID.randomUUID().toString().take(8)}.tmp")
        return try {
            if (!dir.exists() && !dir.mkdirs()) {
                return JournalWriteResult.Failed(isLowStorage = false)
            }
            val json = JSONObject().apply {
                put("docId", docId)
                put("targetLocked", targetLocked)
                put("prevPdfEncrypted", prevPdfEncrypted)
                put("prevThumbEncrypted", prevThumbEncrypted)
                put("pdfPath", pdfPath)
                put("thumbPath", thumbPath ?: "")
            }.toString()
            FileOutputStream(tmp).use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            // Validate written journal before atomic swap
            JSONObject(tmp.readText(Charsets.UTF_8))
            if (!tmp.renameTo(target)) {
                if (target.exists() && !target.isFile) {
                    throw IOException("Journal destination is blocked by a non-file: ${target.name}")
                }
                val swapBak = File(dir, "${target.name}.${UUID.randomUUID().toString().take(8)}.orig.tmp")
                if (target.exists() && !target.renameTo(swapBak)) {
                    throw IOException("Cannot preserve existing journal ${target.name}")
                }
                if (!tmp.renameTo(target)) {
                    if (swapBak.exists()) swapBak.renameTo(target)
                    throw IOException("Cannot commit journal ${target.name}")
                }
                if (swapBak.exists()) runCatching { swapBak.delete() }
            }
            if (!target.isFile) {
                throw IOException("Journal verification failed for ${target.name}")
            }
            JournalWriteResult.Written(target)
        } catch (e: IOException) {
            runCatching { if (tmp.isFile) tmp.delete() }
            JournalWriteResult.Failed(isLowStorage = MetadataStore.isLowStorageError(e))
        } catch (_: Exception) {
            runCatching { if (tmp.isFile) tmp.delete() }
            JournalWriteResult.Failed(isLowStorage = false)
        }
    }
}
