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
    data class Success<T>(val data: T, val recoveredFromBackup: Boolean = false) : StorageReadResult<T>()
    data class Corrupted(val fileName: String, val cause: Throwable) : StorageReadResult<Nothing>()
    data class WriteFailed(
        val fileName: String,
        val cause: Throwable,
        val isLowStorage: Boolean = false
    ) : StorageReadResult<Nothing>()
}

/**
 * Crash-safe, concurrency-safe JSON store for BestScan metadata and folders:
 * - Serializes all read/write/modify operations with a Kotlin Mutex.
 * - Uses atomic temp-file + fsync + safe rename writes, keeping a verified `.bak` backup.
 * - Automatically recovers from `.bak` if primary is missing or damaged WITHOUT overwriting
 *   the valid `.bak` with corrupted primary data (supports repeated consecutive recoveries).
 * - Validates restored temp files before swapping over primary.
 * - Refuses to overwrite primary/backup files if both fail to parse, preventing total data loss.
 * - Returns [StorageReadResult.WriteFailed] on storage I/O failures without losing existing data.
 */
class MetadataStore(private val baseDir: File) {

    private val mutex = Mutex()

    private val metadataFile: File get() = File(baseDir, "metadata.json")
    private val metadataBackup: File get() = File(baseDir, "metadata.json.bak")
    private val foldersFile: File get() = File(baseDir, "folders.json")
    private val foldersBackup: File get() = File(baseDir, "folders.json.bak")

    @Volatile
    var isMetadataCorrupted: Boolean = false
        private set

    @Volatile
    var isFoldersCorrupted: Boolean = false
        private set

    suspend fun readDocuments(): StorageReadResult<List<ScannedDocument>> = mutex.withLock {
        readDocumentsLocked()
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
                        // Commit primary atomically first, then synchronize .bak to the same verified live generation
                        // so backup never points to a soon-to-be-GC'd PDF and never resurrects deleted documents.
                        writeAtomicallyOnly(metadataFile, serialized) { parseDocuments(it) }
                        writeAtomicallyOnly(metadataBackup, serialized) { parseDocuments(it) }
                    } else {
                        val primaryValidForBackup = !loaded.recoveredFromBackup && isValidJsonArray(metadataFile)
                        if (primaryValidForBackup) {
                            writeAtomicallyWithBackup(metadataFile, metadataBackup, serialized)
                        } else {
                            writeAtomicallyOnly(metadataFile, serialized) { parseDocuments(it) }
                        }
                    }
                    StorageReadResult.Success(updated, loaded.recoveredFromBackup)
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
     * Returns true if [filePath] is referenced by either `metadata.json` or `metadata.json.bak`,
     * or conservatively returns true if either existing file cannot be parsed cleanly.
     * Callers MUST verify this returns false before deleting replaced PDF/thumbnail generations.
     */
    suspend fun isFileReferencedByIndexOrBackup(filePath: String): Boolean = mutex.withLock {
        val refs = collectReferencedPathsLocked() ?: return@withLock true
        refs.contains(filePath)
    }

    /**
     * Returns the set of all PDF and thumbnail paths referenced by `metadata.json` and `metadata.json.bak`,
     * or null if either existing index file is corrupted/unreadable.
     */
    suspend fun referencedFilePaths(): Set<String>? = mutex.withLock {
        collectReferencedPathsLocked()
    }

    private fun collectReferencedPathsLocked(): Set<String>? {
        val refs = HashSet<String>()
        for (file in listOf(metadataFile, metadataBackup)) {
            if (!file.exists()) continue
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
                StorageReadResult.Success(sorted, rawResult.recoveredFromBackup)
            }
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
                        pinHash = effectiveHash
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
