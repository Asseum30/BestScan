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

    @Test
    fun firstScanFailureOnFreshLibrary_cleansUpCandidatePdfWithoutMissingIndexNoticeAndAllowsRetry() = runBlocking {
        // Entirely fresh library: neither metadata.json nor metadata.json.bak exists, zero files on disk
        assertTrue(docs.listFiles().orEmpty().isEmpty())
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as android.app.Application
        val draftsDir = tmp.newFolder("studio_drafts_fresh")
        val prefsName = "test_prefs_fresh_${java.util.UUID.randomUUID()}"
        val isolatedRepo = DocumentRepository(context)
        val vm = com.bestscan.app.viewmodel.BestScanViewModel(
            application = app,
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
            repository = isolatedRepo,
            prefs = PreferencesManager(app, prefsName, syncSystemPerAppLocale = false),
            studioDraftStore = StudioDraftStore(draftsDir)
        )
        try {
            val startWait = System.currentTimeMillis()
            while (!vm.uiState.value.libraryLoaded && System.currentTimeMillis() - startWait < 8_000L) {
                kotlinx.coroutines.delay(50L)
            }
            val scanImg = createTempJpeg("fresh_first_scan.jpg", Color.MAGENTA)
            vm.pendingScanMode = com.bestscan.app.viewmodel.ScanModeRequest.DOCUMENT
            vm.handleScanResult(null, 1, listOf(scanImg), { _, _, _ -> }, {})
            val stageWait = System.currentTimeMillis()
            while (vm.uiState.value.studioSession == null && System.currentTimeMillis() - stageWait < 8_000L) {
                kotlinx.coroutines.delay(50L)
            }
            assertNotNull("Studio draft must be staged", vm.uiState.value.studioSession)

            // Inject ENOSPC after PDF creation on the very first save (no metadata.json / .bak yet!)
            isolatedRepo.onOutputCreatedForTest = { throw java.io.IOException("ENOSPC: No space left on device") }
            val failLatch = java.util.concurrent.CountDownLatch(1)
            val errKind = java.util.concurrent.atomic.AtomicReference<com.bestscan.app.domain.OperationErrorKind?>(null)
            vm.completeStudioSession(
                shareAfterSave = false,
                onSaved = { _, _ -> failLatch.countDown() },
                onError = { errKind.set(it); failLatch.countDown() }
            )
            assertTrue(failLatch.await(15, java.util.concurrent.TimeUnit.SECONDS))
            isolatedRepo.onOutputCreatedForTest = null

            assertEquals(com.bestscan.app.domain.OperationErrorKind.LOW_STORAGE, errKind.get())
            val remainingPdfs = docs.listFiles()?.filter { it.isFile && it.extension.equals("pdf", true) }.orEmpty()
            val remainingThumbs = docs.listFiles()?.filter { it.isFile && it.name.startsWith("thumb_") }.orEmpty()
            assertEquals("Failed first scan must leave ZERO unindexed PDFs", 0, remainingPdfs.size)
            assertEquals("Failed first scan must leave ZERO orphan thumbnails", 0, remainingThumbs.size)
            assertFalse("Failed first scan must NOT trigger missing-index recovery", isolatedRepo.hasUnindexedLibraryFiles)
            assertFalse("recovery_unindexed.json must NOT be created", File(docs, "recovery_unindexed.json").exists())
            assertFalse(vm.uiState.value.missingIndexRecoveryRequired)
            assertNotNull("User's Studio draft must remain open for retry", vm.uiState.value.studioSession)

            // Retry save cleanly -> succeeds with 1 document and zero recovery warnings
            val retryLatch = java.util.concurrent.CountDownLatch(1)
            val savedDoc = java.util.concurrent.atomic.AtomicReference<ScannedDocument?>(null)
            vm.completeStudioSession(
                shareAfterSave = false,
                onSaved = { doc, _ -> savedDoc.set(doc); retryLatch.countDown() },
                onError = { retryLatch.countDown() }
            )
            assertTrue(retryLatch.await(15, java.util.concurrent.TimeUnit.SECONDS))
            assertNotNull("Retry after first-scan failure must succeed", savedDoc.get())
            assertEquals(1, isolatedRepo.loadDocuments().size)
            assertFalse(isolatedRepo.hasUnindexedLibraryFiles)
        } finally {
            app.deleteSharedPreferences(prefsName)
        }
    }

    @Test
    fun firstScanFailureWithGenuinePreExistingUnindexedPdf_preservesUnindexedFileAndCleansOnlyCandidate() = runBlocking {
        // Place a genuine pre-existing unindexed PDF in docsDir with NO metadata.json and NO metadata.json.bak
        val genuineUnindexed = File(docs, "BestScan_PreExisting_User.pdf")
        val pdf = PdfDocument()
        try {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(250, 350, 1).create())
            page.canvas.drawColor(Color.LTGRAY)
            pdf.finishPage(page)
            genuineUnindexed.outputStream().use { pdf.writeTo(it) }
        } finally {
            pdf.close()
        }
        val genuineBytes = genuineUnindexed.readBytes()
        assertTrue(genuineBytes.isNotEmpty())
        assertFalse(File(docs, "metadata.json").exists())
        assertFalse(File(docs, "metadata.json.bak").exists())

        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as android.app.Application
        val draftsDir = tmp.newFolder("studio_drafts_preexisting")
        val prefsName = "test_prefs_preexisting_${java.util.UUID.randomUUID()}"
        val isolatedRepo = DocumentRepository(context)
        val vm = com.bestscan.app.viewmodel.BestScanViewModel(
            application = app,
            savedStateHandle = androidx.lifecycle.SavedStateHandle(),
            repository = isolatedRepo,
            prefs = PreferencesManager(app, prefsName, syncSystemPerAppLocale = false),
            studioDraftStore = StudioDraftStore(draftsDir)
        )
        try {
            val startWait = System.currentTimeMillis()
            while (!vm.uiState.value.libraryLoaded && System.currentTimeMillis() - startWait < 8_000L) {
                kotlinx.coroutines.delay(50L)
            }
            assertTrue("Genuine pre-existing unindexed PDF must trigger recovery", isolatedRepo.hasUnindexedLibraryFiles)

            val scanImg = createTempJpeg("scan_alongside_unindexed.jpg", Color.GREEN)
            vm.pendingScanMode = com.bestscan.app.viewmodel.ScanModeRequest.DOCUMENT
            vm.handleScanResult(null, 1, listOf(scanImg), { _, _, _ -> }, {})
            val stageWait = System.currentTimeMillis()
            while (vm.uiState.value.studioSession == null && System.currentTimeMillis() - stageWait < 8_000L) {
                kotlinx.coroutines.delay(50L)
            }
            assertNotNull(vm.uiState.value.studioSession)

            // Inject ENOSPC after candidate PDF creation -> must delete ONLY candidate, NOT genuineUnindexed!
            isolatedRepo.onOutputCreatedForTest = { throw java.io.IOException("ENOSPC: No space left on device") }
            val failLatch = java.util.concurrent.CountDownLatch(1)
            vm.completeStudioSession(
                shareAfterSave = false,
                onSaved = { _, _ -> failLatch.countDown() },
                onError = { failLatch.countDown() }
            )
            assertTrue(failLatch.await(15, java.util.concurrent.TimeUnit.SECONDS))
            isolatedRepo.onOutputCreatedForTest = null

            val remainingPdfs = docs.listFiles()?.filter { it.isFile && it.extension.equals("pdf", true) }.orEmpty()
            assertEquals("Only the genuine pre-existing unindexed PDF should remain", listOf(genuineUnindexed.name), remainingPdfs.map { it.name })
            assertTrue("Genuine pre-existing unindexed PDF bytes must be untouched", genuineBytes.contentEquals(genuineUnindexed.readBytes()))
            assertTrue("Missing-index recovery must stay active for the genuine file", isolatedRepo.hasUnindexedLibraryFiles)
            assertNotNull("Draft must remain available for retry", vm.uiState.value.studioSession)

            // Retry succeeds: 1 new indexed doc + genuine pre-existing unindexed PDF still preserved & flagged!
            val retryLatch = java.util.concurrent.CountDownLatch(1)
            val savedDoc = java.util.concurrent.atomic.AtomicReference<ScannedDocument?>(null)
            vm.completeStudioSession(
                shareAfterSave = false,
                onSaved = { doc, _ -> savedDoc.set(doc); retryLatch.countDown() },
                onError = { retryLatch.countDown() }
            )
            assertTrue(retryLatch.await(15, java.util.concurrent.TimeUnit.SECONDS))
            assertNotNull(savedDoc.get())
            assertEquals(1, isolatedRepo.loadDocuments().size)
            assertTrue(genuineUnindexed.isFile)
            assertTrue(genuineBytes.contentEquals(genuineUnindexed.readBytes()))
            assertTrue(isolatedRepo.hasUnindexedLibraryFiles)
        } finally {
            app.deleteSharedPreferences(prefsName)
        }
    }
}
