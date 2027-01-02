package com.bestscan.app.data

import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.DocumentCryptoEngine
import com.bestscan.app.util.StudioPageState
import java.io.File
import java.io.IOException
import javax.crypto.KeyGenerator
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StudioDraftRetryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun temporaryManifestReadFailureKeepsLockedDraftForRetry() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val crypto = DocumentCryptoEngine { key }
        val root = temp.newFolder("studio_drafts")
        val store = StudioDraftStore(root, crypto, crypto::decryptToBytes, crypto::writeEncryptedBytes)
        val src = temp.newFile("doc.pdf").apply { writeText("fixture") }
        check(crypto.encryptFileInPlace(src))
        val doc = ScannedDocument("doc","Example",src.path,null,1,1L,pinHash="test-lock")
        val dir = store.createSessionDir("doc")
        val page = File(dir, "p.jpg").apply { writeText("fixture") }
        check(crypto.encryptFileInPlace(page))
        val draft = PersistedStudioDraft("session",dir,"Example","Edited","PDF",false,
            doc.id,doc.pdfPath,1,false,0,true,listOf(StudioPageState(sourceFile=page,sourcePageIndex=0)))
        check(store.saveManifest(draft))
        checkNotNull(store.reconcileAndLoadDraft(listOf(doc)))
        val failed = StudioDraftStore(root,crypto,{ throw IOException("Transient read failure") },crypto::writeEncryptedBytes)
        assertNull("Keep content hidden during a read error", failed.reconcileAndLoadDraft(listOf(doc)))
        assertTrue("Keep the encrypted draft page so restoration can be retried", page.isFile)
        assertTrue(crypto.isEncrypted(page))
        assertEquals("Edited",store.reconcileAndLoadDraft(listOf(doc))?.currentTitle)
    }
}
