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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

sealed class RepositoryMutationResult {
    data class Success(
        val documents: List<ScannedDocument>,
        val backupSyncPending: Boolean = false
    ) : RepositoryMutationResult()

    data class Failure(
        val documents: List<ScannedDocument>,
        val isLowStorage: Boolean = false,
        val isMetadataCorrupted: Boolean = false
    ) : RepositoryMutationResult()
}

/**
 * Local persistent storage for BestScan documents & folders.
 * - Uses MetadataStore (Mutex + two-phase atomic writes + backup + read-failure guard).
 * - Encrypts locked documents and their thumbnails via Android Keystore AES-256-GCM (DocumentCrypto),
 *   including crash-safe PIN transaction reconciliation and safe legacy migration.
 * - Normal library reads ([loadDocuments]) NEVER perform destructive orphan file deletion.
 * - Every PDF/thumbnail writer tracks its in-progress output paths in [inFlightOutputPaths],
 *   re-verifies output existence and non-zero size before commit and before retiring prior
 *   generations, and coordinates any startup orphan cleanup through [gcMutex] + [activeWriterCount].
 * - Always releases per-document Mutex locks before reloading after failed mutations.
 */
class DocumentRepository(private val context: Context) {

    private val docsDir: File
        get() = File(context.filesDir, "documents").apply {
            if (!exists()) mkdirs()
        }

    private val store: MetadataStore by lazy { MetadataStore(docsDir) }
    private val pinCrypto: PinCryptoCoordinator by lazy { PinCryptoCoordinator(store, DocumentCrypto, docsDir) }

    private val gcMutex = Mutex()
    private val activeWriterCount = AtomicInteger(0)
    private val inFlightOutputPaths = ConcurrentHashMap.newKeySet<String>()

    val hasCorruptedMetadata: Boolean
        get() = store.isMetadataCorrupted || store.isFoldersCorrupted

    val hasTrustedLibraryMetadata: Boolean
        get() = !hasCorruptedMetadata && (!hasUnindexedLibraryFiles || store.hasAnyIndexFile())

    @Volatile
    var failedMigrationDocIds: Set<String> = emptySet()
        private set

    @Volatile
    var pendingPinRecoveryCount: Int = 0
        private set

    @Volatile
    var inconsistentProtectionDocIds: Set<String> = emptySet()
        private set

    @Volatile
    var hasUnindexedLibraryFiles: Boolean = false
        private set

    @Volatile
    var unindexedRecoveryFileCount: Int = 0
        private set

    @Volatile
    var unindexedRecoveryPaths: Set<String> = emptySet()
        private set

    // Package-internal hook strictly for deterministic concurrency regression tests (null in production).
    @Volatile
    internal var onOutputCreatedForTest: (suspend (File) -> Unit)? = null

    private fun uniqueFileStamp(): String {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val shortUuid = UUID.randomUUID().toString().replace("-", "").take(8)
        return "${ts}_$shortUuid"
    }

    private fun displayStamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun isNonEmptyFile(file: File?): Boolean =
        file != null && file.isFile && file.length() > 0L

    private suspend fun refreshUnindexedRecoveryState(): UnindexedRecoveryState {
        val state = store.reconcileUnindexedRecoveryMarker(inFlightOutputPaths.toSet())
        hasUnindexedLibraryFiles = state.hasUnresolvedFiles
        unindexedRecoveryFileCount = state.unresolvedDocumentCount
        unindexedRecoveryPaths = state.unresolvedFilePaths
        return state
    }

    private suspend fun <T> withInFlightOutputs(vararg files: File, block: suspend () -> T): T {
        val paths = files.map { it.absolutePath }
        gcMutex.withLock {
            activeWriterCount.incrementAndGet()
            inFlightOutputPaths.addAll(paths)
        }
        return try {
            block()
        } finally {
            inFlightOutputPaths.removeAll(paths.toSet())
            activeWriterCount.decrementAndGet()
        }
    }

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

    private suspend fun deleteIfUnreferenced(path: String?) {
        if (path.isNullOrBlank()) return
        if (inFlightOutputPaths.contains(path)) return
        if (!store.isFileReferencedByIndexOrBackup(path) && !pinCrypto.journalReferencedPaths().contains(path)) {
            runCatching { File(path).delete() }
        }
    }

    /**
     * Intentionally non-destructive no-op retained for startup/test compatibility.
     * Blind directory-wide orphan deletion is disabled because losing user files when both
     * metadata indexes are absent is unacceptable; only files positively retired by a
     * verified `syncBackup = true` mutation or explicit deletion are ever removed.
     */
    suspend fun cleanupOrphanedFilesIfIdle() = withContext(Dispatchers.IO) {
        // Refresh persistent missing-index marker state without deleting any files on disk.
        refreshUnindexedRecoveryState()
    }

