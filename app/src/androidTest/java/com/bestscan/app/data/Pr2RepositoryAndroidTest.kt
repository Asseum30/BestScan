package com.bestscan.app.data

import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bestscan.app.model.ScannedDocument
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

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
        check(MetadataStore(docs).mutateDocuments { listOf(doc) } is StorageReadResult.Success)
        return doc
    }

    @Test
    fun recoveryAfterPageReplacement() = runBlocking {
        val doc = seed()
        val updated = checkNotNull(repo.saveEditedPagesDocument(doc, listOf(1, 0), false))
        check(File(updated.pdfPath).exists())
        File(docs, "metadata.json").writeText("damaged")
        val restored = DocumentRepository(context).loadDocuments()
        assertTrue("Missing document after recovery", restored.any { it.id == doc.id && File(it.pdfPath).exists() })
        // Restart again to verify current metadata is also healthy
        val afterRestart = DocumentRepository(context).loadDocuments()
        assertEquals(updated.pdfPath, afterRestart.single().pdfPath)
    }

    @Test
    fun recoveryAfterPageAppend() = runBlocking {
        val doc = seed()
        val imgFile = File(tmp.root, "extra_page.jpg")
        val bmp = android.graphics.Bitmap.createBitmap(200, 300, android.graphics.Bitmap.Config.ARGB_8888)
        try {
            bmp.eraseColor(Color.LTGRAY)
            FileOutputStream(imgFile).use { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
        } finally {
            bmp.recycle()
        }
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
