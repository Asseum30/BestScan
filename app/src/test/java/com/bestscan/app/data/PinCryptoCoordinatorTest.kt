package com.bestscan.app.data

import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.FileCryptoOperations
import com.bestscan.app.util.PinManager
import kotlinx.coroutines.runBlocking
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
        val coordinator = PinCryptoCoordinator(store, crypto)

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
        val coordinator = PinCryptoCoordinator(store, crypto)

        val result = coordinator.updateDocumentPin("d1", "1234")
        assertTrue(result is PinUpdateResult.Failure)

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
        val coordinator = PinCryptoCoordinator(store, crypto)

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
        val coordinator = PinCryptoCoordinator(store, crypto)

        val result = coordinator.updateDocumentPin("d1", null)
        assertTrue(result is PinUpdateResult.Failure)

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
        val coordinator = PinCryptoCoordinator(store, crypto)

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
}
