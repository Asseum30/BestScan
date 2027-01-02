package com.bestscan.app.data

import com.bestscan.app.model.DocumentFolder
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.PinManager
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

class StorageCorruptedException(message: String, cause: Throwable? = null) : IOException(message, cause)

sealed class StorageReadResult<out T> {
    data class Success<T>(
        val data: T,
        val recoveredFromBackup: Boolean = false,
        val backupSyncPending: Boolean = false
    ) : StorageReadResult<T>()

    data class Corrupted(val fileName: String, val cause: Throwable) : StorageReadResult<Nothing>()

    data class WriteFailed(
        val fileName: String,
        val cause: Throwable,
        val isLowStorage: Boolean = false
    ) : StorageReadResult<Nothing>()
}

data class UnindexedRecoveryState(
    val hasUnresolvedFiles: Boolean = false,
    val unresolvedFilePaths: Set<String> = emptySet(),
    val unresolvedDocumentCount: Int = 0
)

/**
 * Crash-safe, concurrency-safe JSON store for BestScan metadata and folders:
 * - Serializes all read/write/modify operations with a Kotlin Mutex.
 * - Uses atomic temp-file + fsync + safe rename writes, keeping a verified `.bak` backup.
 * - For `syncBackup = true` commits (page replacement, append, delete, PIN state transitions),
 *   uses a recoverable two-phase commit protocol:
 *     1. Stage, fsync, and validate BOTH `metadata.json.tmp` and `metadata.json.bak.tmp` BEFORE
 *        modifying either live file (so disk-full or temp-write failures abort cleanly without
 *        mutating the active index).
 *     2. Swap primary, then swap backup; if backup swap still fails, attempts to roll back primary
 *        to its previous verified bytes; if rollback cannot complete, marks a durable pending
 *        backup-sync state and returns `Success(backupSyncPending = true)` instead of falsely
 *        reporting a failure for an applied change.
 *     3. On restart, finishes any interrupted backup swap / pending repair automatically.
 * - Automatically recovers from `.bak` if primary is missing or damaged WITHOUT overwriting
 *   the valid `.bak` with corrupted primary data (supports repeated consecutive recoveries).
 * - Refuses to overwrite primary/backup files if both fail to parse, preventing total data loss.
 * - Persists an atomic `recovery_unindexed.json` marker whenever existing document files are
 *   detected with both primary and backup indexes absent, preserving the recovery state across
 *   subsequent restarts and future healthy document writes until verified resolution.
 */
class MetadataStore(private val baseDir: File) {

    private val mutex = Mutex()

    private val metadataFile: File get() = File(baseDir, "metadata.json")
    private val metadataBackup: File get() = File(baseDir, "metadata.json.bak")
    private val metadataSyncMarker: File get() = File(baseDir, "metadata.sync.pending")
    private val unindexedRecoveryMarker: File get() = File(baseDir, "recovery_unindexed.json")
    private val foldersFile: File get() = File(baseDir, "folders.json")
    private val foldersBackup: File get() = File(baseDir, "folders.json.bak")

    @Volatile
    var isMetadataCorrupted: Boolean = false
        private set

    @Volatile
    var isFoldersCorrupted: Boolean = false
        private set

    @Volatile
    var isBackupSyncPending: Boolean = false
        private set

    suspend fun readDocuments(): StorageReadResult<List<ScannedDocument>> = mutex.withLock {
        readDocumentsLocked()
    }

    suspend fun syncBackupToPrimary(): Boolean = mutex.withLock {
        syncBackupToPrimaryLocked()
    }