    /**
     * Non-destructive library load: reconciles interrupted PIN transactions, persists/reconciles
     * the missing-index recovery marker, migrates any legacy plaintext locked documents, and
     * returns authoritative metadata without ever deleting or exposing unindexed files from disk.
     */
    suspend fun loadDocuments(): List<ScannedDocument> = withContext(Dispatchers.IO) {
        val reconciliation = pinCrypto.reconcileInterruptedTransactions()
        pendingPinRecoveryCount = reconciliation.pendingCount
        val unindexedState = refreshUnindexedRecoveryState()
        if (!store.hasAnyIndexFile() && unindexedState.hasUnresolvedFiles) {
            // Existing document files lack a trusted index: preserve them untouched, never
            // assume their lock state or expose them, and keep the persistent recovery marker active.
            inconsistentProtectionDocIds = pinCrypto.inconsistentProtectionDocIds(emptyList())
            return@withContext emptyList()
        }
        when (val res = store.readDocuments()) {
            is StorageReadResult.Success -> {
                val report = pinCrypto.migrateLegacyLockedDocuments(res.data)
                failedMigrationDocIds = report.failedDocIds.toSet()
                pendingPinRecoveryCount = pinCrypto.pendingRecoveryCount() + if (store.isBackupSyncPending) 1 else 0
                // Re-read authoritative metadata after migration so concurrent unlocks/deletions
                // are reflected and obsolete pre-migration snapshots are never returned.
                val latest = (store.readDocuments() as? StorageReadResult.Success)?.data ?: res.data
                inconsistentProtectionDocIds = pinCrypto.inconsistentProtectionDocIds(latest)
                // Re-reconcile marker after trusted read (clears marker only if all recorded files are now indexed)
                refreshUnindexedRecoveryState()
                latest
            }
            is StorageReadResult.Corrupted,
            is StorageReadResult.WriteFailed -> {
                inconsistentProtectionDocIds = pinCrypto.inconsistentProtectionDocIds(emptyList())
                emptyList()
            }
        }
    }

