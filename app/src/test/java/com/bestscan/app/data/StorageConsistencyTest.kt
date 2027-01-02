package com.bestscan.app.data

import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.FileCryptoOperations
import com.bestscan.app.util.PinManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class StorageConsistencyTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val store by lazy { MetadataStore(tmp.root) }

    private suspend fun seed(): ScannedDocument {
        val file = tmp.newFile("sample.pdf").apply { writeText("%PDF fixture") }
        val doc = ScannedDocument("sample", "Test", file.absolutePath, null, 1, 1L)
        check(store.mutateDocuments(syncBackup = true) { listOf(doc) } is StorageReadResult.Success)
        return doc
    }

    @Test
    fun failedBackupWriteMustNotReportAnAppliedDeletionAsFailed() = runBlocking {
        val doc = seed()
        tmp.newFolder("metadata.json.bak.tmp")
        val result = store.mutateDocuments(syncBackup = true) { emptyList() }
        val after = (MetadataStore(tmp.root).readDocuments() as StorageReadResult.Success).data
        if (result is StorageReadResult.WriteFailed) {
            assertEquals("Deletion reported failure but changed the active index", listOf(doc.id), after.map { it.id })
        } else {
            assertTrue(after.isEmpty())
        }
    }

    @Test
    fun failedBackupWriteDuringEditMustLeaveOriginalActiveIndexIntact() = runBlocking {
        val doc = seed()
        val gen2 = tmp.newFile("sample_gen2.pdf").apply { writeText("%PDF gen2") }
        tmp.newFolder("metadata.json.bak.tmp")

        val result = store.mutateDocuments(syncBackup = true) { list ->
            list.map { it.copy(pdfPath = gen2.absolutePath) }
        }
        assertTrue(result is StorageReadResult.WriteFailed)

        val after = (MetadataStore(tmp.root).readDocuments() as StorageReadResult.Success).data.single()
        assertEquals(doc.pdfPath, after.pdfPath)
        assertTrue(store.isFileReferencedByIndexOrBackup(doc.pdfPath))
    }

    @Test
    fun restartBetweenPrimaryAndBackupCommit_convergesBackupFromStagedTemp() = runBlocking {
        val doc = seed()
        val gen2 = tmp.newFile("gen2.pdf").apply { writeText("%PDF gen2") }
        // Simulate crash immediately after primary swapped to gen2 while metadata.json.bak.tmp holds gen2
        val gen2Json =
            """[{"id":"${doc.id}","name":"Updated","pdfPath":"${gen2.absolutePath.replace("\\", "\\\\")}","thumbnailPath":"","pageCount":1,"createdAt":1,"scanMode":"PDF","fileSizeBytes":9,"folderId":"","pinHash":"","tags":[]}]"""
        File(tmp.root, "metadata.json").writeText(gen2Json)
        File(tmp.root, "metadata.json.bak.tmp").writeText(gen2Json)

        // Fresh store simulates process restart -> must converge metadata.json.bak to gen2
        val restarted = MetadataStore(tmp.root)
        val loaded = restarted.readDocuments() as StorageReadResult.Success
        assertEquals(gen2.absolutePath, loaded.data.single().pdfPath)
        assertFalse(restarted.isBackupSyncPending)

        // Now damage primary and verify backup recovers gen2 (not stale gen1)
        File(tmp.root, "metadata.json").writeText("damaged")
        val recovered = MetadataStore(tmp.root).readDocuments() as StorageReadResult.Success
        assertEquals(gen2.absolutePath, recovered.data.single().pdfPath)
    }

    @Test
    fun pendingSyncMarker_preservesBothGenerationsUntilRepairedOnRestart() = runBlocking {
        val doc = seed()
        val gen2 = tmp.newFile("gen2_pending.pdf").apply { writeText("%PDF gen2") }
        val gen2Json =
            """[{"id":"${doc.id}","name":"Pending","pdfPath":"${gen2.absolutePath.replace("\\", "\\\\")}","thumbnailPath":"","pageCount":1,"createdAt":1,"scanMode":"PDF","fileSizeBytes":9,"folderId":"","pinHash":"","tags":[]}]"""
        File(tmp.root, "metadata.json").writeText(gen2Json)
        File(tmp.root, "metadata.sync.pending").writeText("pending")

        // While sync marker is present, store refuses to declare either file unreferenced
        val storeWithMarker = MetadataStore(tmp.root)
        assertTrue(storeWithMarker.isFileReferencedByIndexOrBackup(doc.pdfPath))
        assertTrue(storeWithMarker.isFileReferencedByIndexOrBackup(gen2.absolutePath))

        // On restart/read, pending sync converges backup and clears marker
        val loaded = storeWithMarker.readDocuments() as StorageReadResult.Success
        assertEquals(gen2.absolutePath, loaded.data.single().pdfPath)
        assertFalse(File(tmp.root, "metadata.sync.pending").exists())
        assertFalse(storeWithMarker.isFileReferencedByIndexOrBackup(doc.pdfPath))
        assertTrue(storeWithMarker.isFileReferencedByIndexOrBackup(gen2.absolutePath))
    }

    @Test
    fun backupRecoveryMustPreserveCommittedLockState() = runBlocking {
        val doc = seed()
        val files = object : FileCryptoOperations {
            var protected = false
            override fun isEncrypted(file: File) = protected
            override fun encryptFileInPlace(file: File): Boolean {
                protected = true
                return true
            }

            override fun decryptFileInPlace(file: File): Boolean {
                protected = false
                return true
            }
        }
        val service = PinCryptoCoordinator(store, files, tmp.root)
        val result = service.updateDocumentPin(doc.id, "2468")
        check(result is PinUpdateResult.Success)
        check(result.documents.single().isLocked && files.protected)
        File(tmp.root, "metadata.json").writeText("damaged")
        val restored = (MetadataStore(tmp.root).readDocuments() as StorageReadResult.Success).data.single()
        assertEquals("Recovered metadata and committed file protection disagree", files.protected, restored.isLocked)
    }

    @Test
    fun backupRecoveryAfterPinSetupChangeAndRemoval_matchesCommittedFileProtection() = runBlocking {
        val doc = seed()
        val files = object : FileCryptoOperations {
            var protected = false
            override fun isEncrypted(file: File) = protected
            override fun encryptFileInPlace(file: File): Boolean {
                protected = true
                return true
            }

            override fun decryptFileInPlace(file: File): Boolean {
                protected = false
                return true
            }
        }
        val service = PinCryptoCoordinator(store, files, tmp.root)

        // 1. Setup PIN "2468" -> damage primary -> recover locked with "2468"
        assertTrue(service.updateDocumentPin(doc.id, "2468") is PinUpdateResult.Success)
        File(tmp.root, "metadata.json").writeText("damaged_after_setup")
        val afterSetup = (MetadataStore(tmp.root).readDocuments() as StorageReadResult.Success).data.single()
        assertTrue(afterSetup.isLocked)
        assertTrue(PinManager.verifyPin("2468", afterSetup.pinHash))
        assertTrue(files.protected)

        // 2. Change PIN "2468" -> "9999" -> damage primary -> recover locked with "9999" (not "2468")
        assertTrue(service.updateDocumentPin(doc.id, "9999") is PinUpdateResult.Success)
        File(tmp.root, "metadata.json").writeText("damaged_after_change")
        val afterChange = (MetadataStore(tmp.root).readDocuments() as StorageReadResult.Success).data.single()
        assertTrue(afterChange.isLocked)
        assertTrue(PinManager.verifyPin("9999", afterChange.pinHash))
        assertFalse(PinManager.verifyPin("2468", afterChange.pinHash))
        assertTrue(files.protected)

        // 3. Remove PIN -> damage primary -> recover unlocked & plaintext
        assertTrue(service.updateDocumentPin(doc.id, null) is PinUpdateResult.Success)
        File(tmp.root, "metadata.json").writeText("damaged_after_removal")
        val afterRemove = (MetadataStore(tmp.root).readDocuments() as StorageReadResult.Success).data.single()
        assertFalse(afterRemove.isLocked)
        assertFalse(files.protected)
    }

    @Test
    fun inconsistentEncryptedFileWithUnlockedMetadata_failsClosed() = runBlocking {
        val doc = seed()
        val files = object : FileCryptoOperations {
            var protected = true // File encrypted on disk while metadata claims unlocked!
            override fun isEncrypted(file: File) = protected
            override fun encryptFileInPlace(file: File) = true
            override fun decryptFileInPlace(file: File) = true
        }
        val service = PinCryptoCoordinator(store, files, tmp.root)
        val docs = (store.readDocuments() as StorageReadResult.Success).data
        assertTrue(service.inconsistentProtectionDocIds(docs).contains(doc.id))

        val res = service.updateDocumentPin(doc.id, "1234")
        assertTrue("Must fail closed on inconsistent protection state", res is PinUpdateResult.Failure)
    }

    @Test
    fun missingBothIndexes_referencedFilePathsReturnsNullAndProtectsFiles() = runBlocking {
        val strayPdf = File(tmp.root, "BestScan_Pages_edited.pdf").apply { writeText("edited_pdf") }
        assertFalse(File(tmp.root, "metadata.json").exists())
        assertFalse(File(tmp.root, "metadata.json.bak").exists())

        assertFalse(store.hasAnyIndexFile())
        assertNull("Missing both indexes must return null, never an empty set", store.referencedFilePaths())
        assertTrue(
            "Missing both indexes must conservatively treat files as referenced",
            store.isFileReferencedByIndexOrBackup(strayPdf.absolutePath)
        )
    }

    @Test
    fun explicitEmptyIndex_stillAllowsExplicitDeletionToUnreferenceFile() = runBlocking {
        val doc = seed()
        val deleted = store.mutateDocuments(syncBackup = true) { emptyList() }
        assertTrue(deleted is StorageReadResult.Success)
        assertTrue(store.hasAnyIndexFile())

        val refs = store.referencedFilePaths()
        assertTrue("Explicit empty index should return an empty referenced set", refs != null && refs.isEmpty())
        assertFalse(store.isFileReferencedByIndexOrBackup(doc.pdfPath))
    }

    @Test
    fun unindexedRecoveryMarker_persistsAcrossNewHealthyWritesAndClearsOnVerifiedResolution() = runBlocking {
        val unindexedPdf = File(tmp.root, "BestScan_Pages_lost.pdf").apply { writeText("%PDF lost") }
        val inFlightPdf = File(tmp.root, "BestScan_inflight.pdf").apply { writeText("%PDF inflight") }
        File(tmp.root, "scratch.pdf.tmp").writeText("temp")

        // 1. Both indexes missing: detect unindexedPdf while ignoring in-flight and .tmp files
        val detected = store.reconcileUnindexedRecoveryMarker(inFlightPaths = setOf(inFlightPdf.absolutePath))
        assertTrue(detected.hasUnresolvedFiles)
        assertEquals(1, detected.unresolvedDocumentCount)
        assertTrue(detected.unresolvedFilePaths.contains(unindexedPdf.absolutePath))
        assertFalse(detected.unresolvedFilePaths.contains(inFlightPdf.absolutePath))
        assertTrue(File(tmp.root, "recovery_unindexed.json").isFile)

        // 2. Creating a new healthy document writes metadata.json + .bak; marker MUST persist across restarts
        val healthyPdf = File(tmp.root, "BestScan_healthy.pdf").apply { writeText("%PDF healthy") }
        val healthyDoc = ScannedDocument("healthy", "Healthy", healthyPdf.absolutePath, null, 1, 2L)
        assertTrue(store.mutateDocuments(syncBackup = true) { listOf(healthyDoc) } is StorageReadResult.Success)

        val restartedStore = MetadataStore(tmp.root)
        val afterRestart = restartedStore.reconcileUnindexedRecoveryMarker()
        assertTrue("Recovery marker must persist after healthy writes and restart", afterRestart.hasUnresolvedFiles)
        assertEquals(1, afterRestart.unresolvedDocumentCount)
        assertTrue(restartedStore.isFileReferencedByIndexOrBackup(unindexedPdf.absolutePath))

        // 3. Verified resolution (trusted index now references the unindexed PDF) clears the marker
        val restoredDoc = ScannedDocument("restored", "Restored", unindexedPdf.absolutePath, null, 1, 1L)
        assertTrue(restartedStore.mutateDocuments(syncBackup = true) { listOf(healthyDoc, restoredDoc) } is StorageReadResult.Success)
        val resolved = restartedStore.reconcileUnindexedRecoveryMarker()
        assertFalse("Verified resolution must clear recovery state", resolved.hasUnresolvedFiles)
        assertEquals(0, resolved.unresolvedDocumentCount)
        assertFalse(File(tmp.root, "recovery_unindexed.json").exists())
    }

    @Test
    fun corruptedRecoveryMarker_failsSafeAndPreservesRecoveryState() = runBlocking {
        val unindexedPdf = File(tmp.root, "BestScan_Pages_safe.pdf").apply { writeText("%PDF safe") }
        File(tmp.root, "recovery_unindexed.json").writeText("{truncated_corrupt_marker")

        val state = store.reconcileUnindexedRecoveryMarker()
        assertTrue("Corrupted recovery marker must fail safe and keep recovery active", state.hasUnresolvedFiles)
        assertTrue(store.isFileReferencedByIndexOrBackup(unindexedPdf.absolutePath))
    }

    @Test
    fun missingIndexRecoveryBannerStrings_presentInAllSixLanguages() {
        com.bestscan.app.i18n.AppLanguage.entries.forEach { lang ->
            val strings = com.bestscan.app.i18n.stringsFor(lang)
            assertTrue("${lang.code} missingIndexBannerTitle must contain %1\$d", strings.missingIndexBannerTitle.contains("%1\$d"))
            assertTrue("${lang.code} errorMissingIndexRecovery must not be blank", strings.errorMissingIndexRecovery.isNotBlank())
            assertTrue("${lang.code} dismiss must not be blank", strings.dismiss.isNotBlank())
        }
    }
}