    suspend fun mutateDocuments(
        syncBackup: Boolean = false,
        transform: (List<ScannedDocument>) -> List<ScannedDocument>
    ): StorageReadResult<List<ScannedDocument>> = mutex.withLock {
        if (isMetadataCorrupted) {
            return@withLock StorageReadResult.Corrupted(
                metadataFile.name,
                StorageCorruptedException("Refusing to overwrite corrupted ${metadataFile.name}")
            )
        }
        when (val loaded = readDocumentsLocked()) {
            is StorageReadResult.Corrupted -> loaded
            is StorageReadResult.WriteFailed -> loaded
            is StorageReadResult.Success -> {
                val updated = transform(loaded.data).sortedByDescending { it.createdAt }
                val serialized = serializeDocuments(updated)
                try {
                    if (syncBackup) {
                        val backupPending = writePrimaryAndBackupTwoPhase(
                            primary = metadataFile,
                            backup = metadataBackup,
                            syncMarker = metadataSyncMarker,
                            content = serialized
                        ) { parseDocuments(it) }
                        isBackupSyncPending = backupPending
                        StorageReadResult.Success(
                            data = updated,
                            recoveredFromBackup = loaded.recoveredFromBackup,
                            backupSyncPending = backupPending
                        )
                    } else {
                        val primaryValidForBackup = !loaded.recoveredFromBackup && isValidJsonArray(metadataFile)
                        if (primaryValidForBackup) {
                            writeAtomicallyWithBackup(metadataFile, metadataBackup, serialized)
                        } else {
                            writeAtomicallyOnly(metadataFile, serialized) { parseDocuments(it) }
                        }
                        StorageReadResult.Success(
                            data = updated,
                            recoveredFromBackup = loaded.recoveredFromBackup,
                            backupSyncPending = isBackupSyncPending
                        )
                    }
                } catch (e: IOException) {
                    StorageReadResult.WriteFailed(
                        fileName = metadataFile.name,
                        cause = e,
                        isLowStorage = isLowStorageError(e)
                    )
                }
            }
        }
    }

    /**
     * Returns true if either `metadata.json` or `metadata.json.bak` exists on disk.
     */
    fun hasAnyIndexFile(): Boolean = metadataFile.exists() || metadataBackup.exists()

    /**
     * Detects, persists, and reconciles unindexed document files when both `metadata.json` and
     * `metadata.json.bak` are missing. The resulting `recovery_unindexed.json` marker persists
     * across restarts, process death, and future healthy document creation until every recorded
     * file is either referenced by a verified index or no longer exists on disk.
     */
    suspend fun reconcileUnindexedRecoveryMarker(
        inFlightPaths: Set<String> = emptySet()
    ): UnindexedRecoveryState = mutex.withLock {
        val markerExists = unindexedRecoveryMarker.isFile
        val existingRecorded: Set<String>? = if (markerExists) {
            readUnindexedMarkerPathsLocked()
        } else {
            emptySet()
        }

        // Fail-safe: if the marker file exists on disk but is corrupted/unreadable, keep recovery active
        if (existingRecorded == null) {
            val fallbackCount = scanDocumentArtifactsOnDiskLocked(inFlightPaths)
                .count { it.lowercase().endsWith(".pdf") }
                .coerceAtLeast(1)
            return@withLock UnindexedRecoveryState(
                hasUnresolvedFiles = true,
                unresolvedFilePaths = emptySet(),
                unresolvedDocumentCount = fallbackCount
            )
        }

        val combined = LinkedHashSet<String>(existingRecorded)
        if (!hasAnyIndexFile()) {
            combined.addAll(scanDocumentArtifactsOnDiskLocked(inFlightPaths))
        }

        if (combined.isEmpty()) {
            if (markerExists) {
                runCatching { unindexedRecoveryMarker.delete() }
            }
            return@withLock UnindexedRecoveryState()
        }

        val trustedRefs = if (hasAnyIndexFile()) collectReferencedPathsLocked() else null
        val remaining = combined.filterTo(LinkedHashSet()) { path ->
            val file = File(path)
            file.isFile && (trustedRefs == null || !trustedRefs.contains(path))
        }

        if (remaining.isEmpty()) {
            // Verified resolution: every previously unindexed file is now indexed or gone.
            if (markerExists) {
                runCatching { unindexedRecoveryMarker.delete() }
            }
            return@withLock UnindexedRecoveryState()
        }

        if (!markerExists || remaining != existingRecorded) {
            writeUnindexedMarkerSafelyLocked(remaining)
        }

        val pdfCount = remaining.count { it.lowercase().endsWith(".pdf") }
        val docCount = if (pdfCount > 0) pdfCount else remaining.size
        UnindexedRecoveryState(
            hasUnresolvedFiles = true,
            unresolvedFilePaths = remaining.toSet(),
            unresolvedDocumentCount = docCount
        )
    }