    suspend fun retryLegacyEncryptionMigration(): LegacyMigrationReport = withContext(Dispatchers.IO) {
        val reconciliation = pinCrypto.reconcileInterruptedTransactions()
        pendingPinRecoveryCount = reconciliation.pendingCount
        val unindexedState = refreshUnindexedRecoveryState()
        if (!store.hasAnyIndexFile() && unindexedState.hasUnresolvedFiles) {
            inconsistentProtectionDocIds = pinCrypto.inconsistentProtectionDocIds(emptyList())
            return@withContext LegacyMigrationReport(failedDocIds = failedMigrationDocIds.toList())
        }
        when (val res = store.readDocuments()) {
            is StorageReadResult.Success -> {
                val report = pinCrypto.migrateLegacyLockedDocuments(res.data)
                failedMigrationDocIds = report.failedDocIds.toSet()
                pendingPinRecoveryCount = pinCrypto.pendingRecoveryCount() + if (store.isBackupSyncPending) 1 else 0
                val latest = (store.readDocuments() as? StorageReadResult.Success)?.data ?: res.data
                inconsistentProtectionDocIds = pinCrypto.inconsistentProtectionDocIds(latest)
                refreshUnindexedRecoveryState()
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
            val folders = (foldersRes as? StorageReadResult.Success)?.data ?: loadFolders()
            val docs = (docsRes as? StorageReadResult.Success)?.data ?: loadDocuments()
            folders to docs
        }

    /**
     * Deletes ONLY newly created, uncommitted candidate output files positively owned by
     * the current transaction.
     *
     * On a brand-new library with neither `metadata.json` nor `metadata.json.bak`, the
     * conservative missing-index rule returns `null` from [MetadataStore.referencedFilePaths]
     * so pre-existing unindexed files are NEVER deleted. Because callers here pass ONLY
     * fresh UUID-stamped candidate files created by THIS uncommitted call, those owned
     * candidates can be removed safely even when `!store.hasAnyIndexFile()`, while still
     * respecting any existing index reference or PIN recovery journal entry and never
     * touching unrelated pre-existing files on disk.
     */
    private suspend fun cleanupUncommittedOutputs(vararg ownedCandidateFiles: File?) {
        val indexExists = store.hasAnyIndexFile()
        val journalRefs = pinCrypto.journalReferencedPaths()
        ownedCandidateFiles.filterNotNull().forEach { file ->
            val path = file.absolutePath
            if (journalRefs.contains(path)) return@forEach
            if (indexExists && store.isFileReferencedByIndexOrBackup(path)) return@forEach
            runCatching { file.delete() }
        }
    }

    suspend fun findDocumentByStudioSessionId(studioSessionId: String): ScannedDocument? = withContext(Dispatchers.IO) {
        if (studioSessionId.isBlank()) return@withContext null
        val docs = (store.readDocuments() as? StorageReadResult.Success)?.data ?: return@withContext null
        docs.find { it.studioSessionId == studioSessionId && isNonEmptyFile(File(it.pdfPath)) }
    }

    private suspend fun insertDocument(
        name: String,
        pdfFile: File,
        pageCount: Int,
        scanMode: String,
        folderId: String? = null,
        pinHash: String? = null,
        studioSessionId: String? = null
    ): ScannedDocument? {
        val id = UUID.randomUUID().toString()
        val thumbFile = File(docsDir, "thumb_$id.jpg")
        return withInFlightOutputs(pdfFile, thumbFile) {
            var committed = false
            try {
                if (!isNonEmptyFile(pdfFile)) {
                    return@withInFlightOutputs null
                }
                val hasThumb = PdfTools.generateThumbnail(pdfFile, thumbFile) && isNonEmptyFile(thumbFile)
                if (!hasThumb) runCatching { thumbFile.delete() }
                val actualPages = pageCount.takeIf { it > 0 } ?: PdfTools.getPdfPageCount(pdfFile).coerceAtLeast(1)

                if (!pinHash.isNullOrBlank()) {
                    val encrypted = encryptFilesIfLocked(pdfFile, if (hasThumb) thumbFile else null, isLocked = true)
                    val verifiedEncrypted = encrypted &&
                        DocumentCrypto.isEncrypted(pdfFile) &&
                        (!hasThumb || DocumentCrypto.isEncrypted(thumbFile))
                    if (!verifiedEncrypted) {
                        cleanupUncommittedOutputs(pdfFile, thumbFile)
                        return@withInFlightOutputs null
                    }
                }

                onOutputCreatedForTest?.invoke(pdfFile)

                // Re-verify output existence and validity immediately before committing metadata
                if (!isNonEmptyFile(pdfFile)) {
                    cleanupUncommittedOutputs(pdfFile, thumbFile)
                    return@withInFlightOutputs null
                }
                val verifiedThumbPath = if (hasThumb && isNonEmptyFile(thumbFile)) thumbFile.absolutePath else null

                val newDoc = ScannedDocument(
                    id = id,
                    name = name,
                    pdfPath = pdfFile.absolutePath,
                    thumbnailPath = verifiedThumbPath,
                    pageCount = actualPages,
                    createdAt = System.currentTimeMillis(),
                    scanMode = scanMode,
                    fileSizeBytes = pdfFile.length(),
                    folderId = folderId,
                    pinHash = pinHash,
                    studioSessionId = studioSessionId?.ifBlank { null }
                )

                // If both indexes were absent while older unindexed files already sit on disk,
                // persist them in recovery_unindexed.json BEFORE creating a fresh metadata.json
                // (current in-flight pdfFile/thumbFile are excluded automatically).
                if (!store.hasAnyIndexFile()) {
                    refreshUnindexedRecoveryState()
                }

                var alreadyCommitted: ScannedDocument? = null
                val res = store.mutateDocuments(syncBackup = true) { list ->
                    val existing = if (!newDoc.studioSessionId.isNullOrBlank()) {
                        list.find { it.studioSessionId == newDoc.studioSessionId }
                    } else {
                        null
                    }
                    if (existing != null) {
                        alreadyCommitted = existing
                        list
                    } else {
                        listOf(newDoc) + list
                    }
                }
                if (alreadyCommitted != null) {
                    // Idempotent retry: original commit already succeeded; clean up duplicate candidate files
                    cleanupUncommittedOutputs(pdfFile, thumbFile)
                    committed = true
                    alreadyCommitted
                } else if (res is StorageReadResult.Success && isNonEmptyFile(pdfFile)) {
                    committed = true
                    newDoc
                } else {
                    cleanupUncommittedOutputs(pdfFile, thumbFile)
                    null
                }
            } catch (t: Throwable) {
                if (!committed) {
                    cleanupUncommittedOutputs(pdfFile, thumbFile)
                }
                throw t
            }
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

        withInFlightOutputs(tempPdf, finalPdf) {
            val copied = context.contentResolver.openInputStream(sourcePdfUri)?.use { input ->
                FileOutputStream(if (applyTimestamp) tempPdf else finalPdf).use { output ->
                    input.copyTo(output)
                }
                true
            } ?: false

            if (!copied) return@withInFlightOutputs null

            val pages = if (applyTimestamp) {
                val count = try {
                    PdfTools.applyTimestampToPdf(tempPdf, finalPdf)
                } finally {
                    runCatching { tempPdf.delete() }
                }
                count
            } else {
                pageCount
            }

            if (!isNonEmptyFile(finalPdf)) return@withInFlightOutputs null
            insertDocument("BestScan $label", finalPdf, pages, scanMode)
        }
    }

    suspend fun saveIdCardDocument(pageImageUris: List<Uri>): ScannedDocument? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val pdfFile = File(docsDir, "BestScan_ID_$stamp.pdf")
        withInFlightOutputs(pdfFile) {
            if (!PdfTools.createIdCardPdf(context, pageImageUris, pdfFile)) return@withInFlightOutputs null
            insertDocument("ID Card ${displayStamp()}", pdfFile, 1, "ID 2×1")
        }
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
        withInFlightOutputs(pdfFile) {
            val outcome = PdfTools.createPdfFromImages(context, imageUris, pdfFile)
            if (outcome.succeededCount == 0 || !isNonEmptyFile(pdfFile)) {
                runCatching { pdfFile.delete() }
                return@withInFlightOutputs null
            }
            val doc = insertDocument("Images ${displayStamp()}", pdfFile, outcome.totalPages, "IMG→PDF")
                ?: return@withInFlightOutputs null
            DocumentBatchResult(doc, outcome.succeededCount, outcome.failedCount)
        }
    }

    suspend fun importPdfFile(pdfUri: Uri, displayName: String?): ScannedDocument? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val pdfFile = File(docsDir, "BestScan_IMP_$stamp.pdf")
        withInFlightOutputs(pdfFile) {
            val copied = context.contentResolver.openInputStream(pdfUri)?.use { input ->
                FileOutputStream(pdfFile).use { output -> input.copyTo(output) }
                true
            } ?: false
            if (!copied || !isNonEmptyFile(pdfFile)) {
                runCatching { pdfFile.delete() }
                return@withInFlightOutputs null
            }
            val pageCount = PdfTools.getPdfPageCount(pdfFile)
            if (pageCount == 0) {
                runCatching { pdfFile.delete() }
                return@withInFlightOutputs null
            }
            val cleanTitle = displayName?.removeSuffix(".pdf")?.ifBlank { null } ?: "Imported ${displayStamp()}"
            insertDocument(cleanTitle, pdfFile, pageCount, "PDF")
        }
    }

    suspend fun createCollageDocument(imageUris: List<Uri>): ScannedDocument? = withContext(Dispatchers.IO) {
        val stamp = uniqueFileStamp()
        val pdfFile = File(docsDir, "BestScan_Collage_$stamp.pdf")
        withInFlightOutputs(pdfFile) {
            if (!PdfTools.createCollagePdf(context, imageUris, pdfFile)) {
                runCatching { pdfFile.delete() }
                return@withInFlightOutputs null
            }
            insertDocument("Collage ${displayStamp()}", pdfFile, 1, "Collage")
        }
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
            val newThumbFile = File(docsDir, "thumb_${latestDoc.id}_$stamp.jpg")

            withInFlightOutputs(newPdf, newThumbFile) {
                val outcome = withReadablePdf(latestDoc) { readablePdf ->
                    PdfTools.appendImagesToPdf(context, readablePdf, newImageUris, newPdf)
                }
                // Never replace the original PDF when zero new pages were appended successfully
                if (outcome.succeededCount == 0 || outcome.totalPages == 0 || !isNonEmptyFile(newPdf)) {
                    runCatching { newPdf.delete() }
                    return@withInFlightOutputs null
                }

                val hasThumb = PdfTools.generateThumbnail(newPdf, newThumbFile) && isNonEmptyFile(newThumbFile)
                if (latestDoc.isLocked) {
                    val encrypted = encryptFilesIfLocked(newPdf, if (hasThumb) newThumbFile else null, isLocked = true)
                    if (!encrypted) {
                        runCatching { newPdf.delete() }
                        if (hasThumb) runCatching { newThumbFile.delete() }
                        return@withInFlightOutputs null
                    }
                }

                onOutputCreatedForTest?.invoke(newPdf)

                // Re-verify output existence and validity before committing metadata
                if (!isNonEmptyFile(newPdf)) {
                    if (hasThumb) runCatching { newThumbFile.delete() }
                    return@withInFlightOutputs null
                }
                val verifiedThumbPath = if (hasThumb && isNonEmptyFile(newThumbFile)) {
                    newThumbFile.absolutePath
                } else {
                    latestDoc.thumbnailPath
                }

                val updatedDoc = latestDoc.copy(
                    pdfPath = newPdf.absolutePath,
                    thumbnailPath = verifiedThumbPath,
                    pageCount = outcome.totalPages,
                    fileSizeBytes = newPdf.length()
                )
                // Two-phase commit: update BOTH primary and backup before retiring prior generation
                val res = store.mutateDocuments(syncBackup = true) { list ->
                    list.map { if (it.id == latestDoc.id) updatedDoc else it }
                }
                if (res is StorageReadResult.Success && isNonEmptyFile(newPdf)) {
                    if (!res.backupSyncPending) {
                        deleteIfUnreferenced(latestDoc.pdfPath)
                        if (verifiedThumbPath != null && latestDoc.thumbnailPath != null && latestDoc.thumbnailPath != verifiedThumbPath) {
                            deleteIfUnreferenced(latestDoc.thumbnailPath)
                        }
                    }
                    DocumentBatchResult(updatedDoc, outcome.succeededCount, outcome.failedCount)
                } else {
                    cleanupUncommittedOutputs(newPdf, if (hasThumb) newThumbFile else null)
                    null
                }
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
            withInFlightOutputs(pdfFile) {
                val count = withReadablePdf(latestSource) { readablePdf ->
                    PdfTools.applySignatureToPdf(readablePdf, signatureBitmap, targetPageIndex, pdfFile)
                }
                if (count == 0 || !isNonEmptyFile(pdfFile)) {
                    runCatching { pdfFile.delete() }
                    return@withInFlightOutputs null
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
            withInFlightOutputs(pdfFile) {
                val count = withReadablePdf(latestSource) { readablePdf ->
                    PdfTools.applyWatermarkToPdf(readablePdf, watermarkText, pdfFile)
                }
                if (count == 0 || !isNonEmptyFile(pdfFile)) {
                    runCatching { pdfFile.delete() }
                    return@withInFlightOutputs null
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
            val newThumbFile = File(docsDir, "thumb_${latestSource.id}_$stamp.jpg")

            withInFlightOutputs(newPdf, newThumbFile) {
                val count = withReadablePdf(latestSource) { readablePdf ->
                    PdfTools.rebuildPdfWithPageOrder(readablePdf, pageIndices, newPdf)
                }
                if (count == 0 || !isNonEmptyFile(newPdf)) {
                    runCatching { newPdf.delete() }
                    return@withInFlightOutputs null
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
                    val hasThumb = PdfTools.generateThumbnail(newPdf, newThumbFile) && isNonEmptyFile(newThumbFile)
                    if (latestSource.isLocked) {
                        val encrypted = encryptFilesIfLocked(newPdf, if (hasThumb) newThumbFile else null, isLocked = true)
                        if (!encrypted) {
                            runCatching { newPdf.delete() }
                            if (hasThumb) runCatching { newThumbFile.delete() }
                            return@withInFlightOutputs null
                        }
                    }

                    onOutputCreatedForTest?.invoke(newPdf)

                    // Re-verify output existence and validity immediately before commit
                    if (!isNonEmptyFile(newPdf)) {
                        if (hasThumb) runCatching { newThumbFile.delete() }
                        return@withInFlightOutputs null
                    }
                    val verifiedThumbPath = if (hasThumb && isNonEmptyFile(newThumbFile)) {
                        newThumbFile.absolutePath
                    } else {
                        latestSource.thumbnailPath
                    }

                    val updated = latestSource.copy(
                        pdfPath = newPdf.absolutePath,
                        thumbnailPath = verifiedThumbPath,
                        pageCount = count,
                        fileSizeBytes = newPdf.length()
                    )
                    // Two-phase commit: update BOTH primary and backup before retiring prior generation
                    val res = store.mutateDocuments(syncBackup = true) { list ->
                        list.map { if (it.id == latestSource.id) updated else it }
                    }
                    if (res is StorageReadResult.Success && isNonEmptyFile(newPdf)) {
                        if (!res.backupSyncPending) {
                            deleteIfUnreferenced(latestSource.pdfPath)
                            if (verifiedThumbPath != null && latestSource.thumbnailPath != null && latestSource.thumbnailPath != verifiedThumbPath) {
                                deleteIfUnreferenced(latestSource.thumbnailPath)
                            }
                        }
                        updated
                    } else {
                        cleanupUncommittedOutputs(newPdf, if (hasThumb) newThumbFile else null)
                        null
                    }
                }
            }
        }
    }

    suspend fun saveDocumentFromImageFiles(
        title: String,
        imageFiles: List<File>,
        scanMode: String = "PDF",
        applyTimestamp: Boolean = false,
        studioSessionId: String? = null
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        if (imageFiles.isEmpty()) return@withContext null
        if (!studioSessionId.isNullOrBlank()) {
            findDocumentByStudioSessionId(studioSessionId)?.let { return@withContext it }
        }
        val stamp = uniqueFileStamp()
        val pdfFile = File(docsDir, "BestScan_$stamp.pdf")
        withInFlightOutputs(pdfFile) {
            var committed = false
            try {
                val outcome = PdfTools.createPdfFromImageFiles(
                    imageFiles = imageFiles,
                    outputPdf = pdfFile,
                    addTimestamp = applyTimestamp,
                    requireAllPages = true
                )
                val validAllPages = outcome.failedCount == 0 &&
                    outcome.succeededCount == imageFiles.size &&
                    outcome.totalPages == imageFiles.size &&
                    isNonEmptyFile(pdfFile) &&
                    PdfTools.verifyPdfIntegrity(pdfFile, imageFiles.size)
                if (!validAllPages) {
                    cleanupUncommittedOutputs(pdfFile)
                    return@withInFlightOutputs null
                }
                val cleanName = title.trim().ifBlank { "BestScan ${displayStamp()}" }
                val doc = insertDocument(
                    name = cleanName,
                    pdfFile = pdfFile,
                    pageCount = outcome.totalPages,
                    scanMode = scanMode,
                    studioSessionId = studioSessionId
                )
                if (doc != null) {
                    committed = true
                } else {
                    cleanupUncommittedOutputs(pdfFile)
                }
                doc
            } catch (t: Throwable) {
                if (!committed) {
                    cleanupUncommittedOutputs(pdfFile)
                }
                throw t
            }
        }
    }

    suspend fun replaceDocumentFromImageFiles(
        sourceDoc: ScannedDocument,
        imageFiles: List<File>,
        newName: String,
        expectedSourcePdfPath: String? = null,
        expectedSourcePageCount: Int? = null
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        if (imageFiles.isEmpty()) return@withContext null
        pinCrypto.withDocumentLock(sourceDoc.id) {
            val latestSource = (store.readDocuments() as? StorageReadResult.Success)
                ?.data?.find { it.id == sourceDoc.id } ?: return@withDocumentLock null
            if (expectedSourcePdfPath != null && latestSource.pdfPath != expectedSourcePdfPath) {
                return@withDocumentLock null
            }
            if (expectedSourcePageCount != null && latestSource.pageCount != expectedSourcePageCount) {
                return@withDocumentLock null
            }
            val stamp = uniqueFileStamp()
            val newPdf = File(docsDir, "BestScan_Edited_$stamp.pdf")
            val newThumbFile = File(docsDir, "thumb_${latestSource.id}_$stamp.jpg")

            withInFlightOutputs(newPdf, newThumbFile) {
                var committed = false
                try {
                    val outcome = PdfTools.createPdfFromImageFiles(
                        imageFiles = imageFiles,
                        outputPdf = newPdf,
                        addTimestamp = false,
                        requireAllPages = true
                    )
                    val validAllPages = outcome.failedCount == 0 &&
                        outcome.succeededCount == imageFiles.size &&
                        outcome.totalPages == imageFiles.size &&
                        isNonEmptyFile(newPdf) &&
                        PdfTools.verifyPdfIntegrity(newPdf, imageFiles.size)
                    if (!validAllPages) {
                        cleanupUncommittedOutputs(newPdf, newThumbFile)
                        return@withInFlightOutputs null
                    }
                    val committedDoc = commitReplacedDocumentPdf(
                        latestSource = latestSource,
                        newPdf = newPdf,
                        newThumbFile = newThumbFile,
                        pageCount = outcome.totalPages,
                        newName = newName
                    )
                    if (committedDoc != null) {
                        committed = true
                    } else {
                        cleanupUncommittedOutputs(newPdf, newThumbFile)
                    }
                    committedDoc
                } catch (t: Throwable) {
                    if (!committed) {
                        cleanupUncommittedOutputs(newPdf, newThumbFile)
                    }
                    throw t
                }
            }
        }
    }

    /**
     * Saves Studio edits on an existing document while preserving original digital PDF content:
     * - No-op save (same pages, order, zero edits, same title): leaves PDF bytes & metadata untouched.
     * - Rename-only save (same pages, order, zero edits, new title): updates metadata only without rewriting PDF.
     * - Visual edits / page deletion / reorder: imports unchanged pages losslessly via PdfBox
     *   and renders only modified pages, requiring zero failed pages and verified PDF/encryption integrity.
     */
    suspend fun replaceDocumentFromStudioPages(
        sourceDoc: ScannedDocument,
        pages: List<com.bestscan.app.util.StudioPageState>,
        newName: String,
        expectedSourcePdfPath: String? = null,
        expectedSourcePageCount: Int? = null,
        studioSessionId: String? = null
    ): ScannedDocument? = withContext(Dispatchers.IO) {
        if (pages.isEmpty()) return@withContext null
        pinCrypto.withDocumentLock(sourceDoc.id) {
            val latestSource = (store.readDocuments() as? StorageReadResult.Success)
                ?.data?.find { it.id == sourceDoc.id } ?: return@withDocumentLock null
            // Idempotent retry: this Studio session's edit already committed
            if (!studioSessionId.isNullOrBlank() && latestSource.studioSessionId == studioSessionId) {
                return@withDocumentLock latestSource
            }
            if (expectedSourcePdfPath != null && latestSource.pdfPath != expectedSourcePdfPath) {
                return@withDocumentLock null
            }
            if (expectedSourcePageCount != null && latestSource.pageCount != expectedSourcePageCount) {
                return@withDocumentLock null
            }

            val cleanName = newName.trim().ifBlank { latestSource.name }
            val pagesUnchanged = pages.size == latestSource.pageCount &&
                pages.indices.all { i -> pages[i].sourcePageIndex == i && !pages[i].hasVisualEdits }

            if (pagesUnchanged && cleanName == latestSource.name) {
                // Byte-identical no-op save: never rewrite PDF or thumbnail
                return@withDocumentLock latestSource
            }

            if (pagesUnchanged) {
                // Rename-only save: update metadata only, leaving PDF bytes, path, and lock state untouched
                val renamed = latestSource.copy(
                    name = cleanName,
                    studioSessionId = studioSessionId?.ifBlank { null } ?: latestSource.studioSessionId
                )
                val res = store.mutateDocuments(syncBackup = true) { list ->
                    list.map { if (it.id == latestSource.id) renamed else it }
                }
                return@withDocumentLock if (res is StorageReadResult.Success) renamed else null
            }

            val stamp = uniqueFileStamp()
            val newPdf = File(docsDir, "BestScan_Edited_$stamp.pdf")
            val newThumbFile = File(docsDir, "thumb_${latestSource.id}_$stamp.jpg")

            withInFlightOutputs(newPdf, newThumbFile) {
                var committed = false
                try {
                    val outcome = withReadablePdf(latestSource) { readablePdf ->
                        PdfTools.buildEditedPdfPreservingSourcePages(readablePdf, pages, newPdf)
                    }
                    val validAllPages = outcome.failedCount == 0 &&
                        outcome.succeededCount == pages.size &&
                        outcome.totalPages == pages.size &&
                        isNonEmptyFile(newPdf) &&
                        PdfTools.verifyPdfIntegrity(newPdf, pages.size)
                    if (!validAllPages) {
                        cleanupUncommittedOutputs(newPdf, newThumbFile)
                        return@withInFlightOutputs null
                    }
                    val committedDoc = commitReplacedDocumentPdf(
                        latestSource = latestSource,
                        newPdf = newPdf,
                        newThumbFile = newThumbFile,
                        pageCount = outcome.totalPages,
                        newName = cleanName,
                        studioSessionId = studioSessionId
                    )
                    if (committedDoc != null) {
                        committed = true
                    } else {
                        cleanupUncommittedOutputs(newPdf, newThumbFile)
                    }
                    committedDoc
                } catch (t: Throwable) {
                    if (!committed) {
                        cleanupUncommittedOutputs(newPdf, newThumbFile)
                    }
                    throw t
                }
            }
        }
    }

    private suspend fun commitReplacedDocumentPdf(
        latestSource: ScannedDocument,
        newPdf: File,
        newThumbFile: File,
        pageCount: Int,
        newName: String,
        studioSessionId: String? = null
    ): ScannedDocument? {
        val hasThumb = PdfTools.generateThumbnail(newPdf, newThumbFile) && isNonEmptyFile(newThumbFile)
        if (!hasThumb) runCatching { newThumbFile.delete() }

        if (latestSource.isLocked) {
            val encrypted = encryptFilesIfLocked(newPdf, if (hasThumb) newThumbFile else null, isLocked = true)
            val verifiedEncrypted = encrypted &&
                DocumentCrypto.isEncrypted(newPdf) &&
                (!hasThumb || DocumentCrypto.isEncrypted(newThumbFile))
            if (!verifiedEncrypted) {
                cleanupUncommittedOutputs(newPdf, newThumbFile)
                return null
            }
        }

        onOutputCreatedForTest?.invoke(newPdf)

        if (!isNonEmptyFile(newPdf)) {
            cleanupUncommittedOutputs(newPdf, newThumbFile)
            return null
        }
        val verifiedThumbPath = if (hasThumb && isNonEmptyFile(newThumbFile)) {
            newThumbFile.absolutePath
        } else {
            latestSource.thumbnailPath
        }

        val cleanName = newName.trim().ifBlank { latestSource.name }
        val updated = latestSource.copy(
            name = cleanName,
            pdfPath = newPdf.absolutePath,
            thumbnailPath = verifiedThumbPath,
            pageCount = pageCount,
            fileSizeBytes = newPdf.length(),
            studioSessionId = studioSessionId?.ifBlank { null } ?: latestSource.studioSessionId
        )
        val res = store.mutateDocuments(syncBackup = true) { list ->
            list.map { if (it.id == latestSource.id) updated else it }
        }
        return if (res is StorageReadResult.Success && isNonEmptyFile(newPdf)) {
            if (!res.backupSyncPending) {
                deleteIfUnreferenced(latestSource.pdfPath)
                if (verifiedThumbPath != null && latestSource.thumbnailPath != null && latestSource.thumbnailPath != verifiedThumbPath) {
                    deleteIfUnreferenced(latestSource.thumbnailPath)
                }
            }
            updated
        } else {
            cleanupUncommittedOutputs(newPdf, newThumbFile)
            null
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
            withInFlightOutputs(pdfFile) {
                val tempDecrypted = mutableListOf<File>()
                try {
                    val readableFiles = latestDocs.map { doc ->
                        val (file, isTemp) = DocumentCrypto.prepareReadableFile(context, File(doc.pdfPath), "pdf")
                        if (isTemp) tempDecrypted.add(file)
                        file
                    }
                    val totalPages = PdfTools.mergePdfFiles(readableFiles, pdfFile)
                    if (totalPages == 0 || !isNonEmptyFile(pdfFile)) {
                        runCatching { pdfFile.delete() }
                        return@withInFlightOutputs null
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
    }

    private suspend fun toMutationResultAfterLockRelease(
        res: StorageReadResult<List<ScannedDocument>>
    ): RepositoryMutationResult = when (res) {
        is StorageReadResult.Success -> RepositoryMutationResult.Success(
            documents = res.data,
            backupSyncPending = res.backupSyncPending
        )
        is StorageReadResult.WriteFailed -> RepositoryMutationResult.Failure(
            documents = loadDocuments(),
            isLowStorage = res.isLowStorage,
            isMetadataCorrupted = store.isMetadataCorrupted
        )
        is StorageReadResult.Corrupted -> RepositoryMutationResult.Failure(
            documents = loadDocuments(),
            isLowStorage = false,
            isMetadataCorrupted = true
        )
    }

    suspend fun renameDocumentResult(id: String, newName: String): RepositoryMutationResult =
        withContext(Dispatchers.IO) {
            val res = pinCrypto.withDocumentLock(id) {
                store.mutateDocuments { list ->
                    list.map { if (it.id == id) it.copy(name = newName.trim()) else it }
                }
            }
            // Lock is released BEFORE any reload on failure to prevent Mutex deadlock
            toMutationResultAfterLockRelease(res)
        }

    suspend fun renameDocument(id: String, newName: String): List<ScannedDocument> =
        when (val res = renameDocumentResult(id, newName)) {
            is RepositoryMutationResult.Success -> res.documents
            is RepositoryMutationResult.Failure -> res.documents
        }

    suspend fun moveDocumentsToFolderResult(ids: Set<String>, folderId: String?): RepositoryMutationResult =
        withContext(Dispatchers.IO) {
            val res = pinCrypto.withDocumentLocks(ids) {
                store.mutateDocuments { list ->
                    list.map { if (ids.contains(it.id)) it.copy(folderId = folderId) else it }
                }
            }
            toMutationResultAfterLockRelease(res)
        }

    suspend fun moveDocumentsToFolder(ids: Set<String>, folderId: String?): List<ScannedDocument> =
        when (val res = moveDocumentsToFolderResult(ids, folderId)) {
            is RepositoryMutationResult.Success -> res.documents
            is RepositoryMutationResult.Failure -> res.documents
        }

    suspend fun updateDocumentTagsResult(id: String, tags: List<String>): RepositoryMutationResult =
        withContext(Dispatchers.IO) {
            val res = pinCrypto.withDocumentLock(id) {
                store.mutateDocuments { list ->
                    list.map { if (it.id == id) it.copy(tags = tags) else it }
                }
            }
            toMutationResultAfterLockRelease(res)
        }

    suspend fun updateDocumentTags(id: String, tags: List<String>): List<ScannedDocument> =
        when (val res = updateDocumentTagsResult(id, tags)) {
            is RepositoryMutationResult.Success -> res.documents
            is RepositoryMutationResult.Failure -> res.documents
        }

    suspend fun updateDocumentPin(id: String, rawPin: String?): PinUpdateResult =
        withContext(Dispatchers.IO) {
            val result = pinCrypto.updateDocumentPin(id, rawPin)
            pendingPinRecoveryCount = pinCrypto.pendingRecoveryCount() + if (store.isBackupSyncPending) 1 else 0
            val docsAfter = when (result) {
                is PinUpdateResult.Success -> result.documents
                is PinUpdateResult.Failure -> result.documents
            }
            inconsistentProtectionDocIds = pinCrypto.inconsistentProtectionDocIds(docsAfter)
            result
        }

    suspend fun deleteDocumentsResult(ids: Set<String>): RepositoryMutationResult =
        withContext(Dispatchers.IO) {
            val res = pinCrypto.withDocumentLocks(ids) {
                var toDelete: List<ScannedDocument> = emptyList()
                // Two-phase commit: synchronize backup on intentional deletion so later recovery never resurrects deleted docs
                val mutation = store.mutateDocuments(syncBackup = true) { list ->
                    toDelete = list.filter { ids.contains(it.id) }
                    list.filterNot { ids.contains(it.id) }
                }
                if (mutation is StorageReadResult.Success && !mutation.backupSyncPending) {
                    toDelete.forEach { target ->
                        deleteIfUnreferenced(target.pdfPath)
                        deleteIfUnreferenced(target.thumbnailPath)
                    }
                    failedMigrationDocIds = failedMigrationDocIds - ids
                    inconsistentProtectionDocIds = pinCrypto.inconsistentProtectionDocIds(mutation.data)
                }
                mutation
            }
            // Lock is released BEFORE any reload on failure to prevent Mutex deadlock
            toMutationResultAfterLockRelease(res)
        }

    suspend fun deleteDocuments(ids: Set<String>): List<ScannedDocument> =
        when (val res = deleteDocumentsResult(ids)) {
            is RepositoryMutationResult.Success -> res.documents
            is RepositoryMutationResult.Failure -> res.documents
        }
}
