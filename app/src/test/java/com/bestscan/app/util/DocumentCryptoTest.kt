package com.bestscan.app.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.GeneralSecurityException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class DocumentCryptoTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun generateTestKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun roundTrip_emptySmallLargeAndMultiPageDocuments_matchOriginalByteForByte() {
        val key = generateTestKey()
        val engine = DocumentCryptoEngine { key }

        val payloads = listOf(
            "empty.pdf" to ByteArray(0),
            "small.pdf" to "%PDF-1.7\nhello".toByteArray(Charsets.UTF_8),
            "boundary_65537.pdf" to ByteArray(65_537) { (it % 127).toByte() },
            "large_300kb.pdf" to ByteArray(300 * 1024 + 19) { ((it * 31) and 0xFF).toByte() }
        )

        for ((name, original) in payloads) {
            val file = File(tempFolder.root, name).apply { writeBytes(original) }

            assertTrue("Encryption failed for $name", engine.encryptFileInPlace(file))
            assertTrue("Expected encrypted header for $name", engine.isEncrypted(file))
            assertTrue("Second encrypt must be safe no-op for $name", engine.encryptFileInPlace(file))
            if (original.isNotEmpty()) {
                assertFalse("Ciphertext must differ from plaintext for $name", original.contentEquals(file.readBytes()))
            }

            // Prepare readable temp copy
            val tempDir = File(tempFolder.root, "decrypted_tmp")
            val (readable, isTemp) = engine.prepareReadableFileInDir(tempDir, file, "pdf")
            assertTrue(isTemp)
            assertArrayEquals("prepareReadableFileInDir mismatch for $name", original, readable.readBytes())
            assertTrue(readable.delete())

            // In-place decrypt
            assertTrue("Decryption failed for $name", engine.decryptFileInPlace(file))
            assertFalse("Expected plaintext after decrypt for $name", engine.isEncrypted(file))
            assertArrayEquals("Decrypted content mismatch for $name", original, file.readBytes())
        }
    }

    @Test
    fun encryptionFailure_preservesOriginalFileUntouchedAndCleansTempFiles() {
        val original = "%PDF-1.7\nimportant-document".toByteArray(Charsets.UTF_8)
        val file = File(tempFolder.root, "doc.pdf").apply { writeBytes(original) }
        val failingEngine = DocumentCryptoEngine { throw GeneralSecurityException("Keystore unavailable") }

        assertFalse(failingEngine.encryptFileInPlace(file))
        assertTrue(file.exists())
        assertArrayEquals(original, file.readBytes())
        val leftoverTemps = tempFolder.root.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
        assertTrue("No temp files should remain after failure: $leftoverTemps", leftoverTemps.isEmpty())
    }

    @Test
    fun tamperedCiphertext_failsDecryptionPreservesEncryptedFileAndDeletesIncompleteTemp() {
        val key = generateTestKey()
        val engine = DocumentCryptoEngine { key }
        val original = ByteArray(4096) { (it % 97).toByte() }
        val file = File(tempFolder.root, "tampered.pdf").apply { writeBytes(original) }

        assertTrue(engine.encryptFileInPlace(file))
        val bytes = file.readBytes()
        // Flip a byte in the ciphertext/tag region
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        file.writeBytes(bytes)

        // In-place decrypt must fail and leave encrypted file intact
        assertFalse(engine.decryptFileInPlace(file))
        assertArrayEquals(bytes, file.readBytes())

        // prepareReadableFileInDir must throw and clean up incomplete temp file
        val tempDir = File(tempFolder.root, "decrypted_tmp_tampered")
        val err = runCatching { engine.prepareReadableFileInDir(tempDir, file, "pdf") }.exceptionOrNull()
        assertTrue("Expected decryption error on tampered file", err != null)
        assertEquals(0, tempDir.listFiles()?.size ?: 0)
    }
}