    private fun scanDocumentArtifactsOnDiskLocked(inFlightPaths: Set<String>): Set<String> {
        val files = baseDir.listFiles() ?: return emptySet()
        val found = LinkedHashSet<String>()
        for (file in files) {
            if (!file.isFile || inFlightPaths.contains(file.absolutePath)) continue
            val lower = file.name.lowercase()
            if (lower.endsWith(".tmp")) continue
            val isDocArtifact = lower.endsWith(".pdf") ||
                (lower.startsWith("thumb_") && lower.endsWith(".jpg")) ||
                (lower.startsWith("pin_tx_") && lower.endsWith(".json"))
            if (isDocArtifact) {
                found.add(file.absolutePath)
            }
        }
        return found
    }

    private fun readUnindexedMarkerPathsLocked(): Set<String>? = try {
        val obj = JSONObject(unindexedRecoveryMarker.readText(Charsets.UTF_8))
        val array = obj.getJSONArray("files")
        val set = LinkedHashSet<String>(array.length())
        for (i in 0 until array.length()) {
            val path = array.optString(i, "")
            if (path.isNotBlank()) set.add(path)
        }
        set
    } catch (_: Exception) {
        null
    }

    private fun writeUnindexedMarkerSafelyLocked(paths: Set<String>) {
        runCatching {
            if (!baseDir.exists() && !baseDir.mkdirs()) return
            val payload = JSONObject().apply {
                put("version", 1)
                put("updatedAt", System.currentTimeMillis())
                put("files", JSONArray(paths.sorted()))
            }.toString()
            val tmp = File(baseDir, "${unindexedRecoveryMarker.name}.tmp")
            try {
                writeAndSync(tmp, payload.toByteArray(Charsets.UTF_8))
                // Verify round-trip parse before swapping into place
                JSONObject(tmp.readText(Charsets.UTF_8)).getJSONArray("files")
                replaceAtomically(tmp, unindexedRecoveryMarker)
            } finally {
                if (tmp.isFile) runCatching { tmp.delete() }
            }
        }
    }

    /**
     * Returns true if [filePath] is referenced by `metadata.json`, `metadata.json.bak`, or
     * `recovery_unindexed.json`, or conservatively returns true if no trusted index exists,
     * either existing file cannot be parsed cleanly, or a backup sync repair is still pending.
     * Callers MUST verify this returns false before deleting replaced PDF/thumbnail generations.
     */
    suspend fun isFileReferencedByIndexOrBackup(filePath: String): Boolean = mutex.withLock {
        if (isBackupSyncPending || metadataSyncMarker.exists()) return@withLock true
        if (unindexedRecoveryMarker.isFile) {
            val recorded = readUnindexedMarkerPathsLocked() ?: return@withLock true
            if (recorded.contains(filePath)) return@withLock true
        }
        val refs = collectReferencedPathsLocked() ?: return@withLock true
        refs.contains(filePath)
    }

    /**
     * Returns the set of all PDF and thumbnail paths referenced by `metadata.json` and `metadata.json.bak`,
     * or null if BOTH index files are missing, either existing index file is corrupted/unreadable,
     * or a backup sync is pending.
     */
    suspend fun referencedFilePaths(): Set<String>? = mutex.withLock {
        if (isBackupSyncPending || metadataSyncMarker.exists()) return@withLock null
        val refs = collectReferencedPathsLocked() ?: return@withLock null
        if (unindexedRecoveryMarker.isFile) {
            val recorded = readUnindexedMarkerPathsLocked() ?: return@withLock null
            return@withLock refs + recorded
        }
        refs
    }

