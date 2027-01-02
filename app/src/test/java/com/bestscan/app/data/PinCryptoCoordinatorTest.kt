package com.bestscan.app.data

import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.FileCryptoOperations
import com.bestscan.app.util.PinManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PinCryptoCoordinatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeCrypto(
        var failEncryptFor: Set<String> = emptySet(),
        var failDecryptFor: Set<String> = emptySet()
    ) : FileCryptoOperations {
        val encryptedPaths = mutableSetOf<String>()

        override fun isEncrypted(file: File): Boolean = encryptedPaths.contains(file.absolutePath)

        override fun encryptFileInPlace(file: File): Boolean {
            if (!file.exists()) return false
            if (failEncryptFor.contains(file.name)) return false
            encryptedPaths.add(file.absolutePath)
            return true
        }

        override fun decryptFileInPlace(file: File): Boolean {
            if (!file.exists()) return false
            if (failDecryptFor.contains(file.name)) return false
            encryptedPaths.remove(file.absolutePath)
            return true
        }
    }

    private fun createFile(name: String): File = File(tempFolder.root, name).apply {
        writeBytes(byteArrayOf(0x25, 0x50, 0x44, 0x46))
    }

    private suspend fun seedDoc(
        store: MetadataStore,
        id: String,
        pdf: File,
        thumb: File?,
        pinHash: String? = null
    ) {
        store.mutateDocuments {
            it + ScannedDocument(
                id = id,
                name = "Doc $id",
                pdfPath = pdf.absolutePath,
                thumbnailPath = thumb?.absolutePath,
                pageCount = 1,
                createdAt = 100L,
                pinHash = pinHash
            )
        }
    }

    @Test
    fun lockingFailsWhenPdfEncryptionFails_documentRemainsUnlocked() = runBlocking {
        val store = MetadataStore(tempFolder.root)
        val pdf = createFile("doc.pdf")
        val thumb = createFile("thumb.jpg")
        seedDoc(store, "d1", pdf, thumb, pinHash = null)

        val crypto = FakeCrypto(failEncryptFor = setOf("doc.pdf"))
        val coordinator = PinCryptoCoordinator(store, crypto, tempFolder.root)

        val result = coordinator.updateDocumentPin("d1", "1234")
        assertTrue(result is PinUpdateResult.Failure)

        val persisted = (store.readDocuments() as StorageReadResult.Success).data.single()
        assertFalse(persisted.isLocked)
        assertNull(persisted.pinHash)
        assertFalse(crypto.isEncrypted(pdf))
        assertFalse(crypto.isEncrypted(thumb))
    }

    @Test
    fun lockingFailsWhenThumbnailEncryptionFails_pdfIsRolledBackAndDocumentRemainsUnlocked() = runBlocking {
        val store = MetadataStore(tempFolder.root)
        val pdf = createFile("doc.pdf")
        val thumb = createFile("thumb.jpg")
        seedDoc(store, "d1", pdf, thumb, pinHash = null)

        val crypto = FakeCrypto(failEncryptFor = setOf("thumb.jpg"))
        val coordinator = PinCryptoCoordinator(store, crypto, tempFolder.root)

        val result = coordinator.updateDocumentPin("d1", "1234")
        assertTrue(result is PinUpdateResult.Failure)
        assertTrue((result as PinUpdateResult.Failure).rollbackVerified)

        val persisted = (store.readDocuments() as StorageReadResult.Success).data.single()
        assertFalse(persisted.isLocked)
        assertNull(persisted.pinHash)
        assertFalse("PDF encryption must be rolled back when thumbnail encryption fails", crypto.isEncrypted(pdf))
        assertFalse(crypto.isEncrypted(thumb))
    }

    @Test
    fun unlockingFailsWhenPdfDecryptionFails_pinHashIsPreserved() = runBlocking {
        val store = MetadataStore(tempFolder.root)
        val pdf = createFile("doc.pdf")
        val thumb = createFile("thumb.jpg")
        val existingHash = PinManager.hashPin("4321", iterations = 2_000)
        seedDoc(store, "d1", pdf, thumb, pinHash = existingHash)

        val crypto = FakeCrypto(failDecryptFor = setOf("doc.pdf")).apply {
            encryptedPaths.add(pdf.absolutePath)
            encryptedPaths.add(thumb.absolutePath)
        }
        val coordinator = PinCryptoCoordinator(store, crypto, tempFolder.root)

        val result = coordinator.updateDocumentPin("d1", null)
        assertTrue(result is PinUpdateResult.Failure)

        val persisted = (store.readDocuments() as StorageReadResult.Success).data.single()
        assertTrue(persisted.isLocked)
        assertEquals(existingHash, persisted.pinHash)
        assertTrue(crypto.isEncrypted(pdf))
        assertTrue(crypto.isEncrypted(thumb))
    }

    @Test
    fun unlockingFailsWhenThumbnailDecryptionFails_pdfIsReEncryptedAndPinHashIsPreserved() = runBlocking {
        val store = MetadataStore(tempFolder.root)
        val pdf = createFile("doc.pdf")
        val thumb = createFile("thumb.jpg")
        val existingHash = PinManager.hashPin("4321", iterations = 2_000)
        seedDoc(store, "d1", pdf, thumb, pinHash = existingHash)

        val crypto = FakeCrypto(failDecryptFor = setOf("thumb.jpg")).apply {
            encryptedPaths.add(pdf.absolutePath)
            encryptedPaths.add(thumb.absolutePath)
        }
        val coordinator = PinCryptoCoordinator(store, crypto, tempFolder.root)

        val result = coordinator.updateDocumentPin("d1", null)
        assertTrue(result is PinUpdateResult.Failure)
        assertTrue((result as PinUpdateResult.Failure).rollbackVerified)

        val persisted = (store.readDocuments() as StorageReadResult.Success).data.single()
        assertTrue(persisted.isLocked)
        assertEquals(existingHash, persisted.pinHash)
        assertTrue("PDF must be re-encrypted if thumbnail decryption fails", crypto.isEncrypted(pdf))
        assertTrue(crypto.isEncrypted(thumb))
    }

    @Test
    fun lockAndUnlockSucceed_whenCryptoSucceeds() = runBlocking {
        val store = MetadataStore(tempFolder.root)
        val pdf = createFile("doc.pdf")
        val thumb = createFile("thumb.jpg")
        seedDoc(store, "d1", pdf, thumb, pinHash = null)

        val crypto = FakeCrypto()
        val coordinator = PinCryptoCoordinator(store, crypto, tempFolder.root)

        val lockRes = coordinator.updateDocumentPin("d1", "9876")
        assertTrue(lockRes is PinUpdateResult.Success)
        assertFalse((lockRes as PinUpdateResult.Success).pinRemoved)
        val lockedDoc = lockRes.documents.single()
        assertTrue(lockedDoc.isLocked)
        assertNotNull(lockedDoc.pinHash)
        assertTrue(PinManager.verifyPin("9876", lockedDoc.pinHash))
        assertTrue(crypto.isEncrypted(pdf))
        assertTrue(crypto.isEncrypted(thumb))

        val unlockRes = coordinator.updateDocumentPin("d1", null)
        assertTrue(unlockRes is PinUpdateResult.Success)
        assertTrue((unlockRes as PinUpdateResult.Success).pinRemoved)
        val unlockedDoc = unlockRes.documents.single()
        assertFalse(unlockedDoc.isLocked)
        assertNull(unlockedDoc.pinHash)
        assertFalse(crypto.isEncrypted(pdf))
        assertFalse(crypto.isEncrypted(thumb))
    }

    @Test
    fun metadataWriteFailureDuringUnlock_reEncryptsFilesAndPreservesPinHash() = runBlocking {
        val store = MetadataStore(tempFolder.root)
        val pdf = createFile("doc_unlock_fail.pdf")
        val thumb = createFile("thumb_unlock_fail.jpg")
        val existingHash = PinManager.hashPin("7777", iterations = 2_000)
        seedDoc(store, "d1", pdf, thumb, pinHash = existingHash)

        val crypto = FakeCrypto().apply {
            encryptedPaths.add(pdf.absolutePath)
            encryptedPaths.add(thumb.absolutePath)
        }
        val blocker = File(tempFolder.root, "metadata.json.tmp").apply { mkdirs() }
        val coordinator = PinCryptoCoordinator(store, crypto, tempFolder.root)

        val result = coordinator.updateDocumentPin("d1", null)
        assertTrue(result is PinUpdateResult.Failure)
        val failure = result as PinUpdateResult.Failure
        assertEquals(PinUpdateErrorKind.STORAGE_WRITE_FAILED, failure.errorKind)
        assertTrue(failure.rollbackVerified)
        assertTrue("PDF must be re-encrypted after metadata write failure", crypto.isEncrypted(pdf))
        assertTrue("Thumbnail must be re-encrypted after metadata write failure", crypto.isEncrypted(thumb))

        assertTrue(blocker.delete())
        val persisted = (store.readDocuments() as StorageReadResult.Success).data.single()
        assertEquals(existingHash, persisted.pinHash)
    }

    @Test
    fun interruptedPinLockCrashJournal_reconcilesUncommittedEncryptionBackToOriginalState() = runBlocking {
        val store = MetadataStore(tempFolder.root)
        val pdf = createFile("crash.pdf")
        val thumb = createFile("crash_thumb.jpg")
        seedDoc(store, "d_crash", pdf, thumb, pinHash = null)

        // Simulate crash AFTER encrypting PDF+thumb but BEFORE metadata.json was updated
        val crypto = FakeCrypto().apply {
            encryptedPaths.add(pdf.absolutePath)
            encryptedPaths.add(thumb.absolutePath)
        }
        val journal = File(tempFolder.root, "pin_tx_d_crash.json")
        journal.writeText(
            JSONObject().apply {
                put("docId", "d_crash")
                put("targetLocked", true)
                put("prevPdfEncrypted", false)
                put("prevThumbEncrypted", false)
                put("pdfPath", pdf.absolutePath)
                put("thumbPath", thumb.absolutePath)
            }.toString()
        )

        val coordinator = PinCryptoCoordinator(store, crypto, tempFolder.root)
        val report = coordinator.reconcileInterruptedTransactions()
        assertFalse(report.hasPendingRecovery)
        assertEquals(1, report.recoveredCount)
        assertEquals(0, report.failedCount)
        assertFalse("Uncommitted crash encryption must be rolled back", crypto.isEncrypted(pdf))
        assertFalse("Uncommitted thumbnail encryption must be rolled back", crypto.isEncrypted(thumb))
        assertFalse("Resolved journal must be removed", journal.exists())
    }

    @Test
    fun legacyMigration_reportsFailuresPreservesOriginalsAndSucceedsOnRetry() = runBlocking {
        val store = MetadataStore(tempFolder.root)
        val pdfOk = createFile("legacy_ok.pdf")
        val pdfFail = createFile("legacy_fail.pdf")
        val thumbFail = createFile("legacy_fail_thumb.jpg")
        val hash = PinManager.hashPin("1122", iterations = 2_000)
        seedDoc(store, "ok", pdfOk, null, pinHash = hash)
        seedDoc(store, "fail", pdfFail, thumbFail, pinHash = hash)

        val crypto = FakeCrypto(failEncryptFor = setOf("legacy_fail_thumb.jpg"))
        val coordinator = PinCryptoCoordinator(store, crypto, tempFolder.root)
        val docs = (store.readDocuments() as StorageReadResult.Success).data

        val firstReport = coordinator.migrateLegacyLockedDocuments(docs)
        assertTrue(firstReport.hasFailures)
        assertEquals(listOf("ok"), firstReport.migratedDocIds)
        assertEquals(listOf("fail"), firstReport.failedDocIds)
        assertTrue(crypto.isEncrypted(pdfOk))
        assertFalse("Failed doc PDF must be rolled back to original plaintext", crypto.isEncrypted(pdfFail))
        assertFalse(crypto.isEncrypted(thumbFail))

        // Clear failure condition and retry safely
        crypto.failEncryptFor = emptySet()
        val retryReport = coordinator.migrateLegacyLockedDocuments(docs)
        assertFalse(retryReport.hasFailures)
        assertEquals(listOf("fail"), retryReport.migratedDocIds)
        assertTrue(crypto.isEncrypted(pdfFail))
        assertTrue(crypto.isEncrypted(thumbFail))
    }

    @Test
    fun concurrentPinUpdatesOnSameDocument_areSerializedWithoutCorruptingState() = runBlocking {
        val store = MetadataStore(tempFolder.root)
        val pdf = createFile("concurrent.pdf")
        val thumb = createFile("concurrent_thumb.jpg")
        seedDoc(store, "d_sync", pdf, thumb, pinHash = null)

        val crypto = FakeCrypto()
        val coordinator = PinCryptoCoordinator(store, crypto, tempFolder.root)

        val jobs = (1..6).map { idx ->
            async(Dispatchers.Default) {
                val pin = if (idx % 2 == 1) "123$idx" else null
                coordinator.updateDocumentPin("d_sync", pin)
            }
        }
        val results = jobs.awaitAll()
        assertTrue(results.all { it is PinUpdateResult.Success })

        val finalDoc = (store.readDocuments() as StorageReadResult.Success).data.single()
        assertEquals(finalDoc.isLocked, crypto.isEncrypted(pdf))
        assertEquals(finalDoc.isLocked, crypto.isEncrypted(thumb))
    }
}
