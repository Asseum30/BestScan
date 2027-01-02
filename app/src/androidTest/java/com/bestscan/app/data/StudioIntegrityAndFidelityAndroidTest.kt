package com.bestscan.app.data

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.bestscan.app.domain.DocumentUseCases
import com.bestscan.app.domain.OperationErrorKind
import com.bestscan.app.domain.OperationResult
import com.bestscan.app.util.DocumentCrypto
import com.bestscan.app.util.DrawStroke
import com.bestscan.app.util.ScanFilter
import com.bestscan.app.util.StudioPageState
import com.bestscan.app.viewmodel.BestScanViewModel
import com.bestscan.app.viewmodel.ScanModeRequest
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Real-device/emulator Android instrumentation tests for Studio data integrity,
 * partial-save prevention, digital PDF preservation, cold-restart draft recovery,
 * retry-safe commit idempotency, draft persistence failure recovery, and safe Retake.
 *
 * Strictly uses an isolated [TemporaryFolder] root and per-test SharedPreferences so
 * real application `filesDir/documents`, `filesDir/studio_drafts`, and user preferences
 * are NEVER touched or deleted.
 */
@RunWith(AndroidJUnit4::class)
class StudioIntegrityAndFidelityAndroidTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var app: Application
    private lateinit var isolatedContext: Context
    private lateinit var isolatedRoot: File
    private lateinit var docsDir: File
    private lateinit var draftsDir: File
    private lateinit var fixtureDir: File
    private lateinit var prefsName: String

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(app)
        isolatedRoot = tmp.newFolder("isolated_app_files")
        docsDir = File(isolatedRoot, "documents").apply { mkdirs() }
        draftsDir = File(isolatedRoot, "studio_drafts").apply { mkdirs() }
        fixtureDir = tmp.newFolder("fixtures")
        prefsName = "test_studio_integrity_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        isolatedContext = object : ContextWrapper(app) {
            override fun getFilesDir(): File = isolatedRoot
            override fun getCacheDir(): File = File(isolatedRoot, "cache").apply { mkdirs() }
        }
    }

    @After
    fun tearDown() {
        app.deleteSharedPreferences(prefsName)
    }

    private fun newIsolatedRepo(): DocumentRepository = DocumentRepository(isolatedContext)

    private fun newIsolatedPrefs(): PreferencesManager =
        PreferencesManager(app, prefsName, syncSystemPerAppLocale = false)

    private fun newIsolatedViewModel(
        repo: DocumentRepository = newIsolatedRepo(),
        draftStore: StudioDraftStore = StudioDraftStore(draftsDir)
    ): BestScanViewModel = BestScanViewModel(
        application = app,
        savedStateHandle = SavedStateHandle(),
        repository = repo,
        prefs = newIsolatedPrefs(),
        studioDraftStore = draftStore
    )

    private fun createValidJpeg(name: String, label: String, color: Int = Color.BLUE): File {
        val out = File(fixtureDir, name)
        val bmp = Bitmap.createBitmap(420, 600, Bitmap.Config.ARGB_8888)
        Canvas(bmp).apply {
            drawColor(Color.WHITE)
            drawText(label, 60f, 200f, Paint().apply { this.color = color; textSize = 36f })
        }
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        bmp.recycle()
        return out
    }

    private fun createMalformedJpeg(name: String): File =
        File(fixtureDir, name).apply { writeBytes("NOT_A_VALID_JPEG_CORRUPT_PAYLOAD".toByteArray()) }

    private fun createTwoPageSearchableDigitalPdf(name: String): File {
        val file = File(fixtureDir, name)
        PDDocument().use { doc ->
            val page1 = PDPage(PDRectangle(612f, 792f))
            doc.addPage(page1)
            PDPageContentStream(doc, page1).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 16f)
                cs.newLineAtOffset(72f, 700f)
                cs.showText("ALPHA_DIGITAL_PAGE_ONE_991")
                cs.endText()
            }

            val page2 = PDPage(PDRectangle(500f, 700f))
            doc.addPage(page2)
            PDPageContentStream(doc, page2).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 16f)
                cs.newLineAtOffset(72f, 600f)
                cs.showText("BETA_DIGITAL_PAGE_TWO_882")
                cs.endText()
            }
            doc.save(file)
        }
        return file
    }

    private fun countPdfFilesInDocsDir(): List<File> =
        docsDir.listFiles()?.filter { it.isFile && it.extension.equals("pdf", ignoreCase = true) }.orEmpty()

    private suspend fun waitUntil(timeoutMs: Long = 8_000L, predicate: () -> Boolean) {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            if (predicate()) return
            delay(50L)
        }
    }

    @Test
    fun partialMalformedJpeg_abortsReplacementWithoutDataLoss_andDeliberateDeleteSucceeds_unlockedAndLocked() = runBlocking {
        val jpg1 = createValidJpeg("p1.jpg", "Page 1")
        val jpg2 = createValidJpeg("p2.jpg", "Page 2")
        val badJpg = createMalformedJpeg("bad.jpg")

        for (locked in listOf(false, true)) {
            docsDir.deleteRecursively()
            docsDir.mkdirs()
            val repo = newIsolatedRepo()
            val baseline = repo.saveDocumentFromImageFiles("TwoPageDoc", listOf(jpg1, jpg2), "PDF", false)
            assertNotNull(baseline)
            val targetDoc = if (locked) {
                val res = repo.updateDocumentPin(baseline!!.id, "1234")
                assertTrue(res is PinUpdateResult.Success)
                repo.loadDocuments().first { it.id == baseline.id }
            } else {
                baseline!!
            }

            val origPdfFile = File(targetDoc.pdfPath)
            val origBytes = origPdfFile.readBytes()
            val metaFile = File(docsDir, "metadata.json")
            val bakFile = File(docsDir, "metadata.json.bak")
            val origMetaBytes = metaFile.readBytes()
            val origBakBytes = bakFile.readBytes()
            val pdfsBefore = countPdfFilesInDocsDir().map { it.name }.toSet()

            // Attempt replacement with 1 valid + 1 malformed JPEG -> MUST FAIL COMPLETELY
            val failedReplace = repo.replaceDocumentFromImageFiles(targetDoc, listOf(jpg1, badJpg), "ShouldNotCommit")
            assertNull("Partial malformed replacement must fail (locked=$locked)", failedReplace)
            assertTrue("Original PDF must remain intact", origPdfFile.exists())
            assertArrayEquals("Original PDF bytes must be untouched", origBytes, origPdfFile.readBytes())
            assertArrayEquals("Primary metadata must be untouched", origMetaBytes, metaFile.readBytes())
            assertArrayEquals("Backup metadata must be untouched", origBakBytes, bakFile.readBytes())
            assertEquals("No orphaned PDF may remain in docsDir", pdfsBefore, countPdfFilesInDocsDir().map { it.name }.toSet())

            // Retry with 2 valid JPEGs -> MUST SUCCEED
            val retried = repo.replaceDocumentFromImageFiles(targetDoc, listOf(jpg1, jpg2), "RetriedDoc")
            assertNotNull("Valid retry must succeed (locked=$locked)", retried)
            assertEquals(2, retried!!.pageCount)
            if (locked) {
                assertTrue("Locked replaced PDF must remain encrypted", DocumentCrypto.isEncrypted(File(retried.pdfPath)))
            }

            // Contrast: deliberate deletion of 1 page (1 valid JPEG) -> MUST SUCCEED
            val deliberateOnePage = repo.replaceDocumentFromImageFiles(retried, listOf(jpg1), "OnePageDeliberate")
            assertNotNull("Deliberate removal of one page must succeed (locked=$locked)", deliberateOnePage)
            assertEquals(1, deliberateOnePage!!.pageCount)
            if (locked) {
                assertTrue(DocumentCrypto.isEncrypted(File(deliberateOnePage.pdfPath)))
            }
        }
    }

    @Test
    fun injectedIoExceptionAfterOutputCreation_cleansOrphanAndClassifiesLowStorage() = runBlocking {
        val repo = newIsolatedRepo()
        val useCases = DocumentUseCases(isolatedContext, repo)
        val jpg1 = createValidJpeg("io_p1.jpg", "IO 1")
        val jpg2 = createValidJpeg("io_p2.jpg", "IO 2")

        // 1. Existing document replacement fails with injected ENOSPC IOException after candidate PDF creation
        val baseline = repo.saveDocumentFromImageFiles("BaseDoc", listOf(jpg1, jpg2), "PDF", false)!!
        val origBytes = File(baseline.pdfPath).readBytes()
        val pdfsBefore = countPdfFilesInDocsDir().map { it.name }.toSet()

        repo.onOutputCreatedForTest = { throw IOException("ENOSPC: No space left on device") }
        val replaceRes = useCases.saveStudioEditedDocument(
            sourceDoc = baseline,
            pages = listOf(StudioPageState(sourceFile = jpg1, sourcePageIndex = 0, rotationDegrees = 90)),
            newName = "ShouldFail"
        )
        repo.onOutputCreatedForTest = null

        assertTrue(replaceRes is OperationResult.Failure)
        assertEquals(OperationErrorKind.LOW_STORAGE, (replaceRes as OperationResult.Failure).kind)
        assertArrayEquals("Original PDF bytes must remain intact", origBytes, File(baseline.pdfPath).readBytes())
        assertEquals("Uncommitted candidate PDF must be cleaned up", pdfsBefore, countPdfFilesInDocsDir().map { it.name }.toSet())

        // 2. New scan save fails with injected IOException -> zero orphan left behind
        repo.onOutputCreatedForTest = { throw IOException("ENOSPC: No space left on device") }
        val newRes = useCases.saveStudioNewDocument(
            pages = listOf(StudioPageState(sourceFile = jpg1)),
            title = "FailedNewScan",
            scanMode = "PDF",
            applyTimestamp = false
        )
        repo.onOutputCreatedForTest = null

        assertTrue(newRes is OperationResult.Failure)
        assertEquals(OperationErrorKind.LOW_STORAGE, (newRes as OperationResult.Failure).kind)
        assertEquals("Failed new scan must leave zero orphan PDFs", pdfsBefore, countPdfFilesInDocsDir().map { it.name }.toSet())
    }

    @Test
    fun stageUrisForStudio_partialMalformedInput_abortsAndCleansUpAllStagedFiles() = runBlocking {
        val repo = newIsolatedRepo()
        val useCases = DocumentUseCases(isolatedContext, repo)
        val good = createValidJpeg("stage_good.jpg", "Good")
        val bad = createMalformedJpeg("stage_bad.jpg")
        val stageDir = File(fixtureDir, "stage_partial")

        val res = useCases.stageUrisForStudio(listOf(Uri.fromFile(good), Uri.fromFile(bad)), stageDir)
        assertTrue("Partial invalid URI staging must fail", res is OperationResult.Failure)
        val remaining = stageDir.listFiles().orEmpty()
        assertEquals("Staging dir must have zero leftover files after partial failure", 0, remaining.size)
    }

    @Test
    fun twoPageDigitalPdf_noOpRenameAndSinglePageEdit_preservesSearchableTextAndGeometry_unlockedAndLocked() = runBlocking {
        for (locked in listOf(false, true)) {
            docsDir.deleteRecursively()
            docsDir.mkdirs()
            val repo = newIsolatedRepo()
            val useCases = DocumentUseCases(isolatedContext, repo)
            val digitalPdf = createTwoPageSearchableDigitalPdf("digital_${locked}.pdf")
            val imported = repo.importPdfFile(Uri.fromFile(digitalPdf), "DigitalContract")!!
            val doc = if (locked) {
                assertTrue(repo.updateDocumentPin(imported.id, "4321") is PinUpdateResult.Success)
                repo.loadDocuments().first { it.id == imported.id }
            } else {
                imported
            }

            val origPath = doc.pdfPath
            val origBytes = File(origPath).readBytes()

            // Stage previews for Studio
            val sessionDir = File(fixtureDir, "studio_digital_$locked")
            val stagedRes = useCases.stagePdfForStudio(doc, sessionDir)
            assertTrue(stagedRes is OperationResult.Success)
            val stagedFiles = (stagedRes as OperationResult.Success).value
            assertEquals(2, stagedFiles.size)
            if (locked) {
                assertTrue("Locked staged previews must be encrypted on disk", stagedFiles.all { DocumentCrypto.isEncrypted(it) })
            }

            val unchangedPages = stagedFiles.mapIndexed { idx, file ->
                StudioPageState(sourceFile = file, sourcePageIndex = idx)
            }

            // 1. No-op save must be 100% byte-identical and keep exact path
            val noOpRes = repo.replaceDocumentFromStudioPages(doc, unchangedPages, doc.name, doc.pdfPath, doc.pageCount)
            assertNotNull(noOpRes)
            assertEquals(origPath, noOpRes!!.pdfPath)
            assertArrayEquals("No-op save must be byte-identical (locked=$locked)", origBytes, File(noOpRes.pdfPath).readBytes())

            // 2. Rename-only save must update metadata only and keep exact PDF bytes/path
            val renameRes = repo.replaceDocumentFromStudioPages(noOpRes, unchangedPages, "DigitalContract Renamed", noOpRes.pdfPath, noOpRes.pageCount)
            assertNotNull(renameRes)
            assertEquals("DigitalContract Renamed", renameRes!!.name)
            assertEquals(origPath, renameRes.pdfPath)
            assertArrayEquals("Rename-only save must be byte-identical (locked=$locked)", origBytes, File(renameRes.pdfPath).readBytes())

            // 3. Visually edit ONLY Page 2 (filter + pageTitle); leave Page 1 untouched
            val mixedPages = listOf(
                unchangedPages[0],
                unchangedPages[1].copy(filter = ScanFilter.MAGIC, pageTitle = "Edited Page 2")
            )
            val editedRes = repo.replaceDocumentFromStudioPages(renameRes, mixedPages, renameRes.name, renameRes.pdfPath, renameRes.pageCount)
            assertNotNull(editedRes)
            assertEquals(2, editedRes!!.pageCount)
            if (locked) {
                assertTrue("Edited locked PDF must stay encrypted", DocumentCrypto.isEncrypted(File(editedRes.pdfPath)))
            }

            // Verify unchanged Page 1 still has searchable digital text AND exact 612x792 geometry!
            val (readableOut, isTemp) = DocumentCrypto.prepareReadableFile(isolatedContext, File(editedRes.pdfPath), "pdf")
            try {
                PDDocument.load(readableOut).use { outDoc ->
                    assertEquals(2, outDoc.numberOfPages)
                    val p1Box = outDoc.getPage(0).mediaBox
                    assertEquals(612f, p1Box.width, 0.5f)
                    assertEquals(792f, p1Box.height, 0.5f)

                    val stripper = PDFTextStripper().apply {
                        startPage = 1
                        endPage = 1
                    }
                    val page1Text = stripper.getText(outDoc)
                    assertTrue(
                        "Unchanged Page 1 must preserve searchable text (locked=$locked), got: $page1Text",
                        page1Text.contains("ALPHA_DIGITAL_PAGE_ONE_991")
                    )
                }
            } finally {
                if (isTemp) readableOut.delete()
            }
        }
    }

    @Test
    fun coldViewModelRestart_recoversStagedScanDraftWithoutDuplicatesAndCleansUpAfterCommitAndDiscard() = runBlocking {
        val jpg1 = createValidJpeg("pd_p1.jpg", "Scan 1")
        val jpg2 = createValidJpeg("pd_p2.jpg", "Scan 2")
        val origBytes1 = jpg1.readBytes()
        val origBytes2 = jpg2.readBytes()

        // 1. First ViewModel stages a 2-page scan and edits Page 1 (auto-persisted without calling flush!)
        val vm1 = newIsolatedViewModel()
        waitUntil { vm1.uiState.value.libraryLoaded }
        vm1.pendingScanMode = ScanModeRequest.DOCUMENT
        vm1.handleScanResult(
            pdfUri = null,
            pdfPageCount = 2,
            pageImageUris = listOf(Uri.fromFile(jpg1), Uri.fromFile(jpg2)),
            onSuccess = { _, _, _ -> },
            onError = {}
        )
        waitUntil { vm1.uiState.value.studioSession != null }
        vm1.updateStudioTitle("ProcessDeathDoc")
        vm1.updateStudioPage(0) {
            it.copy(
                filter = ScanFilter.MAGIC,
                rotationDegrees = 90,
                strokes = listOf(DrawStroke(listOf(0.1f to 0.2f, 0.5f to 0.5f), Color.RED, 0.02f)),
                pageTitle = "Header 1"
            )
        }
        vm1.selectStudioPage(1)
        // Wait purely for automatic background durability acknowledgement (no explicit flush call!)
        waitUntil { vm1.uiState.value.studioSession?.draftDurablyPersisted == true }
        assertEquals("No library document should exist before explicit Save", 0, vm1.repository.loadDocuments().size)

        // 2. Simulate cold ViewModel relaunch (brand-new ViewModel + empty SavedStateHandle)
        val vm2 = newIsolatedViewModel()
        waitUntil { vm2.uiState.value.libraryLoaded && vm2.uiState.value.studioSession != null }

        val recovered = vm2.uiState.value.studioSession
        assertNotNull("Durable draft must survive cold restart", recovered)
        assertEquals("ProcessDeathDoc", recovered!!.currentTitle)
        assertEquals(2, recovered.pages.size)
        assertEquals(1, recovered.selectedPageIndex)
        assertEquals(ScanFilter.MAGIC, recovered.pages[0].filter)
        assertEquals(90, recovered.pages[0].rotationDegrees)
        assertEquals("Header 1", recovered.pages[0].pageTitle)
        assertEquals(1, recovered.pages[0].strokes.size)
        assertArrayEquals("Page 1 bytes must match exact original scan", origBytes1, recovered.pages[0].sourceFile.readBytes())
        assertArrayEquals("Page 2 bytes must match exact original scan", origBytes2, recovered.pages[1].sourceFile.readBytes())
        assertEquals("No duplicate entries in library before save", 0, vm2.repository.loadDocuments().size)

        // 3. Commit the restored draft -> verify exactly 1 library doc and manifest cleaned up
        val savedLatch = CountDownLatch(1)
        val savedDocRef = AtomicReference<com.bestscan.app.model.ScannedDocument?>(null)
        vm2.completeStudioSession(
            shareAfterSave = false,
            onSaved = { doc, _ -> savedDocRef.set(doc); savedLatch.countDown() },
            onError = { savedLatch.countDown() }
        )
        assertTrue(savedLatch.await(15, TimeUnit.SECONDS))
        assertNotNull(savedDocRef.get())
        assertEquals(1, vm2.repository.loadDocuments().size)
        assertEquals(2, savedDocRef.get()!!.pageCount)

        // 4. Third cold relaunch must NEVER resurrect the already-committed draft
        val vm3 = newIsolatedViewModel()
        waitUntil { vm3.uiState.value.libraryLoaded }
        delay(250L)
        assertNull("Committed draft must never resurrect on restart", vm3.uiState.value.studioSession)

        // 5. Stage another scan, explicitly discard it, verify 4th cold relaunch never resurrects it
        vm3.pendingScanMode = ScanModeRequest.DOCUMENT
        vm3.handleScanResult(null, 1, listOf(Uri.fromFile(jpg1)), { _, _, _ -> }, {})
        waitUntil { vm3.uiState.value.studioSession != null }
        vm3.cancelStudioSession()
        assertTrue(vm3.flushPendingDraftPersistence())

        val vm4 = newIsolatedViewModel()
        waitUntil { vm4.uiState.value.libraryLoaded }
        delay(250L)
        assertNull("Explicitly discarded draft must never resurrect on restart", vm4.uiState.value.studioSession)
    }

    @Test
    fun interruptedCommitBeforeDraftCleanup_reconcilesWithoutDuplicateOnRestartAndRetry() = runBlocking {
        val jpg1 = createValidJpeg("idem_1.jpg", "Idem 1")
        val jpg2 = createValidJpeg("idem_2.jpg", "Idem 2")

        val vm1 = newIsolatedViewModel()
        waitUntil { vm1.uiState.value.libraryLoaded }
        vm1.pendingScanMode = ScanModeRequest.DOCUMENT
        vm1.handleScanResult(null, 2, listOf(Uri.fromFile(jpg1), Uri.fromFile(jpg2)), { _, _, _ -> }, {})
        waitUntil { vm1.uiState.value.studioSession != null }
        vm1.updateStudioTitle("Invoice Final")
        waitUntil { vm1.uiState.value.studioSession?.draftDurablyPersisted == true }

        val session = vm1.uiState.value.studioSession!!
        val sessionId = session.sessionId

        // Simulate abrupt termination AFTER committing to the library and BEFORE clearing the Studio draft!
        val interruptedLatch = CountDownLatch(1)
        vm1.onBeforeStudioDraftCleanupForTest = {
            interruptedLatch.countDown()
            throw CancellationException("Simulated crash after commit before draft cleanup")
        }
        vm1.completeStudioSession(
            shareAfterSave = false,
            onSaved = { _, _ -> },
            onError = {}
        )
        assertTrue("Simulated interruption should trigger right after commit", interruptedLatch.await(15, TimeUnit.SECONDS))
        waitUntil { !vm1.uiState.value.isStudioSaving }

        val committedDocs = vm1.repository.loadDocuments()
        assertEquals("Exactly 1 document must be committed", 1, committedDocs.size)
        val committedDoc = committedDocs.single()
        assertEquals(sessionId, committedDoc.studioSessionId)
        assertTrue("Draft manifest is still on disk before reconciliation", StudioDraftStore(draftsDir).hasPendingManifest())

        // 1. Retrying the completed save with the same studioSessionId MUST NOT create a duplicate!
        val retryResult = DocumentUseCases(isolatedContext, newIsolatedRepo()).saveStudioNewDocument(
            pages = session.pages,
            title = session.currentTitle,
            scanMode = session.scanMode,
            applyTimestamp = session.applyTimestamp,
            studioSessionId = sessionId
        )
        assertTrue(retryResult is OperationResult.Success)
        assertEquals(committedDoc.id, (retryResult as OperationResult.Success).value.id)
        assertEquals("Retrying completed save must NEVER duplicate entry", 1, newIsolatedRepo().loadDocuments().size)

        // 2. Cold restart reconciles the interrupted commit and retires the draft without resurrecting Studio!
        val vm2 = newIsolatedViewModel()
        waitUntil { vm2.uiState.value.libraryLoaded }
        delay(250L)
        assertNull("Already-committed draft must be retired on startup and never reappear", vm2.uiState.value.studioSession)
        assertFalse("Draft manifest must be removed by startup reconciliation", StudioDraftStore(draftsDir).hasPendingManifest())
        assertEquals(1, vm2.repository.loadDocuments().size)
    }

    @Test
    fun draftPersistenceFailure_keepsLastKnownGoodStateSurfacesErrorAllowsRetryAndProtectsHiddenLockedDraft() = runBlocking {
        val jpg1 = createValidJpeg("persist_1.jpg", "Persist 1")
        val jpg2 = createValidJpeg("persist_2.jpg", "Persist 2")

        val failPlainWrites = AtomicBoolean(false)
        val defaultStore = StudioDraftStore(draftsDir)
        val faultStore = StudioDraftStore(
            draftsRoot = draftsDir,
            crypto = DocumentCrypto,
            decryptBytesFn = DocumentCrypto::decryptToBytes,
            writeEncryptedBytesFn = DocumentCrypto::writeEncryptedBytes,
            writePlainBytesFn = { file, bytes ->
                if (failPlainWrites.get()) false else defaultStore.writePlainAtomic(file, bytes)
            }
        )

        val vm = newIsolatedViewModel(draftStore = faultStore)
        waitUntil { vm.uiState.value.libraryLoaded }
        vm.pendingScanMode = ScanModeRequest.DOCUMENT
        vm.handleScanResult(null, 1, listOf(Uri.fromFile(jpg1)), { _, _, _ -> }, {})
        waitUntil { vm.uiState.value.studioSession != null }
        vm.updateStudioTitle("CommittedV1")
        waitUntil { vm.uiState.value.studioSession?.draftDurablyPersisted == true }

        // Inject manifest write failure on autosave -> must NOT acknowledge durability, must surface error & keep V1 on disk
        failPlainWrites.set(true)
        vm.updateStudioTitle("UnsavedV2")
        waitUntil { vm.uiState.value.studioSession?.isDraftPersistenceError == true }
        val failedState = vm.uiState.value.studioSession!!
        assertFalse("Durability must NOT be acknowledged when saveManifest fails", failedState.draftDurablyPersisted)
        assertEquals(OperationErrorKind.DRAFT_PERSIST_FAILED, failedState.errorKind)
        assertTrue("Staged page must remain intact on disk", failedState.pages.single().sourceFile.isFile)
        assertEquals(
            "Last known good manifest (CommittedV1) must remain intact on disk",
            "CommittedV1",
            defaultStore.reconcileAndLoadDraft(emptyList())?.currentTitle
        )
        assertFalse("Explicit flush must return false while write fails", vm.flushPendingDraftPersistence())

        // Recover storage and retry -> succeeds and clears error!
        failPlainWrites.set(false)
        vm.retryStudioDraftPersistence()
        waitUntil { vm.uiState.value.studioSession?.draftDurablyPersisted == true }
        assertNull(vm.uiState.value.studioSession?.errorKind)
        assertFalse(vm.uiState.value.studioSession!!.isDraftPersistenceError)
        assertEquals("UnsavedV2", defaultStore.reconcileAndLoadDraft(emptyList())?.currentTitle)
        vm.cancelStudioSession()
        assertTrue(vm.flushPendingDraftPersistence())

        // Prevent silent replacement of a hidden locked draft!
        val repo = vm.repository
        val lockedDoc = repo.saveDocumentFromImageFiles("VaultDoc", listOf(jpg1), "PDF", false)!!
        assertTrue(repo.updateDocumentPin(lockedDoc.id, "1234") is PinUpdateResult.Success)
        val reloadedLocked = repo.loadDocuments().first { it.id == lockedDoc.id }
        vm.refreshLibrary()
        waitUntil { vm.uiState.value.documents.any { it.id == reloadedLocked.id && it.isLocked } }
        vm.markUnlockedForSession(reloadedLocked.id)
        vm.openDocumentInStudio(reloadedLocked) {}
        waitUntil { vm.uiState.value.studioSession?.isLockedSource == true }
        val lockedSessionId = vm.uiState.value.studioSession!!.sessionId
        val lockedDir = vm.uiState.value.studioSession!!.sessionDir
        vm.hideLockedStudioDraft()
        assertTrue(vm.uiState.value.studioLockedHidden)

        // Attempt to start a new scan while locked draft is paused -> MUST be blocked without touching locked draft!
        val blockedErr = AtomicReference<OperationErrorKind?>(null)
        val errLatch = CountDownLatch(1)
        vm.pendingScanMode = ScanModeRequest.DOCUMENT
        vm.handleScanResult(
            pdfUri = null,
            pdfPageCount = 1,
            pageImageUris = listOf(Uri.fromFile(jpg2)),
            onSuccess = { _, _, _ -> errLatch.countDown() },
            onError = { blockedErr.set(it); errLatch.countDown() }
        )
        assertTrue(errLatch.await(10, TimeUnit.SECONDS))
        assertEquals(OperationErrorKind.LOCKED_DRAFT_ACTIVE, blockedErr.get())
        assertEquals("Hidden locked draft session must remain untouched", lockedSessionId, vm.uiState.value.studioSession?.sessionId)
        assertTrue("Hidden locked draft directory must remain intact", lockedDir.isDirectory)
        assertTrue(vm.uiState.value.studioLockedHidden)
    }

    @Test
    fun retakeCancelAndSuccess_preservesDraftAndUnaffectedPageEdits() = runBlocking {
        val jpg1 = createValidJpeg("rt_1.jpg", "Orig 1")
        val jpg2 = createValidJpeg("rt_2.jpg", "Orig 2")
        val replacement = createValidJpeg("rt_new.jpg", "Retaken 1", Color.GREEN)

        val vm = newIsolatedViewModel()
        waitUntil { vm.uiState.value.libraryLoaded }
        vm.pendingScanMode = ScanModeRequest.DOCUMENT
        vm.handleScanResult(null, 2, listOf(Uri.fromFile(jpg1), Uri.fromFile(jpg2)), { _, _, _ -> }, {})
        waitUntil { vm.uiState.value.studioSession != null }

        // Edit Page 2 (unaffected page)
        vm.updateStudioPage(1) { it.copy(filter = ScanFilter.BLACK_WHITE, pageTitle = "KeepMe") }

        // Retake Page 1 -> cancel camera -> draft & edits stay 100% intact
        vm.prepareStudioRetake(0)
        assertTrue(vm.isStudioRetakePending)
        vm.handleStudioRetakeCancelled()
        assertFalse(vm.isStudioRetakePending)
        val afterCancel = vm.uiState.value.studioSession!!
        assertEquals(2, afterCancel.pages.size)
        assertEquals("KeepMe", afterCancel.pages[1].pageTitle)
        assertEquals(ScanFilter.BLACK_WHITE, afterCancel.pages[1].filter)

        // Retake Page 1 -> succeed -> ONLY Page 1 replaced, Page 2 edits preserved!
        vm.prepareStudioRetake(0)
        vm.handleScanResult(null, 1, listOf(Uri.fromFile(replacement)), { _, _, _ -> }, {})
        waitUntil { !vm.isStudioRetakePending && vm.uiState.value.studioSession!!.pages[0].sourceFile.readBytes().contentEquals(replacement.readBytes()) }

        val afterSuccess = vm.uiState.value.studioSession!!
        assertEquals(2, afterSuccess.pages.size)
        assertArrayEquals(replacement.readBytes(), afterSuccess.pages[0].sourceFile.readBytes())
        assertEquals("KeepMe", afterSuccess.pages[1].pageTitle)
        assertEquals(ScanFilter.BLACK_WHITE, afterSuccess.pages[1].filter)
    }
}
