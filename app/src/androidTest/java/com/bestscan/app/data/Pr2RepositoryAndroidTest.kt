package com.bestscan.app.data

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.DocumentCrypto
import com.bestscan.app.util.PinManager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class Pr2RepositoryAndroidTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context by lazy {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        PDFBoxResourceLoader.init(target)
        object : ContextWrapper(target) {
            override fun getFilesDir() = tmp.root
            override fun getCacheDir() = File(tmp.root, "cache").apply { mkdirs() }
        }
    }
    private val docs by lazy { tmp.newFolder("documents") }
    private val repo by lazy { DocumentRepository(context) }

    private suspend fun seed(): ScannedDocument {
        val pdf = File(docs, "sample.pdf")
        val out = PdfDocument()
        try {
            for (i in 1..2) {
                val page = out.startPage(PdfDocument.PageInfo.Builder(300, 400, i).create())
                page.canvas.drawColor(if (i == 1) Color.WHITE else Color.GRAY)
                out.finishPage(page)
            }
            pdf.outputStream().use { out.writeTo(it) }
        } finally {
            out.close()
        }
        val doc = ScannedDocument("a", "Test", pdf.absolutePath, null, 2, 1L)
        check(MetadataStore(docs).mutateDocuments(syncBackup = true) { listOf(doc) } is StorageReadResult.Success)
        return doc
    }

    private fun createTempJpeg(name: String): File {
        val imgFile = File(tmp.root, name)
        val bmp = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
        try {
            bmp.eraseColor(Color.LTGRAY)
            FileOutputStream(imgFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        } finally {
            bmp.recycle()
        }
        return imgFile
    }

    @Test
    fun recoveryAfterPageReplacement() = runBlocking {
        val doc = seed()
        val updated = checkNotNull(repo.saveEditedPagesDocument(doc, listOf(1, 0), false))
        check(File(updated.pdfPath).exists())
        File(docs, "metadata.json").writeText("damaged")
        val restored = DocumentRepository(context).loadDocuments()
        assertTrue("Missing document after recovery", restored.any { it.id == doc.id && File(it.pdfPath).exists() })
        val afterRestart = DocumentRepository(context).loadDocuments()
        assertEquals(updated.pdfPath, afterRestart.single().pdfPath)
    }

    @Test
    fun recoveryAfterPageAppend() = runBlocking {
        val doc = seed()
        val imgFile = createTempJpeg("extra_page.jpg")
        val batch = repo.appendPagesToDocument(doc, listOf(Uri.fromFile(imgFile)))
        assertNotNull(batch)
        assertEquals(3, batch!!.document.pageCount)
        assertTrue(File(batch.document.pdfPath).exists())

        File(docs, "metadata.json").writeText("damaged")
        val restored = DocumentRepository(context).loadDocuments()
        assertEquals(1, restored.size)
        assertEquals(3, restored.single().pageCount)
        assertTrue(File(restored.single().pdfPath).exists())
    }

    @Test
    fun concurrentRefreshDuringPageEdit_neverLosesFiles() = runBlocking {
        val doc = seed()
        val ready = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        var createdPdf: File? = null

        repo.onOutputCreatedForTest = { file ->
            createdPdf = file
            ready.countDown()
            assertTrue("Timed out waiting for concurrent refresh", proceed.await(10, TimeUnit.SECONDS))
        }

        val editJob = async(Dispatchers.IO) {
            repo.saveEditedPagesDocument(doc, listOf(1, 0), asNewCopy = false)
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS))
        try {
            // Overlap BOTH a library refresh AND an orphan cleanup check while edit is in progress
            withTimeout(5000L) {
                repo.loadDocuments()
                repo.cleanupOrphanedFilesIfIdle()
            }
            assertTrue("In-progress replacement PDF must survive concurrent refresh", createdPdf?.isFile == true)
        } finally {
            proceed.countDown()
        }

        val updated = editJob.await()
        assertNotNull(updated)
        assertTrue(File(updated!!.pdfPath).isFile)
        val after = DocumentRepository(context).loadDocuments()
        assertEquals(1, after.size)
        assertEquals(updated.pdfPath, after.single().pdfPath)
        assertTrue(File(after.single().pdfPath).isFile)
    }

    @Test
    fun concurrentRefreshDuringPageAppend_neverLosesFiles() = runBlocking {
        val doc = seed()
        val imgFile = createTempJpeg("append_overlap.jpg")
        val ready = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        var createdPdf: File? = null

        repo.onOutputCreatedForTest = { file ->
            createdPdf = file
            ready.countDown()
            assertTrue(proceed.await(10, TimeUnit.SECONDS))
        }

        val appendJob = async(Dispatchers.IO) {
            repo.appendPagesToDocument(doc, listOf(Uri.fromFile(imgFile)))
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS))
        try {
            withTimeout(5000L) {
                repo.loadDocuments()
                repo.cleanupOrphanedFilesIfIdle()
            }
            assertTrue("In-progress appended PDF must survive concurrent refresh", createdPdf?.isFile == true)
        } finally {
            proceed.countDown()
        }

        val batch = appendJob.await()
        assertNotNull(batch)
        assertEquals(3, batch!!.document.pageCount)
        assertTrue(File(batch.document.pdfPath).isFile)
    }

    @Test
    fun concurrentRefreshDuringPageExtraction_neverLosesFiles() = runBlocking {
        val doc = seed()
        val ready = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        var createdPdf: File? = null

        repo.onOutputCreatedForTest = { file ->
            createdPdf = file
            ready.countDown()
            assertTrue(proceed.await(10, TimeUnit.SECONDS))
        }

        val extractJob = async(Dispatchers.IO) {
            repo.saveEditedPagesDocument(doc, listOf(0), asNewCopy = true)
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS))
        try {
            withTimeout(5000L) {
                repo.loadDocuments()
                repo.cleanupOrphanedFilesIfIdle()
            }
            assertTrue("In-progress extracted PDF must survive concurrent refresh", createdPdf?.isFile == true)
        } finally {
            proceed.countDown()
        }

        val extracted = extractJob.await()
        assertNotNull(extracted)
        assertTrue(File(extracted!!.pdfPath).isFile)
        assertTrue(File(doc.pdfPath).isFile)
        val after = DocumentRepository(context).loadDocuments()
        assertEquals(2, after.size)
    }

    @Test
    fun missingOutputBeforeCommit_abortsAndPreservesOriginalPdf() = runBlocking {
        val doc = seed()
        repo.onOutputCreatedForTest = { file ->
            // Simulate external disappearance of the new output before metadata commit
            assertTrue(file.delete())
        }

        val result = repo.saveEditedPagesDocument(doc, listOf(1, 0), asNewCopy = false)
        assertNull("Must never report success for a missing output", result)
        assertTrue("Original PDF must remain intact when new output is missing", File(doc.pdfPath).isFile)
        val after = DocumentRepository(context).loadDocuments()
        assertEquals(1, after.size)
        assertEquals(doc.pdfPath, after.single().pdfPath)
    }

    @Test
    fun backupWriteErrorDuringEditAndDelete_neverSilentlyAppliesChange() = runBlocking {
        val doc = seed()
        check(File(docs, "metadata.json.bak.tmp").mkdir())

        val editRes = repo.saveEditedPagesDocument(doc, listOf(1, 0), asNewCopy = false)
        assertNull("Edit must fail when backup staging fails", editRes)
        assertTrue(File(doc.pdfPath).isFile)
        assertEquals(doc.pdfPath, repo.loadDocuments().single().pdfPath)

        val delRes = repo.deleteDocumentsResult(setOf(doc.id))
        assertTrue("Delete must report Failure when backup staging fails", delRes is RepositoryMutationResult.Failure)
        assertTrue("Original file must still exist after failed delete", File(doc.pdfPath).isFile)
        assertEquals(1, repo.loadDocuments().size)
    }

    @Test
    fun pinSetupChangeAndRemoval_backupRecoveryMatchesAndroidKeystoreProtection() = runBlocking {
        val doc = seed()
        val pdfFile = File(doc.pdfPath)

        // 1. Setup PIN with real Android Keystore
        val lockRes = repo.updateDocumentPin(doc.id, "2468")
        assertTrue(lockRes is PinUpdateResult.Success)
        assertTrue(DocumentCrypto.isEncrypted(pdfFile))
        File(docs, "metadata.json").writeText("damaged_setup")
        val afterSetup = DocumentRepository(context).loadDocuments().single()
        assertTrue(afterSetup.isLocked)
        assertTrue(PinManager.verifyPin("2468", afterSetup.pinHash))
        assertTrue(DocumentCrypto.isEncrypted(pdfFile))

        // 2. Change PIN with real Android Keystore
        val changeRes = repo.updateDocumentPin(doc.id, "9753")
        assertTrue(changeRes is PinUpdateResult.Success)
        File(docs, "metadata.json").writeText("damaged_change")
        val afterChange = DocumentRepository(context).loadDocuments().single()
        assertTrue(afterChange.isLocked)
        assertTrue(PinManager.verifyPin("9753", afterChange.pinHash))
        assertFalse(PinManager.verifyPin("2468", afterChange.pinHash))
        assertTrue(DocumentCrypto.isEncrypted(pdfFile))

        // 3. Remove PIN with real Android Keystore
        val unlockRes = repo.updateDocumentPin(doc.id, null)
        assertTrue(unlockRes is PinUpdateResult.Success)
        assertFalse(DocumentCrypto.isEncrypted(pdfFile))
        File(docs, "metadata.json").writeText("damaged_unlock")
        val afterUnlock = DocumentRepository(context).loadDocuments().single()
        assertFalse(afterUnlock.isLocked)
        assertFalse(DocumentCrypto.isEncrypted(pdfFile))
    }

    @Test
    fun intentionalDelete_doesNotResurrectAfterMetadataCorruption() = runBlocking {
        val doc = seed()
        val deleteRes = repo.deleteDocumentsResult(setOf(doc.id))
        assertTrue(deleteRes is RepositoryMutationResult.Success)
        assertFalse(File(doc.pdfPath).exists())

        File(docs, "metadata.json").writeText("damaged")
        val restored = DocumentRepository(context).loadDocuments()
        assertTrue("Intentionally deleted document must not resurrect", restored.isEmpty())
    }

    private fun checkWriteFailure(action: suspend (String) -> RepositoryMutationResult) = runBlocking {
        val doc = seed()
        check(repo.updateDocumentPin(doc.id, "2468") is PinUpdateResult.Success)
        check(File(docs, "metadata.json.tmp").mkdir())
        val mutationResult = withTimeout(5000L) { action(doc.id) }
        assertTrue("Expected typed Failure result on write error", mutationResult is RepositoryMutationResult.Failure)
        val persisted = (MetadataStore(docs).readDocuments() as StorageReadResult.Success).data.single()
        assertEquals(doc.id, persisted.id)
        assertTrue(persisted.isLocked)
        assertTrue(File(persisted.pdfPath).exists())
    }

    @Test
    fun renameFailure() = checkWriteFailure { repo.renameDocumentResult(it, "Other") }

    @Test
    fun tagsFailure() = checkWriteFailure { repo.updateDocumentTagsResult(it, listOf("x")) }

    @Test
    fun moveFailure() = checkWriteFailure { repo.moveDocumentsToFolderResult(setOf(it), "f") }

    @Test
    fun deleteFailure() = checkWriteFailure { repo.deleteDocumentsResult(setOf(it)) }
}
