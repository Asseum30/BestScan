package com.bestscan.app.data

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bestscan.app.model.ScannedDocument
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.runBlocking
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
class MissingIndexAndroidTest {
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

    private fun createTempJpeg(name: String, color: Int): Uri {
        val file = File(tmp.root, name)
        val bmp = Bitmap.createBitmap(200, 260, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
        return Uri.fromFile(file)
    }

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

    private fun checkStartup(removeBackup: Boolean) = runBlocking {
        val doc = seed()
        val saved = checkNotNull(repo.saveEditedPagesDocument(doc, listOf(1, 0), false))
        val file = File(saved.pdfPath)
        val thumb = saved.thumbnailPath?.let(::File)
        val bytes = file.readBytes()
        check(bytes.isNotEmpty())
        check(File(docs, "metadata.json").delete())
        if (removeBackup) check(File(docs, "metadata.json.bak").delete())

        val restarted = DocumentRepository(context)
        val visible = restarted.loadDocuments()
        restarted.loadFolders()
        restarted.cleanupOrphanedFilesIfIdle()
        assertTrue("The only remaining PDF must be preserved", file.isFile)
        assertTrue("The preserved PDF must be unchanged", bytes.contentEquals(file.readBytes()))
        if (thumb != null) {
            assertTrue("The edited document thumbnail must be preserved", thumb.isFile)
        }
        if (!removeBackup) {
            assertEquals(saved.pdfPath, visible.single().pdfPath)
            assertFalse(restarted.hasUnindexedLibraryFiles)
        } else {
            assertTrue("Unindexed files must not be exposed without a trusted index", visible.isEmpty())
            assertTrue("Missing both indexes with existing PDFs must surface recovery state", restarted.hasUnindexedLibraryFiles)
        }
    }

    @Test
    fun missingPrimaryUsesBackup() = checkStartup(false)

    @Test
    fun missingBothIndexesMustPreserveEditedFile() = checkStartup(true)

    @Test
    fun missingBothIndexesMustPreserveAppendedFileAcrossRepeatedRestartsAndFutureWrites() = runBlocking {
        val doc = seed()
        val imgUri = createTempJpeg("append_page.jpg", Color.BLUE)
        val appended = checkNotNull(repo.appendPagesToDocument(doc, listOf(imgUri))).document
        val appendedFile = File(appended.pdfPath)
        val appendedThumb = appended.thumbnailPath?.let(::File)
        val appendedBytes = appendedFile.readBytes()
        assertTrue(appendedFile.name.startsWith("BestScan_Updated_"))
        assertTrue(appendedBytes.isNotEmpty())

        // Remove BOTH metadata indexes
        assertTrue(File(docs, "metadata.json").delete())
        assertTrue(File(docs, "metadata.json.bak").delete())

        // Repeated restarts must preserve the appended file and keep recovery state surfaced
        repeat(3) {
            val restarted = DocumentRepository(context)
            val visible = restarted.loadDocuments()
            restarted.loadFolders()
            restarted.cleanupOrphanedFilesIfIdle()
            assertTrue("Unindexed appended PDF must not be exposed", visible.isEmpty())
            assertTrue("Recovery-required state must persist across restarts", restarted.hasUnindexedLibraryFiles)
            assertTrue("Appended PDF must remain on disk", appendedFile.isFile)
            assertTrue("Appended PDF bytes must remain intact", appendedBytes.contentEquals(appendedFile.readBytes()))
            if (appendedThumb != null) {
                assertTrue("Appended thumbnail must remain on disk", appendedThumb.isFile)
            }
        }

        // Future write (importing a new healthy document) must STILL preserve the unindexed appended file
        // AND keep the persistent recovery state active across subsequent restarts!
        val afterRestart = DocumentRepository(context)
        val newImg = createTempJpeg("fresh_after_missing_index.jpg", Color.GREEN)
        val created = afterRestart.importImagesAsDocument(listOf(newImg))
        assertNotNull("Users must not be permanently locked out of creating healthy documents", created)
        afterRestart.cleanupOrphanedFilesIfIdle()

        assertTrue("Previously unindexed appended PDF must survive future writes", appendedFile.isFile)
        assertTrue(appendedBytes.contentEquals(appendedFile.readBytes()))
        if (appendedThumb != null) {
            assertTrue("Previously unindexed thumbnail must survive future writes", appendedThumb.isFile)
        }
        assertTrue("Persistent recovery marker file must exist", File(docs, "recovery_unindexed.json").isFile)

        // Simulate process recreation / fresh restart AFTER new healthy document was created
        val postWriteRestart = DocumentRepository(context)
        val postWriteVisible = postWriteRestart.loadDocuments()
        assertEquals("Healthy document must remain visible and usable", 1, postWriteVisible.size)
        assertTrue(
            "Recovery state MUST persist after creating a new document and restarting",
            postWriteRestart.hasUnindexedLibraryFiles
        )
        assertTrue(postWriteRestart.unindexedRecoveryFileCount >= 1)
    }

    @Test
    fun importingPdfDuringRecovery_keepsProtectedUnindexedFileInaccessibleAndMarkerPersistent() = runBlocking {
        val doc = seed()
        // Protect original document with a PIN & real Android Keystore encryption
        val pinRes = repo.updateDocumentPin(doc.id, "2468")
        assertTrue(pinRes is PinUpdateResult.Success)
        val lockedPdf = File(doc.pdfPath)
        val lockedBytes = lockedPdf.readBytes()
        assertTrue(com.bestscan.app.util.DocumentCrypto.isEncrypted(lockedPdf))

        // Delete both indexes
        assertTrue(File(docs, "metadata.json").delete())
        assertTrue(File(docs, "metadata.json.bak").delete())

        // Restart detects unindexed encrypted file and NEVER exposes it
        val restarted = DocumentRepository(context)
        assertTrue(restarted.loadDocuments().isEmpty())
        assertTrue(restarted.hasUnindexedLibraryFiles)
        assertTrue(com.bestscan.app.util.DocumentCrypto.isEncrypted(lockedPdf))

        // Create an external PDF to import during recovery
        val externalPdf = File(tmp.root, "external_import.pdf")
        val out = PdfDocument()
        try {
            val page = out.startPage(PdfDocument.PageInfo.Builder(200, 300, 1).create())
            page.canvas.drawColor(Color.YELLOW)
            out.finishPage(page)
            externalPdf.outputStream().use { out.writeTo(it) }
        } finally {
            out.close()
        }
        val imported = restarted.importPdfFile(Uri.fromFile(externalPdf), "Imported Healthy.pdf")
        assertNotNull("Importing a new PDF during recovery must succeed", imported)

        // Restart again: imported healthy doc is visible, protected unindexed file stays hidden & encrypted,
        // and the persistent recovery warning remains active!
        val restartedAgain = DocumentRepository(context)
        val visible = restartedAgain.loadDocuments()
        assertEquals(1, visible.size)
        assertEquals("Imported Healthy", visible.single().name)
        assertTrue(restartedAgain.hasUnindexedLibraryFiles)
        assertTrue(lockedPdf.isFile)
        assertTrue(lockedBytes.contentEquals(lockedPdf.readBytes()))
        assertTrue(com.bestscan.app.util.DocumentCrypto.isEncrypted(lockedPdf))
    }

    @Test
    fun verifiedBackupResolution_clearsPersistentRecoveryMarker() = runBlocking {
        val doc = seed()
        val saved = checkNotNull(repo.saveEditedPagesDocument(doc, listOf(1, 0), false))
        val backupBytes = File(docs, "metadata.json.bak").readBytes()

        // Remove both indexes -> restart persists recovery_unindexed.json
        assertTrue(File(docs, "metadata.json").delete())
        assertTrue(File(docs, "metadata.json.bak").delete())

        val missingRepo = DocumentRepository(context)
        assertTrue(missingRepo.loadDocuments().isEmpty())
        assertTrue(missingRepo.hasUnindexedLibraryFiles)
        assertTrue(File(docs, "recovery_unindexed.json").isFile)

        // Restore verified backup -> restart recovers document and clears recovery marker
        File(docs, "metadata.json.bak").writeBytes(backupBytes)
        val recoveredRepo = DocumentRepository(context)
        val visible = recoveredRepo.loadDocuments()
        assertEquals(1, visible.size)
        assertEquals(saved.pdfPath, visible.single().pdfPath)
        assertFalse("Verified recovery must clear missing-index recovery state", recoveredRepo.hasUnindexedLibraryFiles)
        assertEquals(0, recoveredRepo.unindexedRecoveryFileCount)
        assertFalse(File(docs, "recovery_unindexed.json").exists())
    }

    @Test
    fun freshInstallIsDistinguishedFromUnindexedLibrary() = runBlocking {
        // Ensure documents dir exists and is completely empty (truly fresh install)
        assertTrue(docs.listFiles().orEmpty().isEmpty())

        val freshRepo = DocumentRepository(context)
        val visible = freshRepo.loadDocuments()
        freshRepo.loadFolders()
        freshRepo.cleanupOrphanedFilesIfIdle()

        assertTrue(visible.isEmpty())
        assertFalse("Fresh install must not raise missing-index recovery", freshRepo.hasUnindexedLibraryFiles)
        assertFalse("Fresh install must not report metadata corruption", freshRepo.hasCorruptedMetadata)
        assertFalse(File(docs, "recovery_unindexed.json").exists())

        // First document creation on a fresh install succeeds normally without false recovery warning
        val firstImg = createTempJpeg("first_scan.jpg", Color.CYAN)
        val created = freshRepo.importImagesAsDocument(listOf(firstImg))
        assertNotNull(created)
        val reloaded = DocumentRepository(context)
        assertEquals(1, reloaded.loadDocuments().size)
        assertFalse(reloaded.hasUnindexedLibraryFiles)
        assertFalse(File(docs, "recovery_unindexed.json").exists())
    }

    @Test
    fun bothIndexesCorruptedPreservesEditedFileAcrossRepeatedRestarts() = runBlocking {
        val doc = seed()
        val saved = checkNotNull(repo.saveEditedPagesDocument(doc, listOf(1, 0), false))
        val file = File(saved.pdfPath)
        val bytes = file.readBytes()

        File(docs, "metadata.json").writeText("{corrupt_primary")
        File(docs, "metadata.json.bak").writeText("{corrupt_backup")

        repeat(2) {
            val restarted = DocumentRepository(context)
            val visible = restarted.loadDocuments()
            restarted.loadFolders()
            restarted.cleanupOrphanedFilesIfIdle()
            assertTrue(visible.isEmpty())
            assertTrue("Both corrupted indexes must report corruption", restarted.hasCorruptedMetadata)
            assertTrue("Edited PDF must be preserved when both indexes are corrupted", file.isFile)
            assertTrue(bytes.contentEquals(file.readBytes()))
        }
    }

    @Test
    fun explicitDeletionStillRemovesDeletedDocumentAndThumbnail() = runBlocking {
        val doc = seed()
        val saved = checkNotNull(repo.saveEditedPagesDocument(doc, listOf(1, 0), false))
        val pdfFile = File(saved.pdfPath)
        val thumbFile = saved.thumbnailPath?.let(::File)
        assertTrue(pdfFile.isFile)

        val deleteRes = repo.deleteDocumentsResult(setOf(saved.id))
        assertTrue(deleteRes is RepositoryMutationResult.Success)
        assertFalse("Explicit deletion must remove the deleted PDF", pdfFile.exists())
        if (thumbFile != null) {
            assertFalse("Explicit deletion must remove the deleted thumbnail", thumbFile.exists())
        }

        val reloaded = DocumentRepository(context)
        assertTrue(reloaded.loadDocuments().isEmpty())
        assertFalse("Explicitly emptied library must not trigger missing-index recovery", reloaded.hasUnindexedLibraryFiles)
        assertFalse(File(docs, "recovery_unindexed.json").exists())
    }
}
