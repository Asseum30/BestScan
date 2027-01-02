package com.bestscan.app.data

import com.bestscan.app.model.DocumentFolder
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.FileCryptoOperations
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RecoveryRegressionTest {
    @get:Rule
    val dir = TemporaryFolder()

    private fun sample(): ScannedDocument {
        val pdf = dir.newFile("sample.pdf").apply { writeText("%PDF") }
        return ScannedDocument("doc", "Original", pdf.absolutePath, null, 1, 10L)
    }

    @Test
    fun twoDocumentRecoveriesWithoutInterveningSave() = runBlocking {
        val store = MetadataStore(dir.root)
        val doc = sample()
        store.mutateDocuments { listOf(doc) }
        store.mutateDocuments { listOf(doc.copy(name = "New")) }
        repeat(2) { index ->
            File(dir.root, "metadata.json").writeText("invalid")
            val result = MetadataStore(dir.root).readDocuments()
            assertTrue("Document recovery number ${index + 1} failed", result is StorageReadResult.Success)
            assertEquals(doc.id, (result as StorageReadResult.Success).data.single().id)
        }
    }

    @Test
    fun twoFolderRecoveriesWithoutInterveningSave() = runBlocking {
        val store = MetadataStore(dir.root)
        val folder = DocumentFolder("id", "folder", 10L)
        store.mutateFolders { listOf(folder) }
        store.mutateFolders { listOf(folder.copy(name = "New")) }
        repeat(2) { index ->
            File(dir.root, "folders.json").writeText("invalid")
            val result = MetadataStore(dir.root).readFolders()
            assertTrue("Folder recovery number ${index + 1} failed", result is StorageReadResult.Success)
            assertEquals(folder.id, (result as StorageReadResult.Success).data.single().id)
        }
    }

    @Test
    fun interruptedRecovery_preservesValidBackupForSubsequentRecovery() = runBlocking {
        val store = MetadataStore(dir.root)
        val doc = sample()
        store.mutateDocuments { listOf(doc) }
        store.mutateDocuments { listOf(doc.copy(name = "Updated")) }

        // Corrupt primary AND block metadata.json.tmp to simulate interrupted/failed recovery write
        File(dir.root, "metadata.json").writeText("{corrupted!!!")
        val blocker = dir.newFolder("metadata.json.tmp")

        val firstRead = MetadataStore(dir.root).readDocuments()
        assertTrue(firstRead is StorageReadResult.Success)
        assertTrue((firstRead as StorageReadResult.Success).recoveredFromBackup)
        assertEquals(doc.id, firstRead.data.single().id)

        // Unblock temp path and read again — backup must still be valid and restore primary cleanly
        assertTrue(blocker.delete())
        val secondRead = MetadataStore(dir.root).readDocuments()
        assertTrue(secondRead is StorageReadResult.Success)
        assertEquals(doc.id, (secondRead as StorageReadResult.Success).data.single().id)

        // Primary is now restored and valid
        val thirdRead = MetadataStore(dir.root).readDocuments()
        assertTrue(thirdRead is StorageReadResult.Success)
        assertFalse((thirdRead as StorageReadResult.Success).recoveredFromBackup)
    }

    @Test
    fun missingPrimaryMetadata_recoversFromBackupAndPreservesBackup() = runBlocking {
        val store = MetadataStore(dir.root)
        val doc = sample()
        store.mutateDocuments { listOf(doc) }
        store.mutateDocuments { listOf(doc.copy(name = "V2")) }

        val primary = File(dir.root, "metadata.json")
        val backup = File(dir.root, "metadata.json.bak")
        assertTrue(primary.delete())
        assertTrue(backup.exists())

        val recovered = MetadataStore(dir.root).readDocuments()
        assertTrue(recovered is StorageReadResult.Success)
        assertTrue((recovered as StorageReadResult.Success).recoveredFromBackup)
        assertEquals(doc.id, recovered.data.single().id)
        assertTrue("Primary metadata.json must be restored", primary.exists())
        assertTrue("Valid backup must remain preserved", backup.exists())
    }

    @Test
    fun bothPrimaryAndBackupCorrupted_refusesOverwriteWithoutErasingLibrary() = runBlocking {
        val store = MetadataStore(dir.root)
        val primary = File(dir.root, "metadata.json").apply { writeText("BAD_PRIMARY") }
        val backup = File(dir.root, "metadata.json.bak").apply { writeText("BAD_BACKUP") }

        val readResult = store.readDocuments()
        assertTrue(readResult is StorageReadResult.Corrupted)
        assertTrue(store.isMetadataCorrupted)

        val doc = sample()
        val writeResult = store.mutateDocuments { it + doc }
        assertTrue(writeResult is StorageReadResult.Corrupted)
        assertEquals("BAD_PRIMARY", primary.readText())
        assertEquals("BAD_BACKUP", backup.readText())
    }

    @Test
    fun storageWriteFailure_returnsWriteFailedAndPreservesExistingMetadata() = runBlocking {
        val store = MetadataStore(dir.root)
        val doc = sample()
        store.mutateDocuments { listOf(doc) }

        // Block temp write to simulate storage I/O failure
        val blocker = dir.newFolder("metadata.json.tmp")
        val writeResult = store.mutateDocuments { listOf(doc.copy(name = "ShouldFail")) }
        assertTrue("Expected WriteFailed result", writeResult is StorageReadResult.WriteFailed)
        assertFalse("Transient write failure must not mark metadata corrupted", store.isMetadataCorrupted)

        assertTrue(blocker.delete())
        val afterFailure = store.readDocuments() as StorageReadResult.Success
        assertEquals("Original", afterFailure.data.single().name)
    }

    @Test
    fun failedMetadataWriteMustLeaveOriginalState() = runBlocking {
        val store = MetadataStore(dir.root)
        val doc = sample()
        store.mutateDocuments { listOf(doc) }
        // Simulate a failed write to the temporary metadata file in this private test folder.
        dir.newFolder("metadata.json.tmp")
        val files = object : FileCryptoOperations {
            var transformed = false
            override fun isEncrypted(file: File) = transformed
            override fun encryptFileInPlace(file: File): Boolean {
                transformed = true
                return true
            }

            override fun decryptFileInPlace(file: File): Boolean {
                transformed = false
                return true
            }
        }
        val attempt = runCatching { PinCryptoCoordinator(store, files).updateDocumentPin(doc.id, "2468") }
        val saved = (store.readDocuments() as StorageReadResult.Success).data.single()
        assertFalse(saved.isLocked)
        assertFalse(
            "File state changed despite metadata failure: ${attempt.exceptionOrNull()?.javaClass?.simpleName}",
            files.transformed
        )
        assertTrue(attempt.getOrNull() is PinUpdateResult.Failure)
    }
}
