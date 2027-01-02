package com.bestscan.app.data

import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.DocumentCryptoEngine
import com.bestscan.app.util.DrawStroke
import com.bestscan.app.util.NormalizedCropRect
import com.bestscan.app.util.ScanFilter
import com.bestscan.app.util.StudioPageState
import com.bestscan.app.util.TextOverlay
import com.bestscan.app.viewmodel.StudioSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator

class StudioDraftStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createTestCryptoEngine(): DocumentCryptoEngine {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return DocumentCryptoEngine { key }
    }

    @Test
    fun saveAndReconcile_preservesAllEditsAndPrunesOrphanSessionDirs() {
        val crypto = createTestCryptoEngine()
        val store = StudioDraftStore(
            draftsRoot = File(tempFolder.root, "studio_drafts"),
            crypto = crypto,
            decryptBytesFn = crypto::decryptToBytes,
            writeEncryptedBytesFn = crypto::writeEncryptedBytes
        )

        val orphanDir = store.createSessionDir("orphan")
        File(orphanDir, "stale.jpg").writeBytes(byteArrayOf(1, 2, 3))

        val sessionDir = store.createSessionDir("scan")
        val p1 = File(sessionDir, "page1.jpg").apply { writeBytes(byteArrayOf(10, 20, 30)) }
        val p2 = File(sessionDir, "page2.jpg").apply { writeBytes(byteArrayOf(40, 50, 60)) }
        val sig = File(sessionDir, "sig_p1.png").apply { writeBytes(byteArrayOf(7, 8, 9)) }

        val draft = PersistedStudioDraft(
            sessionId = "sess-1",
            sessionDir = sessionDir,
            initialTitle = "Scan Initial",
            currentTitle = "Invoice Edited",
            scanMode = "PDF",
            applyTimestamp = false,
            editingExistingDocId = null,
            sourcePdfPath = null,
            sourcePageCount = 2,
            canRetake = true,
            selectedPageIndex = 1,
            isLockedSource = false,
            pages = listOf(
                StudioPageState(
                    id = "pg-1",
                    sourceFile = p1,
                    sourcePageIndex = null,
                    filter = ScanFilter.MAGIC,
                    rotationDegrees = 90,
                    cropRect = NormalizedCropRect(0.1f, 0.1f, 0.9f, 0.9f),
                    strokes = listOf(DrawStroke(listOf(0.2f to 0.3f, 0.6f to 0.7f), 0xFFEF4444.toInt(), 0.02f, false)),
                    textOverlays = listOf(TextOverlay("Paid", 0.5f, 0.25f, 0xFF000000.toInt(), 0.04f)),
                    signatureFilePath = sig.absolutePath,
                    watermarkText = "CONFIDENTIAL",
                    pageTitle = "Front"
                ),
                StudioPageState(
                    id = "pg-2",
                    sourceFile = p2,
                    sourcePageIndex = null,
                    filter = ScanFilter.GRAYSCALE
                )
            )
        )

        assertTrue(store.saveManifest(draft))

        val restored = store.reconcileAndLoadDraft(emptyList())
        assertNotNull(restored)
        assertEquals("sess-1", restored!!.sessionId)
        assertEquals("Invoice Edited", restored.currentTitle)
        assertEquals(1, restored.selectedPageIndex)
        assertEquals(2, restored.pages.size)
        assertEquals(ScanFilter.MAGIC, restored.pages[0].filter)
        assertEquals(90, restored.pages[0].rotationDegrees)
        assertEquals(1, restored.pages[0].strokes.size)
        assertEquals("Paid", restored.pages[0].textOverlays[0].text)
        assertEquals("CONFIDENTIAL", restored.pages[0].watermarkText)
        assertEquals("Front", restored.pages[0].pageTitle)
        assertEquals(sig.absolutePath, restored.pages[0].signatureFilePath)
        assertFalse("Orphan session directory should be pruned during reconciliation", orphanDir.exists())
    }

    @Test
    fun lockedDraft_encryptsManifestAtRestAndRejectsUnencryptedPages() {
        val crypto = createTestCryptoEngine()
        val store = StudioDraftStore(
            draftsRoot = File(tempFolder.root, "studio_drafts_locked"),
            crypto = crypto,
            decryptBytesFn = crypto::decryptToBytes,
            writeEncryptedBytesFn = crypto::writeEncryptedBytes
        )

        val sessionDir = store.createSessionDir("doc")
        val pageFile = File(sessionDir, "locked_page.jpg").apply { writeBytes("fake-jpeg-bytes-secret".toByteArray()) }
        assertTrue(crypto.encryptFileInPlace(pageFile))

        val existingDoc = ScannedDocument(
            id = "doc-locked",
            name = "Passport Secret",
            pdfPath = "/tmp/passport.pdf",
            thumbnailPath = null,
            pageCount = 1,
            createdAt = 1L,
            pinHash = "pbkdf2\$100000\$aa\$bb"
        )

        val draft = PersistedStudioDraft(
            sessionId = "sess-locked",
            sessionDir = sessionDir,
            initialTitle = existingDoc.name,
            currentTitle = "Passport Secret Edited",
            scanMode = "PDF",
            applyTimestamp = false,
            editingExistingDocId = existingDoc.id,
            sourcePdfPath = existingDoc.pdfPath,
            sourcePageCount = 1,
            canRetake = false,
            selectedPageIndex = 0,
            isLockedSource = true,
            pages = listOf(StudioPageState(id = "p1", sourceFile = pageFile, sourcePageIndex = 0, watermarkText = "PRIVATE"))
        )

        assertTrue(store.saveManifest(draft))
        val manifestFile = File(store.draftsRoot, "draft_manifest.json")
        assertTrue(crypto.isEncrypted(manifestFile))
        val rawManifestText = String(manifestFile.readBytes(), Charsets.ISO_8859_1)
        assertFalse("Encrypted manifest must never contain plaintext title", rawManifestText.contains("Passport Secret"))
        assertFalse("Encrypted manifest must never contain plaintext watermark", rawManifestText.contains("PRIVATE"))

        // Valid reconciliation succeeds when matching doc exists
        val restored = store.reconcileAndLoadDraft(listOf(existingDoc))
        assertNotNull(restored)
        assertEquals("Passport Secret Edited", restored!!.currentTitle)

        // Reconciliation rejects stale draft if document was already replaced (different pdfPath)
        val replacedDoc = existingDoc.copy(pdfPath = "/tmp/passport_v2.pdf")
        assertNull(store.reconcileAndLoadDraft(listOf(replacedDoc)))
    }

    @Test
    fun clearActiveDraft_neverResurrectsDiscardedOrCommittedDraft() {
        val crypto = createTestCryptoEngine()
        val store = StudioDraftStore(
            draftsRoot = File(tempFolder.root, "studio_drafts_clear"),
            crypto = crypto,
            decryptBytesFn = crypto::decryptToBytes,
            writeEncryptedBytesFn = crypto::writeEncryptedBytes
        )
        val sessionDir = store.createSessionDir("scan")
        val p1 = File(sessionDir, "p1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val draft = PersistedStudioDraft(
            sessionId = "sess-clear",
            sessionDir = sessionDir,
            initialTitle = "Draft",
            currentTitle = "Draft",
            scanMode = "PDF",
            applyTimestamp = false,
            editingExistingDocId = null,
            sourcePdfPath = null,
            sourcePageCount = 1,
            canRetake = true,
            selectedPageIndex = 0,
            isLockedSource = false,
            pages = listOf(StudioPageState(sourceFile = p1))
        )
        assertTrue(store.saveManifest(draft))

        store.clearActiveDraft(sessionDir)
        assertNull(store.reconcileAndLoadDraft(emptyList()))
        assertFalse(sessionDir.exists())
    }

    @Test
    fun studioSession_dirtyAndDiscardConfirmationRules() {
        val dir = tempFolder.newFolder("sess")
        val f1 = File(dir, "1.jpg").apply { writeBytes(byteArrayOf(1)) }
        val f2 = File(dir, "2.jpg").apply { writeBytes(byteArrayOf(2)) }

        // Fresh unsaved scan ALWAYS requires discard confirmation even with zero visual edits
        val freshScan = StudioSession(
            sessionId = "fresh",
            sessionDir = dir,
            pages = listOf(StudioPageState(sourceFile = f1)),
            initialTitle = "BestScan 2027",
            scanMode = "PDF",
            applyTimestamp = false,
            editingExistingDocId = null
        )
        assertTrue(freshScan.needsDiscardConfirmation)

        // Unchanged existing document does NOT require discard confirmation
        val cleanExisting = StudioSession(
            sessionId = "clean",
            sessionDir = dir,
            pages = listOf(
                StudioPageState(sourceFile = f1, sourcePageIndex = 0),
                StudioPageState(sourceFile = f2, sourcePageIndex = 1)
            ),
            initialTitle = "Existing",
            currentTitle = "Existing",
            scanMode = "PDF",
            applyTimestamp = false,
            editingExistingDocId = "doc-1",
            sourcePdfPath = "/tmp/a.pdf",
            sourcePageCount = 2
        )
        assertFalse(cleanExisting.isModified)
        assertFalse(cleanExisting.needsDiscardConfirmation)

        // Renamed, edited, or page-deleted existing document DOES require confirmation
        assertTrue(cleanExisting.copy(currentTitle = "Renamed").needsDiscardConfirmation)
        assertTrue(cleanExisting.copy(pages = listOf(cleanExisting.pages[0])).needsDiscardConfirmation)
        assertTrue(
            cleanExisting.copy(
                pages = listOf(cleanExisting.pages[0].copy(rotationDegrees = 90), cleanExisting.pages[1])
            ).needsDiscardConfirmation
        )
    }

    @Test
    fun reconcile_untrustedLibraryMetadataAndUnavailableDoc_preserveDraftIntactForRetry() {
        val crypto = createTestCryptoEngine()
        val root = File(tempFolder.root, "studio_drafts_untrusted")
        val store = StudioDraftStore(root, crypto, crypto::decryptToBytes, crypto::writeEncryptedBytes)

        val sessionDir = store.createSessionDir("doc")
        val pageFile = File(sessionDir, "locked_page.jpg").apply { writeBytes("secret-page".toByteArray()) }
        assertTrue(crypto.encryptFileInPlace(pageFile))

        val doc = ScannedDocument(
            id = "doc-protected",
            name = "ProtectedDoc",
            pdfPath = "/tmp/protected.pdf",
            thumbnailPath = null,
            pageCount = 1,
            createdAt = 1L,
            pinHash = "pbkdf2\$100000\$aa\$bb"
        )
        val draft = PersistedStudioDraft(
            sessionId = "sess-protected",
            sessionDir = sessionDir,
            initialTitle = doc.name,
            currentTitle = "EditedProtected",
            scanMode = "PDF",
            applyTimestamp = false,
            editingExistingDocId = doc.id,
            sourcePdfPath = doc.pdfPath,
            sourcePageCount = 1,
            canRetake = false,
            selectedPageIndex = 0,
            isLockedSource = true,
            pages = listOf(StudioPageState(sourceFile = pageFile, sourcePageIndex = 0))
        )
        assertTrue(store.saveManifest(draft))

        // 1. Untrusted / missing library metadata -> must hide draft AND retain files on disk
        assertNull(store.reconcileAndLoadDraft(emptyList(), libraryTrusted = false))
        assertEquals(DraftReconcileOutcomeKind.TEMPORARILY_UNAVAILABLE, store.lastReconcileOutcome)
        assertTrue("Manifest must remain on disk during untrusted metadata state", store.hasPendingManifest())
        assertTrue("Encrypted page must remain on disk", pageFile.isFile)
        assertTrue(crypto.isEncrypted(pageFile))

        // 2. Target doc temporarily blocked in unavailableDocIds -> must hide draft AND retain files on disk
        assertNull(store.reconcileAndLoadDraft(listOf(doc), unavailableDocIds = setOf(doc.id), libraryTrusted = true))
        assertEquals(DraftReconcileOutcomeKind.TEMPORARILY_UNAVAILABLE, store.lastReconcileOutcome)
        assertTrue(store.hasPendingManifest())
        assertTrue(pageFile.isFile)

        // 3. Once library metadata & security state recover -> draft restores cleanly!
        val recovered = store.reconcileAndLoadDraft(listOf(doc), unavailableDocIds = emptySet(), libraryTrusted = true)
        assertNotNull(recovered)
        assertEquals(DraftReconcileOutcomeKind.LOADED, store.lastReconcileOutcome)
        assertEquals("EditedProtected", recovered!!.currentTitle)
    }

    @Test
    fun reconcile_corruptJson_quarantinesBadManifestWithoutWipingSessionDirs_andUnencryptedLeakIsPurged() {
        val crypto = createTestCryptoEngine()
        val root = File(tempFolder.root, "studio_drafts_corrupt")
        val store = StudioDraftStore(root, crypto, crypto::decryptToBytes, crypto::writeEncryptedBytes)

        val existingSession = store.createSessionDir("scan")
        val validPage = File(existingSession, "keep.jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        File(root, "draft_manifest.json").writeText("{not-valid-json")

        assertNull(store.reconcileAndLoadDraft(emptyList()))
        assertEquals(DraftReconcileOutcomeKind.INVALID_QUARANTINED, store.lastReconcileOutcome)
        assertFalse("Corrupt manifest must be quarantined out of active path", File(root, "draft_manifest.json").exists())
        val quarantineFiles = File(root, "quarantine").listFiles().orEmpty()
        assertTrue("Corrupt manifest should be isolated in quarantine/", quarantineFiles.isNotEmpty())
        assertTrue("Existing session directory must NOT be blindly deleted on corrupt manifest", validPage.isFile)

        // Security violation: locked draft referencing an unencrypted page -> plaintext file purged & manifest quarantined
        val leakDir = store.createSessionDir("leak")
        val plainLeak = File(leakDir, "plain_secret.jpg").apply { writeBytes("plaintext-leak".toByteArray()) }
        val lockedDoc = ScannedDocument("d1", "Sec", "/tmp/s.pdf", null, 1, 1L, pinHash = "hash")
        val badLockedDraft = PersistedStudioDraft(
            sessionId = "sess-leak",
            sessionDir = leakDir,
            initialTitle = "Sec",
            currentTitle = "Sec",
            scanMode = "PDF",
            applyTimestamp = false,
            editingExistingDocId = lockedDoc.id,
            sourcePdfPath = lockedDoc.pdfPath,
            sourcePageCount = 1,
            canRetake = false,
            selectedPageIndex = 0,
            isLockedSource = true,
            pages = listOf(StudioPageState(sourceFile = plainLeak, sourcePageIndex = 0))
        )
        assertTrue(store.saveManifest(badLockedDraft))
        assertNull(store.reconcileAndLoadDraft(listOf(lockedDoc)))
        assertEquals(DraftReconcileOutcomeKind.INVALID_QUARANTINED, store.lastReconcileOutcome)
        assertFalse("Plaintext leak inside locked draft must be deleted immediately", plainLeak.exists())
    }

    @Test
    fun saveManifest_writeFailure_preservesLastKnownGoodManifest() {
        val crypto = createTestCryptoEngine()
        val root = File(tempFolder.root, "studio_drafts_writefail")
        var failWrites = false
        val store = StudioDraftStore(
            draftsRoot = root,
            crypto = crypto,
            decryptBytesFn = crypto::decryptToBytes,
            writeEncryptedBytesFn = { f, b -> if (failWrites) false else crypto.writeEncryptedBytes(f, b) },
            writePlainBytesFn = { f, b -> if (failWrites) false else {
                File(root, "tmp_ok").writeBytes(b)
                File(root, "tmp_ok").renameTo(f)
            } }
        )

        val dir = store.createSessionDir("scan")
        val page = File(dir, "p1.jpg").apply { writeBytes(byteArrayOf(5, 6, 7)) }
        val v1 = PersistedStudioDraft(
            sessionId = "sess-w",
            sessionDir = dir,
            initialTitle = "V1",
            currentTitle = "V1",
            scanMode = "PDF",
            applyTimestamp = false,
            editingExistingDocId = null,
            sourcePdfPath = null,
            sourcePageCount = 1,
            canRetake = true,
            selectedPageIndex = 0,
            isLockedSource = false,
            pages = listOf(StudioPageState(sourceFile = page))
        )
        assertTrue(store.saveManifest(v1))

        failWrites = true
        assertFalse(store.saveManifest(v1.copy(currentTitle = "V2_Failed")))

        // Last known good manifest (V1) must remain intact and recoverable
        failWrites = false
        val restored = store.reconcileAndLoadDraft(emptyList())
        assertNotNull(restored)
        assertEquals("V1", restored!!.currentTitle)
    }

    @Test
    fun reconcile_alreadyCommittedSessionId_retiresDraftWithoutConfusingDistinctScans() {
        val crypto = createTestCryptoEngine()
        val root = File(tempFolder.root, "studio_drafts_idempotent")
        val store = StudioDraftStore(root, crypto, crypto::decryptToBytes, crypto::writeEncryptedBytes)

        val dir = store.createSessionDir("scan")
        val page = File(dir, "p1.jpg").apply { writeBytes(byteArrayOf(11, 22, 33)) }
        val draft = PersistedStudioDraft(
            sessionId = "op-session-alpha",
            sessionDir = dir,
            initialTitle = "Receipt",
            currentTitle = "Receipt",
            scanMode = "PDF",
            applyTimestamp = false,
            editingExistingDocId = null,
            sourcePdfPath = null,
            sourcePageCount = 1,
            canRetake = true,
            selectedPageIndex = 0,
            isLockedSource = false,
            pages = listOf(StudioPageState(sourceFile = page))
        )
        assertTrue(store.saveManifest(draft))

        // Another document with IDENTICAL title, timestamp, and pageCount, but DIFFERENT studioSessionId,
        // MUST NOT retire this draft!
        val distinctSameTitleDoc = ScannedDocument(
            id = "doc-other",
            name = "Receipt",
            pdfPath = "/tmp/other.pdf",
            thumbnailPath = null,
            pageCount = 1,
            createdAt = 1000L,
            studioSessionId = "op-session-other"
        )
        val stillLive = store.reconcileAndLoadDraft(listOf(distinctSameTitleDoc))
        assertNotNull("Distinct scan with same title/pageCount must NOT be confused with this session", stillLive)
        assertEquals("op-session-alpha", stillLive!!.sessionId)

        // Once a library doc with matching studioSessionId exists -> proven committed -> retired cleanly!
        val committedDoc = ScannedDocument(
            id = "doc-alpha",
            name = "Receipt",
            pdfPath = "/tmp/alpha.pdf",
            thumbnailPath = null,
            pageCount = 1,
            createdAt = 1000L,
            studioSessionId = "op-session-alpha"
        )
        assertNull(store.reconcileAndLoadDraft(listOf(distinctSameTitleDoc, committedDoc)))
        assertEquals(DraftReconcileOutcomeKind.PROVEN_RETIRED, store.lastReconcileOutcome)
        assertFalse("Already-committed draft manifest must be retired", store.hasPendingManifest())
        assertFalse("Already-committed draft sessionDir must be cleaned up", dir.exists())
    }

    @Test
    fun reconcile_alreadyCommittedRenameOnlyEditBySessionId_retiresDraft() {
        val crypto = createTestCryptoEngine()
        val root = File(tempFolder.root, "studio_drafts_rename_commit")
        val store = StudioDraftStore(root, crypto, crypto::decryptToBytes, crypto::writeEncryptedBytes)

        val dir = store.createSessionDir("doc")
        val page = File(dir, "p1.jpg").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        val draft = PersistedStudioDraft(
            sessionId = "op-rename-42",
            sessionDir = dir,
            initialTitle = "OldName",
            currentTitle = "NewName",
            scanMode = "PDF",
            applyTimestamp = false,
            editingExistingDocId = "doc-42",
            sourcePdfPath = "/tmp/same_path.pdf",
            sourcePageCount = 1,
            canRetake = false,
            selectedPageIndex = 0,
            isLockedSource = false,
            pages = listOf(StudioPageState(sourceFile = page, sourcePageIndex = 0))
        )
        assertTrue(store.saveManifest(draft))

        // Same pdfPath & pageCount (rename-only), but studioSessionId matches -> proven committed!
        val committedRenamed = ScannedDocument(
            id = "doc-42",
            name = "NewName",
            pdfPath = "/tmp/same_path.pdf",
            thumbnailPath = null,
            pageCount = 1,
            createdAt = 1L,
            studioSessionId = "op-rename-42"
        )
        assertNull(store.reconcileAndLoadDraft(listOf(committedRenamed)))
        assertEquals(DraftReconcileOutcomeKind.PROVEN_RETIRED, store.lastReconcileOutcome)
        assertFalse(dir.exists())
    }

    @Test
    fun metadataStore_roundTripsStudioSessionIdAndPreservesLegacyEntriesWithoutIt() = kotlinx.coroutines.runBlocking {
        val baseDir = tempFolder.newFolder("meta_session_id")
        val pdf1 = File(baseDir, "doc1.pdf").apply { writeText("pdf1") }
        val pdf2 = File(baseDir, "doc2.pdf").apply { writeText("pdf2") }
        val store = MetadataStore(baseDir)

        val docWithSession = ScannedDocument(
            id = "d1",
            name = "WithSession",
            pdfPath = pdf1.absolutePath,
            thumbnailPath = null,
            pageCount = 1,
            createdAt = 200L,
            studioSessionId = "sess-uuid-999"
        )
        val docLegacy = ScannedDocument(
            id = "d2",
            name = "Legacy",
            pdfPath = pdf2.absolutePath,
            thumbnailPath = null,
            pageCount = 1,
            createdAt = 100L,
            studioSessionId = null
        )
        assertTrue(store.mutateDocuments(syncBackup = true) { listOf(docWithSession, docLegacy) } is StorageReadResult.Success)

        val reloaded = (MetadataStore(baseDir).readDocuments() as StorageReadResult.Success).data
        assertEquals(2, reloaded.size)
        assertEquals("sess-uuid-999", reloaded.first { it.id == "d1" }.studioSessionId)
        assertNull(reloaded.first { it.id == "d2" }.studioSessionId)
    }
}