    private fun collectReferencedPathsLocked(): Set<String>? {
        val existingIndexes = listOf(metadataFile, metadataBackup).filter { it.exists() }
        if (existingIndexes.isEmpty()) {
            // Neither primary nor backup index exists: never return an empty set that could
            // be mistaken for an empty library and trigger destructive deletion of user files.
            return null
        }
        val refs = HashSet<String>()
        for (file in existingIndexes) {
            try {
                val array = JSONArray(file.readText(Charsets.UTF_8))
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val pdfPath = obj.optString("pdfPath", "")
                    if (pdfPath.isNotEmpty()) refs.add(pdfPath)
                    val thumbPath = obj.optString("thumbnailPath", "")
                    if (thumbPath.isNotEmpty()) refs.add(thumbPath)
                }
            } catch (_: Exception) {
                return null
            }
        }
        return refs
    }

    suspend fun readFolders(): StorageReadResult<List<DocumentFolder>> = mutex.withLock {
        readFoldersLocked()
    }

    suspend fun mutateFolders(
        transform: (List<DocumentFolder>) -> List<DocumentFolder>
    ): StorageReadResult<List<DocumentFolder>> = mutex.withLock {
        if (isFoldersCorrupted) {
            return@withLock StorageReadResult.Corrupted(
                foldersFile.name,
                StorageCorruptedException("Refusing to overwrite corrupted ${foldersFile.name}")
            )
        }
        when (val loaded = readFoldersLocked()) {
            is StorageReadResult.Corrupted -> loaded
            is StorageReadResult.WriteFailed -> loaded
            is StorageReadResult.Success -> {
                val updated = transform(loaded.data).sortedByDescending { it.createdAt }
                val serialized = serializeFolders(updated)
                try {
                    val primaryValidForBackup = !loaded.recoveredFromBackup && isValidJsonArray(foldersFile)
                    if (primaryValidForBackup) {
                        writeAtomicallyWithBackup(foldersFile, foldersBackup, serialized)
                    } else {
                        writeAtomicallyOnly(foldersFile, serialized) { parseFolders(it) }
                    }
                    StorageReadResult.Success(updated, loaded.recoveredFromBackup)
                } catch (e: IOException) {
                    StorageReadResult.WriteFailed(
                        fileName = foldersFile.name,
                        cause = e,
                        isLowStorage = isLowStorageError(e)
                    )
                }
            }
        }
    }

    private fun readDocumentsLocked(): StorageReadResult<List<ScannedDocument>> {
        // Complete any interrupted two-phase backup synchronization left by a crash between
        // primary swap and backup swap before serving reads.
        finishPendingBackupSyncIfPossibleLocked()

        val rawResult = readWithBackupFallback(metadataFile, metadataBackup) { raw ->
            parseDocuments(raw)
        }
        return when (rawResult) {
            is StorageReadResult.Corrupted -> {
                isMetadataCorrupted = true
                rawResult
            }
            is StorageReadResult.WriteFailed -> rawResult
            is StorageReadResult.Success -> {
                isMetadataCorrupted = false
                val (docs, migratedLegacyPin) = rawResult.data
                val sorted = docs.sortedByDescending { it.createdAt }
                val serialized = serializeDocuments(sorted)
                if (migratedLegacyPin) {
                    // Write hashed metadata atomically and verify it first, then remove .bak so no plaintext pinCode remains.
                    try {
                        writeAtomicallyOnly(metadataFile, serialized) { parseDocuments(it) }
                        deleteBackupArtifacts(metadataBackup)
                        runCatching { if (metadataSyncMarker.isFile) metadataSyncMarker.delete() }
                        isBackupSyncPending = false
                    } catch (_: IOException) {
                        // Leave existing files untouched so migration can safely retry on next read.
                    }
                } else {
                    if (rawResult.recoveredFromBackup) {
                        // Restore ONLY primary from verified backup — NEVER overwrite the valid backup with corrupted primary.
                        try {
                            writeAtomicallyOnly(metadataFile, serialized) { parseDocuments(it) }
                        } catch (_: IOException) {
                            // Interrupted/failed recovery write: preserve the last known-good backup for future recovery.
                        }
                    }
                    // Scrub any pre-existing backup left over from an earlier migration containing plaintext pinCode
                    if (backupContainsLegacyPlainPin(metadataBackup) && isValidJsonArray(metadataFile)) {
                        deleteBackupArtifacts(metadataBackup)
                    }
                }
                StorageReadResult.Success(
                    data = sorted,
                    recoveredFromBackup = rawResult.recoveredFromBackup,
                    backupSyncPending = isBackupSyncPending
                )
            }
        }
    }

    private fun finishPendingBackupSyncIfPossibleLocked() {
        val bakTmp = File(baseDir, "${metadataBackup.name}.tmp")
        val hasPendingMarker = metadataSyncMarker.isFile
        val hasMatchingStagedBackup = bakTmp.isFile && metadataFile.isFile && runCatching {
            val primaryBytes = metadataFile.readBytes()
            val stagedBytes = bakTmp.readBytes()
            primaryBytes.isNotEmpty() && primaryBytes.contentEquals(stagedBytes)
        }.getOrDefault(false)

        if (!hasPendingMarker && !hasMatchingStagedBackup) {
            isBackupSyncPending = false
            return
        }

        if (hasMatchingStagedBackup) {
            val swapped = runCatching {
                JSONArray(bakTmp.readText(Charsets.UTF_8))
                replaceAtomically(bakTmp, metadataBackup)
                true
            }.getOrDefault(false)
            if (swapped) {
                runCatching { if (metadataSyncMarker.isFile) metadataSyncMarker.delete() }
                isBackupSyncPending = false
                return
            }
        }

        if (hasPendingMarker) {
            val synced = syncBackupToPrimaryLocked()
            isBackupSyncPending = !synced
        }
    }

    private fun syncBackupToPrimaryLocked(): Boolean {
        if (!metadataFile.isFile) return false
        return try {
            val text = metadataFile.readText(Charsets.UTF_8)
            parseDocuments(text)
            writeAtomicallyOnly(metadataBackup, text) { parseDocuments(it) }
            runCatching { if (metadataSyncMarker.isFile) metadataSyncMarker.delete() }
            isBackupSyncPending = false
            true
        } catch (_: Exception) {
            isBackupSyncPending = metadataSyncMarker.isFile
            false
        }
    }

    private fun readFoldersLocked(): StorageReadResult<List<DocumentFolder>> {
        val rawResult = readWithBackupFallback(foldersFile, foldersBackup) { raw ->
            parseFolders(raw)
        }
        return when (rawResult) {
            is StorageReadResult.Corrupted -> {
                isFoldersCorrupted = true
                rawResult
            }
            is StorageReadResult.WriteFailed -> rawResult
            is StorageReadResult.Success -> {
                isFoldersCorrupted = false
                val sorted = rawResult.data.sortedByDescending { it.createdAt }
                if (rawResult.recoveredFromBackup) {
                    // Restore ONLY primary from verified backup — preserve the last known-good backup.
                    try {
                        writeAtomicallyOnly(foldersFile, serializeFolders(sorted)) { parseFolders(it) }
                    } catch (_: IOException) {
                        // Interrupted/failed recovery write: keep backup intact for subsequent recovery.
                    }
                }
                StorageReadResult.Success(sorted, rawResult.recoveredFromBackup)
            }
        }
    }

    private fun <T> readWithBackupFallback(
        primary: File,
        backup: File,
        parser: (String) -> T
    ): StorageReadResult<T> {
        if (!primary.exists() && !backup.exists()) {
            return StorageReadResult.Success(parser("[]"), recoveredFromBackup = false)
        }

        var primaryError: Throwable? = null
        if (primary.exists()) {
            try {
                return StorageReadResult.Success(parser(primary.readText(Charsets.UTF_8)), recoveredFromBackup = false)
            } catch (e: Exception) {
                primaryError = e
            }
        }

        if (backup.exists()) {
            try {
                val parsed = parser(backup.readText(Charsets.UTF_8))
                return StorageReadResult.Success(parsed, recoveredFromBackup = true)
            } catch (backupError: Exception) {
                return StorageReadResult.Corrupted(primary.name, primaryError ?: backupError)
            }
        }

        return StorageReadResult.Corrupted(
            primary.name,
            primaryError ?: IOException("Failed to read ${primary.name}")
        )
    }

    private fun isValidJsonArray(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() == 0L) return false
        return try {
            JSONArray(file.readText(Charsets.UTF_8))
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Two-phase recoverable commit for synchronized primary + backup updates.
     *
     * Phase 1 (Stage): Write, fsync, and validate BOTH `${primary.name}.tmp` and `${backup.name}.tmp`
     *   before modifying either live file. If either write fails (disk full, blocked temp path, etc.),
     *   abort with [IOException] leaving BOTH live files completely untouched.
     * Phase 2 (Commit): Swap primary, then swap backup. If backup swap unexpectedly fails after
     *   primary already swapped, attempt to restore primary to its prior verified bytes; if restore
     *   succeeds, throw [IOException]; if restore cannot complete, persist [syncMarker] and return
     *   `true` (`backupSyncPending = true`) so the caller knows the change IS applied and recovery
     *   will converge the backup on restart.
     */
    private fun writePrimaryAndBackupTwoPhase(
        primary: File,
        backup: File,
        syncMarker: File,
        content: String,
        validator: (String) -> Unit
    ): Boolean {
        if (!baseDir.exists() && !baseDir.mkdirs()) {
            throw IOException("Cannot create metadata directory ${baseDir.absolutePath}")
        }
        val bytes = content.toByteArray(Charsets.UTF_8)
        val primaryTmp = File(baseDir, "${primary.name}.tmp")
        val backupTmp = File(baseDir, "${backup.name}.tmp")

        if (primaryTmp.exists() && !primaryTmp.isFile) {
            throw IOException("Primary temp path is blocked: ${primaryTmp.name}")
        }
        if (backupTmp.exists() && !backupTmp.isFile) {
            throw IOException("Backup temp path is blocked: ${backupTmp.name}")
        }
        if (backup.exists() && !backup.isFile) {
            throw IOException("Backup destination is blocked: ${backup.name}")
        }

        val previousPrimaryBytes: ByteArray? = if (primary.isFile && isValidJsonArray(primary)) {
            runCatching { primary.readBytes() }.getOrNull()
        } else {
            null
        }

        // Phase 1: stage & validate BOTH temp files before touching either live file
        var stagedBoth = false
        try {
            writeAndSync(primaryTmp, bytes)
            validator(primaryTmp.readText(Charsets.UTF_8))

            writeAndSync(backupTmp, bytes)
            validator(backupTmp.readText(Charsets.UTF_8))

            stagedBoth = true
        } catch (e: IOException) {
            if (primaryTmp.isFile) runCatching { primaryTmp.delete() }
            if (backupTmp.isFile) runCatching { backupTmp.delete() }
            throw e
        } catch (e: Exception) {
            if (primaryTmp.isFile) runCatching { primaryTmp.delete() }
            if (backupTmp.isFile) runCatching { backupTmp.delete() }
            throw IOException("Validation failed during two-phase metadata staging", e)
        }

        if (!stagedBoth) {
            throw IOException("Metadata staging did not complete")
        }

        // Phase 2A: commit primary atomically
        try {
            replaceAtomically(primaryTmp, primary)
        } catch (e: IOException) {
            if (primaryTmp.isFile) runCatching { primaryTmp.delete() }
            if (backupTmp.isFile) runCatching { backupTmp.delete() }
            throw e
        }

        // Phase 2B: commit backup atomically
        return try {
            replaceAtomically(backupTmp, backup)
            runCatching { if (syncMarker.isFile) syncMarker.delete() }
            false // backup synced cleanly
        } catch (backupError: IOException) {
            if (backupTmp.isFile) runCatching { backupTmp.delete() }
            // Attempt to roll primary back to previous state so failure is atomic if possible
            val rolledBackPrimary = if (previousPrimaryBytes != null) {
                runCatching {
                    val rollbackTmp = File(baseDir, "${primary.name}.${UUID.randomUUID().toString().take(8)}.rb.tmp")
                    try {
                        writeAndSync(rollbackTmp, previousPrimaryBytes)
                        validator(rollbackTmp.readText(Charsets.UTF_8))
                        replaceAtomically(rollbackTmp, primary)
                        true
                    } finally {
                        if (rollbackTmp.isFile) runCatching { rollbackTmp.delete() }
                    }
                }.getOrDefault(false)
            } else {
                false
            }

            if (rolledBackPrimary) {
                throw backupError
            }

            // Primary remains committed to the new state; persist a durable pending-sync marker
            // and report committed state with backupSyncPending = true (never silently apply + report failure).
            runCatching { writeAndSync(syncMarker, "pending".toByteArray(Charsets.UTF_8)) }
            true
        }
    }

    private fun writeAtomicallyWithBackup(target: File, backup: File, content: String) {
        if (!baseDir.exists() && !baseDir.mkdirs()) {
            throw IOException("Cannot create metadata directory ${baseDir.absolutePath}")
        }

        // 1. Write and fsync new primary to temp file FIRST, so if disk is full or temp fails,
        //    we have not even touched the existing valid primary or backup.
        val tmp = File(baseDir, "${target.name}.tmp")
        try {
            writeAndSync(tmp, content.toByteArray(Charsets.UTF_8))
            // Validate newly written content before touching primary or backup
            JSONArray(tmp.readText(Charsets.UTF_8))

            // 2. Snapshot current valid primary into backup atomically before swapping primary
            if (target.exists() && target.isFile && target.length() > 0L && isValidJsonArray(target)) {
                val bakTmp = File(baseDir, "${backup.name}.tmp")
                try {
                    writeAndSync(bakTmp, target.readBytes())
                    replaceAtomically(bakTmp, backup)
                } finally {
                    if (bakTmp.exists() && bakTmp.isFile) runCatching { bakTmp.delete() }
                }
            }

            // 3. Atomically replace primary with validated temp file
            replaceAtomically(tmp, target)
        } finally {
            if (tmp.exists() && tmp.isFile) runCatching { tmp.delete() }
        }
    }

    private fun writeAtomicallyOnly(
        target: File,
        content: String,
        validator: ((String) -> Unit)? = null
    ) {
        if (!baseDir.exists() && !baseDir.mkdirs()) {
            throw IOException("Cannot create metadata directory ${baseDir.absolutePath}")
        }
        val tmp = File(baseDir, "${target.name}.tmp")
        try {
            writeAndSync(tmp, content.toByteArray(Charsets.UTF_8))
            val written = tmp.readText(Charsets.UTF_8)
            if (validator != null) {
                validator(written)
            } else {
                JSONArray(written)
            }
            replaceAtomically(tmp, target)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("Validation failed for ${target.name}", e)
        } finally {
            if (tmp.exists() && tmp.isFile) runCatching { tmp.delete() }
        }
    }

    private fun deleteBackupArtifacts(backup: File) {
        runCatching { if (backup.exists() && backup.isFile) backup.delete() }
        val bakTmp = File(baseDir, "${backup.name}.tmp")
        runCatching { if (bakTmp.exists() && bakTmp.isFile) bakTmp.delete() }
    }

    private fun backupContainsLegacyPlainPin(backup: File): Boolean {
        if (!backup.exists() || !backup.isFile) return false
        return runCatching {
            val raw = backup.readText(Charsets.UTF_8)
            val array = JSONArray(raw)
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                if (obj.optString("pinCode", "").isNotEmpty()) return@runCatching true
            }
            false
        }.getOrDefault(false)
    }

    private fun writeAndSync(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
    }

    private fun replaceAtomically(source: File, destination: File) {
        if (source.renameTo(destination)) return

        // Safe fallback: preserve existing destination via temporary backup before moving source into place
        val swapBackup = File(baseDir, "${destination.name}.${UUID.randomUUID().toString().take(8)}.orig.tmp")
        if (destination.exists()) {
            if (!destination.renameTo(swapBackup)) {
                throw IOException("Failed to preserve ${destination.name} before replacement")
            }
        }
        if (!source.renameTo(destination)) {
            if (swapBackup.exists()) {
                swapBackup.renameTo(destination)
            }
            throw IOException("Failed to rename ${source.name} to ${destination.name}")
        }
        if (swapBackup.exists()) {
            runCatching { swapBackup.delete() }
        }
    }

    private fun parseDocuments(raw: String): Pair<List<ScannedDocument>, Boolean> {
        val array = JSONArray(raw)
        val result = mutableListOf<ScannedDocument>()
        var migratedLegacyPin = false
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            val legacyPlainPin = obj.optString("pinCode", "").ifEmpty { null }
            if (legacyPlainPin != null) {
                migratedLegacyPin = true
            }
            val pdfPath = obj.getString("pdfPath")
            val pdfFile = File(pdfPath)
            if (pdfFile.exists()) {
                val tagsArray = obj.optJSONArray("tags")
                val tags = mutableListOf<String>()
                if (tagsArray != null) {
                    for (t in 0 until tagsArray.length()) {
                        tags.add(tagsArray.getString(t))
                    }
                }
                val storedHash = obj.optString("pinHash", "").ifEmpty { null }
                val effectiveHash = when {
                    storedHash != null -> storedHash
                    legacyPlainPin != null -> PinManager.migrateIfNeeded(legacyPlainPin)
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
                        fileSizeBytes = pdfFile.length(),
                        folderId = obj.optString("folderId", "").ifEmpty { null },
                        tags = tags,
                        pinHash = effectiveHash,
                        studioSessionId = obj.optString("studioSessionId", "").ifEmpty { null }
                    )
                )
            }
        }
        return result to migratedLegacyPin
    }

    private fun serializeDocuments(documents: List<ScannedDocument>): String {
        val array = JSONArray()
        documents.forEach { doc ->
            array.put(
                JSONObject().apply {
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
                    if (!doc.studioSessionId.isNullOrBlank()) {
                        put("studioSessionId", doc.studioSessionId)
                    }
                    put("tags", JSONArray(doc.tags))
                }
            )
        }
        return array.toString()
    }

    private fun parseFolders(raw: String): List<DocumentFolder> {
        val array = JSONArray(raw)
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
        return list
    }

    private fun serializeFolders(folders: List<DocumentFolder>): String {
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
        return array.toString()
    }

    companion object {
        fun isLowStorageError(error: Throwable?): Boolean {
            var current = error
            while (current != null) {
                val msg = current.message?.lowercase().orEmpty()
                if (msg.contains("enospc") ||
                    msg.contains("no space left") ||
                    msg.contains("disk full") ||
                    msg.contains("insufficient storage")
                ) {
                    return true
                }
                current = current.cause
            }
            return false
        }
    }
}
