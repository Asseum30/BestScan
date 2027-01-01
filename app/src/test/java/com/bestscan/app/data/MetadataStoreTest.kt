package com.bestscan.app.data

import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.PinManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class MetadataStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createDummyPdf(name: String): File {
        val f = File(tempFolder.root, name)
        f.writeBytes(byteArrayOf(0x25, 0x50, 0x44, 0x46))
        return f
    }

    private fun doc(id: String, pdf: File, createdAt: Long = 100L, pinHash: String? = null) =
        ScannedDocument(
            id = id,
            name = "Doc $id",
            pdfPath = pdf.absolutePath,
            thumbnailPath = null,
            pageCount = 1,
            createdAt = createdAt,
            pinHash = pinHash
        )

    @Test
    fun corruptedPrimary_recoversAutomaticallyFromBackup() = runBlocking {
        val store = MetadataStore(tempFolder.root)
        val pdf1 = createDummyPdf("a.pdf")
        val pdf2 = createDummyPdf("b.pdf")

        // First write creates metadata.json; second write creates metadata.json.bak with pdf1
        store.mutateDocuments { listOf(doc("1", pdf1, 100L)) }
        store.mutateDocuments { it + doc("2", pdf2, 200L) }

        // Corrupt primary metadata.json
        File(tempFolder.root, "metadata.json").writeText("{corrupted-json!!!")

        val result = store.readDocuments()
        assertTrue(result is StorageReadResult.Success)
        val success = result as StorageReadResult.Success
        assertTrue(success.recoveredFromBackup)
        assertEquals(listOf("1"), success.data.map { it.id })
        assertFalse(store.isMetadataCorrupted)
    }

    @Test
    fun bothPrimaryAndBackupCorrupted_refusesOverwrite() = runBlocking {
        val store = MetadataStore(tempFolder.root)
        val primary = File(tempFolder.root, "metadata.json")
        val backup = File(tempFolder.root, "metadata.json.bak")
        primary.writeText("BROKEN_PRIMARY")
        backup.writeText("BROKEN_BACKUP")

        val readRes = store.readDocuments()
        assertTrue(readRes is StorageReadResult.Corrupted)
        assertTrue(store.isMetadataCorrupted)

        val pdf = createDummyPdf("new.pdf")
        val writeRes = store.mutateDocuments { it + doc("new", pdf) }
        assertTrue(writeRes is StorageReadResult.Corrupted)
        // Original corrupted files are untouched (not wiped!)
        assertEquals("BROKEN_PRIMARY", primary.readText())
        assertEquals("BROKEN_BACKUP", backup.readText())
    }

    @Test
    fun legacyPlaintextPinCode_migratesAutomaticallyToSaltedHashAndRemovesBackup() = runBlocking {
        val pdf = createDummyPdf("locked.pdf")
        val primary = File(tempFolder.root, "metadata.json")
        val backup = File(tempFolder.root, "metadata.json.bak")
        val legacyJson =
            """[{"id":"legacy1","name":"Secret","pdfPath":"${pdf.absolutePath.replace("\\", "\\\\")}","thumbnailPath":"","pageCount":1,"createdAt":10,"scanMode":"PDF","fileSizeBytes":4,"folderId":"","pinCode":"5678","tags":[]}]"""
        primary.writeText(legacyJson)
        backup.writeText(legacyJson)

        val store = MetadataStore(tempFolder.root)
        val res = store.readDocuments() as StorageReadResult.Success
        assertEquals(1, res.data.size)
        val migratedHash = res.data.first().pinHash
        assertTrue(PinManager.isHashed(migratedHash))
        assertTrue(PinManager.verifyPin("5678", migratedHash))

        // On-disk metadata no longer contains plaintext pinCode, and legacy backup is deleted
        val persistedText = primary.readText()
        assertFalse(persistedText.contains("\"pinCode\""))
        assertFalse(persistedText.contains("5678"))
        assertTrue(persistedText.contains("\"pinHash\""))
        assertFalse("metadata.json.bak must be removed after legacy PIN migration", backup.exists())
    }

    @Test
    fun preExistingBackupWithLegacyPlaintextPinCode_isRemovedOnRead() = runBlocking {
        val pdf = createDummyPdf("migrated.pdf")
        val hash = PinManager.hashPin("1357", iterations = 2_000)
        val primary = File(tempFolder.root, "metadata.json")
        val backup = File(tempFolder.root, "metadata.json.bak")
        val escapedPath = pdf.absolutePath.replace("\\", "\\\\")
        primary.writeText(
            """[{"id":"doc1","name":"Migrated","pdfPath":"$escapedPath","thumbnailPath":"","pageCount":1,"createdAt":10,"scanMode":"PDF","fileSizeBytes":4,"folderId":"","pinHash":"$hash","tags":[]}]"""
        )
        backup.writeText(
            """[{"id":"doc1","name":"Migrated","pdfPath":"$escapedPath","thumbnailPath":"","pageCount":1,"createdAt":10,"scanMode":"PDF","fileSizeBytes":4,"folderId":"","pinCode":"1357","tags":[]}]"""
        )

        val store = MetadataStore(tempFolder.root)
        val res = store.readDocuments() as StorageReadResult.Success
        assertEquals(1, res.data.size)
        assertFalse("Stale metadata.json.bak containing plaintext pinCode must be deleted", backup.exists())
    }

    @Test
    fun concurrentMutations_preserveAllDocumentsUnderMutex() = runBlocking {
        val store = MetadataStore(tempFolder.root)
        val jobs = (1..20).map { idx ->
            async(Dispatchers.Default) {
                val pdf = createDummyPdf("c_$idx.pdf")
                store.mutateDocuments { list -> list + doc("id_$idx", pdf, idx.toLong()) }
            }
        }
        jobs.awaitAll()

        val finalRes = store.readDocuments() as StorageReadResult.Success
        assertEquals(20, finalRes.data.size)
    }
}
