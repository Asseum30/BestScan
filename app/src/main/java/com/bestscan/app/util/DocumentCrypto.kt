package com.bestscan.app.util

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface FileCryptoOperations {
    fun isEncrypted(file: File): Boolean
    fun encryptFileInPlace(file: File): Boolean
    fun decryptFileInPlace(file: File): Boolean
}

/**
 * Hardware-backed Android Keystore AES-256-GCM streaming file encryption for locked documents
 * and their thumbnails.
 *
 * File format: [6-byte magic "BSENC1"][12-byte GCM IV][AES-256-GCM ciphertext + 128-bit auth tag]
 * Streams in 16 KB chunks so large PDFs are encrypted/decrypted without loading them into RAM.
 */
object DocumentCrypto : FileCryptoOperations {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "bestscan_locked_docs_aes256_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_SIZE_BYTES = 12
    private const val TAG_SIZE_BITS = 128
    private val MAGIC_HEADER = "BSENC1".toByteArray(Charsets.US_ASCII)

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    override fun isEncrypted(file: File): Boolean {
        if (!file.exists() || file.length() < MAGIC_HEADER.size + IV_SIZE_BYTES) return false
        return try {
            val buf = ByteArray(MAGIC_HEADER.size)
            FileInputStream(file).use { input ->
                val read = input.read(buf)
                read == MAGIC_HEADER.size && buf.contentEquals(MAGIC_HEADER)
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Encrypts [file] atomically in place using Android Keystore AES-256-GCM.
     * Safe no-op if the file is already encrypted.
     */
    override fun encryptFileInPlace(file: File): Boolean {
        if (!file.exists()) return false
        if (isEncrypted(file)) return true
        val tmp = File(file.parentFile, "${file.name}.enc.tmp")
        return try {
            encryptStream(file, tmp)
            if (!isEncrypted(tmp)) throw IOException("Encrypted output missing magic header")
            replaceAtomically(tmp, file)
            true
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }

    /**
     * Decrypts [file] atomically back to plaintext in place (used when user removes PIN lock).
     * Safe no-op if the file is already plaintext.
     */
    override fun decryptFileInPlace(file: File): Boolean {
        if (!file.exists()) return false
        if (!isEncrypted(file)) return true
        val tmp = File(file.parentFile, "${file.name}.dec.tmp")
        return try {
            decryptStream(file, tmp)
            replaceAtomically(tmp, file)
            true
        } catch (_: Exception) {
            tmp.delete()
            false
        }
    }

    /**
     * Provides a readable plaintext file: if [sourceFile] is plaintext, returns it directly;
     * if encrypted, decrypts it into a temporary cache file under `cacheDir/decrypted_tmp/`
     * which the caller should delete when done (and which is also wiped on app startup).
     */
    fun prepareReadableFile(context: Context, sourceFile: File, extension: String = "pdf"): Pair<File, Boolean> {
        if (!isEncrypted(sourceFile)) return sourceFile to false
        val tmpDir = File(context.cacheDir, "decrypted_tmp").apply { if (!exists()) mkdirs() }
        val tmpFile = File(tmpDir, "dec_${UUID.randomUUID()}.$extension")
        decryptStream(sourceFile, tmpFile)
        return tmpFile to true
    }

    fun wipeDecryptedCache(context: Context) {
        val tmpDir = File(context.cacheDir, "decrypted_tmp")
        if (tmpDir.exists()) {
            tmpDir.listFiles()?.forEach { runCatching { it.delete() } }
        }
    }

    private fun encryptStream(plainFile: File, outputFile: File) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        if (iv == null || iv.size != IV_SIZE_BYTES) {
            throw IOException("Unexpected GCM IV length")
        }

        FileOutputStream(outputFile).use { fos ->
            fos.write(MAGIC_HEADER)
            fos.write(iv)
            CipherOutputStream(fos, cipher).use { cos ->
                FileInputStream(plainFile).use { fis ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = fis.read(buffer)
                        if (read <= 0) break
                        cos.write(buffer, 0, read)
                    }
                }
            }
            fos.flush()
            fos.fd.sync()
        }
    }

    private fun decryptStream(encryptedFile: File, outputFile: File) {
        FileInputStream(encryptedFile).use { fis ->
            val header = ByteArray(MAGIC_HEADER.size)
            if (fis.read(header) != MAGIC_HEADER.size || !header.contentEquals(MAGIC_HEADER)) {
                throw IOException("Not a BestScan encrypted file")
            }
            val iv = ByteArray(IV_SIZE_BYTES)
            if (fis.read(iv) != IV_SIZE_BYTES) {
                throw IOException("Truncated IV in encrypted file")
            }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_SIZE_BITS, iv))

            CipherInputStream(fis, cipher).use { cis ->
                FileOutputStream(outputFile).use { fos ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = cis.read(buffer)
                        if (read <= 0) break
                        fos.write(buffer, 0, read)
                    }
                    fos.flush()
                    fos.fd.sync()
                }
            }
        }
    }

    private fun replaceAtomically(source: File, destination: File) {
        if (!source.renameTo(destination)) {
            if (destination.exists() && !destination.delete()) {
                throw IOException("Failed to remove old ${destination.name}")
            }
            if (!source.renameTo(destination)) {
                throw IOException("Failed to swap ${source.name} -> ${destination.name}")
            }
        }
    }
}
