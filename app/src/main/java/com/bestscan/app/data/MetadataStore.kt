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

class StorageCorruptedException(message: String, cause: Throwable? = null) : IOException(message, cause)

sealed class StorageReadResult<out T> {
    data class Success<T>(val data: T, val recoveredFromBackup: Boolean = false) : StorageReadResult<T>()
    data class Corrupted(val fileName: String, val cause: Throwable) : StorageReadResult<Nothing>()
}

/**
 * Crash-safe, concurrency-safe JSON store for BestScan metadata and folders:
 * - Serializes all read/write/modify operations with a Kotlin Mutex.
 * - Uses atomic temp-file + fsync + rename writes, keeping a verified `.bak` backup.
 * - Automatically recovers from `.bak` if the primary file is damaged.
 * - Refuses to overwrite primary/backup files if both fail to parse, preventing total data loss.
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
            is StorageReadResult.Success -> {
                val updated = transform(loaded.data).sortedByDescending { it.createdAt }
                writeAtomicallyWithBackup(metadataFile, metadataBackup, serializeDocuments(updated))
                StorageReadResult.Success(updated, loaded.recoveredFromBackup)
            }
        }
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
            is StorageReadResult.Success -> {
                val updated = transform(loaded.data).sortedByDescending { it.createdAt }
                writeAtomicallyWithBackup(foldersFile, foldersBackup, serializeFolders(updated))
                StorageReadResult.Success(updated, loaded.recoveredFromBackup)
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
            is StorageReadResult.Success -> {
                isMetadataCorrupted = false
                val (docs, migratedLegacyPin) = rawResult.data
                val sorted = docs.sortedByDescending { it.createdAt }
                if (migratedLegacyPin) {
                    // Write hashed metadata atomically first, then remove .bak so no plaintext pinCode remains on disk
                    writeAtomicallyOnly(metadataFile, serializeDocuments(sorted))
                    deleteBackupArtifacts(metadataBackup)
                } else {
                    if (rawResult.recoveredFromBackup) {
                        writeAtomicallyWithBackup(metadataFile, metadataBackup, serializeDocuments(sorted))
                    }
                    // Scrub any pre-existing backup left over from an earlier migration containing plaintext pinCode
                    if (backupContainsLegacyPlainPin(metadataBackup)) {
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
            is StorageReadResult.Success -> {
                isFoldersCorrupted = false
                val sorted = rawResult.data.sortedByDescending { it.createdAt }
                if (rawResult.recoveredFromBackup) {
                    writeAtomicallyWithBackup(foldersFile, foldersBackup, serializeFolders(sorted))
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
            } catch (t: Throwable) {
                primaryError = t
            }
        }

        if (backup.exists()) {
            try {
                val parsed = parser(backup.readText(Charsets.UTF_8))
                return StorageReadResult.Success(parsed, recoveredFromBackup = true)
            } catch (backupError: Throwable) {
                return StorageReadResult.Corrupted(primary.name, primaryError ?: backupError)
            }
        }

        return StorageReadResult.Corrupted(
            primary.name,
            primaryError ?: IOException("Failed to read ${primary.name}")
        )
    }

    private fun writeAtomicallyWithBackup(target: File, backup: File, content: String) {
        if (!baseDir.exists()) baseDir.mkdirs()

        // 1. Snapshot current valid primary into backup atomically before modifying primary
        if (target.exists() && target.length() > 0L) {
            val bakTmp = File(baseDir, "${backup.name}.tmp")
            writeAndSync(bakTmp, target.readBytes())
            replaceAtomically(bakTmp, backup)
        }

        // 2. Write new content to temp file, fsync, then atomically replace target
        writeAtomicallyOnly(target, content)
    }

    private fun writeAtomicallyOnly(target: File, content: String) {
        if (!baseDir.exists()) baseDir.mkdirs()
        val tmp = File(baseDir, "${target.name}.tmp")
        writeAndSync(tmp, content.toByteArray(Charsets.UTF_8))
        replaceAtomically(tmp, target)
    }

    private fun deleteBackupArtifacts(backup: File) {
        runCatching { if (backup.exists()) backup.delete() }
        val bakTmp = File(baseDir, "${backup.name}.tmp")
        runCatching { if (bakTmp.exists()) bakTmp.delete() }
    }

    private fun backupContainsLegacyPlainPin(backup: File): Boolean {
        if (!backup.exists()) return false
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
        if (!source.renameTo(destination)) {
            // Fallback on filesystems where renameTo fails over an existing file
            if (destination.exists() && !destination.delete()) {
                throw IOException("Failed to replace ${destination.name}")
            }
            if (!source.renameTo(destination)) {
                throw IOException("Failed to rename ${source.name} to ${destination.name}")
            }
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
}
