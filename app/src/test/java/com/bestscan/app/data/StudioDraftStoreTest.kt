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
}
