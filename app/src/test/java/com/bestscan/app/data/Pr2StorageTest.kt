package com.bestscan.app.data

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

// Disposable file fixtures only. The fake tracks file state, not encryption algorithms.
class Pr2StorageTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class Files : FileCryptoOperations {
        val transformed = mutableSetOf<String>()
        var failThumbnail = false
        var failUndo = false

        override fun isEncrypted(file: File) = file.name in transformed
        override fun encryptFileInPlace(file: File): Boolean {
            if (failThumbnail && file.name == "thumb.jpg") return false
            transformed.add(file.name)
            return true
        }

        override fun decryptFileInPlace(file: File): Boolean {
            if (failUndo && isEncrypted(file)) return false
            transformed.remove(file.name)
            return true
        }
    }

    private val files = Files()
    private val store by lazy { MetadataStore(tmp.root) }
    private val service by lazy { PinCryptoCoordinator(store, files, tmp.root) }

    private suspend fun seed(): ScannedDocument {
        val pdf = tmp.newFile("source.pdf").apply { writeText("%PDF") }
        val thumb = tmp.newFile("thumb.jpg")
        val doc = ScannedDocument("a", "Document", pdf.path, thumb.path, 1, 1L)
        check(store.mutateDocuments { listOf(doc) } is StorageReadResult.Success)
        return doc
    }

    @Test
    fun unavailableJournalShouldAbortBeforeChangingFiles() = runBlocking {
        val doc = seed()
        tmp.newFolder("pin_tx_a.json") // Prevent writing this journal, without disturbing the metadata file.
        val result = service.updateDocumentPin(doc.id, "2468")
        assertTrue("Continued despite unavailable transaction journal", result is PinUpdateResult.Failure)
        assertTrue(files.transformed.isEmpty())
    }

    @Test
    fun disabledJournaling_stillAllowsPinUpdateDistinctFromJournalFailure() = runBlocking {
        val doc = seed()
        val noJournalService = PinCryptoCoordinator(store, files, journalDir = null)
        val result = noJournalService.updateDocumentPin(doc.id, "2468")
        assertTrue(result is PinUpdateResult.Success)
        assertTrue(files.isEncrypted(File(doc.pdfPath)))
    }

    @Test
    fun rollbackFailureShouldKeepRecoveryInformationAndRetrySafely() = runBlocking {
        val doc = seed()
        files.failThumbnail = true
        files.failUndo = true
        val result = service.updateDocumentPin(doc.id, "2468")
        assertTrue(result is PinUpdateResult.Failure)
        assertFalse((result as PinUpdateResult.Failure).rollbackVerified)
        val journal = File(tmp.root, "pin_tx_a.json")
        assertTrue("Journal removed despite failed rollback", journal.isFile)
        assertEquals(1, service.pendingRecoveryCount())

        // Reconciliation while undo still fails keeps journal and reports pending recovery
        val failedRecon = service.reconcileInterruptedTransactions()
        assertTrue(failedRecon.hasPendingRecovery)
        assertEquals(1, failedRecon.failedCount)
        assertTrue(journal.isFile)

        // Once undo succeeds, reconciliation rolls back the uncommitted PDF encryption and clears journal
        files.failUndo = false
        val okRecon = service.reconcileInterruptedTransactions()
        assertFalse(okRecon.hasPendingRecovery)
        assertEquals(1, okRecon.recoveredCount)
        assertFalse(journal.exists())
        assertFalse(files.isEncrypted(File(doc.pdfPath)))
    }

    @Test
    fun obsoleteMigrationSnapshotShouldNotChangeAnUnlockedFile() = runBlocking {
        val doc = seed()
        val snapshot = (service.updateDocumentPin(doc.id, "2468") as PinUpdateResult.Success).documents
        check(service.updateDocumentPin(doc.id, null) is PinUpdateResult.Success)
        // A concurrent library refresh may obtain its snapshot before the removal completes.
        service.migrateLegacyLockedDocuments(snapshot)
        val now = (store.readDocuments() as StorageReadResult.Success).data.single()
        assertFalse(now.isLocked)
        assertFalse("Outdated migration re-transformed the current file", files.isEncrypted(File(now.pdfPath)))
    }

    @Test
    fun obsoleteMigrationSnapshot_skipsDeletedDocAndUsesCurrentPath() = runBlocking {
        val doc = seed()
        val snapshot = (service.updateDocumentPin(doc.id, "2468") as PinUpdateResult.Success).documents
        // Replace with a new PDF path (still plaintext) while locked, simulating page replacement
        val newPdf = tmp.newFile("gen2.pdf").apply { writeText("%PDF-gen2") }
        check(
            store.mutateDocuments(syncBackup = true) { list ->
                list.map { it.copy(pdfPath = newPdf.absolutePath) }
            } is StorageReadResult.Success
        )
        // Delete original gen1 file
        assertTrue(File(doc.pdfPath).delete())

        val report = service.migrateLegacyLockedDocuments(snapshot)
        assertFalse(report.hasFailures)
        assertEquals(listOf(doc.id), report.migratedDocIds)
        assertTrue("Migration must encrypt current live PDF path", files.isEncrypted(newPdf))
    }

    @Test
    fun syncBackup_preventsResurrectionOfIntentionallyDeletedDocuments() = runBlocking {
        val doc = seed()
        check(
            store.mutateDocuments(syncBackup = true) { list ->
                list.filterNot { it.id == doc.id }
            } is StorageReadResult.Success
        )
        assertFalse(store.isFileReferencedByIndexOrBackup(doc.pdfPath))
        // Corrupt primary metadata after intentional deletion
        File(tmp.root, "metadata.json").writeText("damaged")
        val recovered = MetadataStore(tmp.root).readDocuments() as StorageReadResult.Success
        assertTrue("Intentionally deleted document must not resurrect on recovery", recovered.data.isEmpty())
    }
}
