package com.bestscan.app.data

import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.bestscan.app.util.DocumentCrypto
import com.bestscan.app.util.PinManager
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * Real Android Keystore & cryptographic instrumentation tests.
 * Verifies AES-256-GCM encryption/decryption and PBKDF2 PIN hashing on actual Android APIs.
 */
@RunWith(AndroidJUnit4::class)
class DocumentStorageAndroidTest {

    @get:Rule
    val dir = TemporaryFolder()

    @Test
    fun emptySmallAndLargeFiles_roundTripWithAndroidKeystore() {
        val cases = listOf(
            "empty.bin" to ByteArray(0),
            "small.bin" to "BestScan-Keystore-Test".toByteArray(Charsets.UTF_8),
            "medium_65537.bin" to ByteArray(65_537) { (it % 127).toByte() },
            "large_256kb.bin" to ByteArray(256 * 1024 + 33) { ((it * 17) and 0xFF).toByte() }
        )

        for ((name, original) in cases) {
            val file = dir.newFile(name).apply { writeBytes(original) }
            assertTrue("Encryption failed for $name", DocumentCrypto.encryptFileInPlace(file))
            assertTrue("isEncrypted should be true for $name", DocumentCrypto.isEncrypted(file))
            assertTrue("Decryption failed for $name", DocumentCrypto.decryptFileInPlace(file))
            assertFalse("isEncrypted should be false after decrypt for $name", DocumentCrypto.isEncrypted(file))
            assertArrayEquals("Decrypted bytes mismatch for $name", original, file.readBytes())
        }
    }

    @Test
    fun multiPagePdf_roundTripWithAndroidKeystoreAndReadableCache() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pdfFile = File(dir.root, "multipage.pdf")
        val pdfDoc = PdfDocument()
        try {
            val paint = Paint().apply {
                color = Color.BLACK
                textSize = 24f
            }
            for (pageNum in 1..4) {
                val info = PdfDocument.PageInfo.Builder(595, 842, pageNum).create()
                val page = pdfDoc.startPage(info)
                page.canvas.drawText("BestScan Page $pageNum", 60f, 100f, paint)
                pdfDoc.finishPage(page)
            }
            FileOutputStream(pdfFile).use { out -> pdfDoc.writeTo(out) }
        } finally {
            pdfDoc.close()
        }

        val originalBytes = pdfFile.readBytes()
        assertTrue(originalBytes.isNotEmpty())

        assertTrue("Multi-page PDF encryption failed", DocumentCrypto.encryptFileInPlace(pdfFile))
        assertTrue(DocumentCrypto.isEncrypted(pdfFile))

        val (readable, isTemp) = DocumentCrypto.prepareReadableFile(context, pdfFile, "pdf")
        try {
            assertTrue(isTemp)
            assertArrayEquals(originalBytes, readable.readBytes())
        } finally {
            assertTrue(readable.delete())
        }

        assertTrue("Multi-page PDF decryption failed", DocumentCrypto.decryptFileInPlace(pdfFile))
        assertFalse(DocumentCrypto.isEncrypted(pdfFile))
        assertArrayEquals(originalBytes, pdfFile.readBytes())
    }

    @Test
    fun pinRoundTripOnSupportedAndroidVersions() {
        val pin = "2468"
        val stored = PinManager.hashPin(pin)
        assertTrue(PinManager.isHashed(stored))
        assertTrue(PinManager.verifyPin(pin, stored))
        assertFalse(PinManager.verifyPin("0000", stored))
        assertEquals(4, stored.split(":").size)
    }
}
