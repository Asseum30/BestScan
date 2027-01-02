package com.bestscan.app.util

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface FileCryptoOperations {
    fun isEncrypted(file: File): Boolean
    fun encryptFileInPlace(file: File): Boolean
    fun decryptFileInPlace(file: File): Boolean
}

/**
 * Streaming AES-256-GCM file encryption engine.
 *
 * File format: [6-byte magic "BSENC1"][12-byte GCM IV][AES-256-GCM ciphertext + 128-bit auth tag]
 *
 * Key lifecycle guarantees:
 * - Uses explicit Cipher.update() + Cipher.doFinal() over 16 KB chunks so the underlying
 *   FileOutputStream remains open until after flush() and fd.sync() complete.
 * - Rejects tampered or truncated ciphertexts via AEADBadTagException from Cipher.doFinal()
 *   before replacing the target file.
 * - Never deletes the original file before a verified replacement succeeds; falls back to
 *   a reversible backup-swap if renameTo over an existing target is rejected by the filesystem.
 * - Cleans up temporary/incomplete files on any failure.
 */
class DocumentCryptoEngine(
    private val keyProvider: () -> SecretKey
) : FileCryptoOperations {

    companion object {
        internal const val TRANSFORMATION = "AES/GCM/NoPadding"
        internal const val IV_SIZE_BYTES = 12
        internal const val TAG_SIZE_BITS = 128
        private const val CHUNK_SIZE_BYTES = 16 * 1024
        internal val MAGIC_HEADER = "BSENC1".toByteArray(Charsets.US_ASCII)
        private const val GCM_TAG_BYTES = TAG_SIZE_BITS / 8
    }

    override fun isEncrypted(file: File): Boolean {
        if (!file.exists() || file.length() < MAGIC_HEADER.size + IV_SIZE_BYTES + GCM_TAG_BYTES) {
            return false
        }
        return try {
            val buf = ByteArray(MAGIC_HEADER.size)
            FileInputStream(file).use { input ->
                readFully(input, buf) == MAGIC_HEADER.size && buf.contentEquals(MAGIC_HEADER)
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Encrypts [file] atomically in place using AES-256-GCM.
     * Safe no-op if the file is already encrypted. Never modifies or deletes [file] on failure.
     */
    override fun encryptFileInPlace(file: File): Boolean {
        if (!file.exists() || !file.isFile) return false
        if (isEncrypted(file)) return true
        val parent = file.parentFile ?: return false
        val tmp = File(parent, "${file.name}.${UUID.randomUUID().toString().take(8)}.enc.tmp")
        return try {
            encryptStream(file, tmp)
            if (!isEncrypted(tmp)) {
                throw IOException("Encrypted output failed header/length verification")
            }
            replaceSafelyWithoutDeletingOriginalFirst(tmp, file)
            true
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            false
        }
    }

    /**
     * Decrypts [file] atomically back to plaintext in place (used when user removes PIN lock).
     * Safe no-op if the file is already plaintext. Never modifies or deletes [file] on failure.
     */
    override fun decryptFileInPlace(file: File): Boolean {
        if (!file.exists() || !file.isFile) return false
        if (!isEncrypted(file)) return true
        val parent = file.parentFile ?: return false
        val tmp = File(parent, "${file.name}.${UUID.randomUUID().toString().take(8)}.dec.tmp")
        return try {
            decryptStream(file, tmp)
            replaceSafelyWithoutDeletingOriginalFirst(tmp, file)
            true
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            false
        }
    }

    /**
     * Decrypts [sourceFile] into a fresh file inside [tempDir] if encrypted, or returns [sourceFile]
     * directly if already plaintext. Deletes the temporary file immediately if decryption fails.
     */
    fun prepareReadableFileInDir(
        tempDir: File,
        sourceFile: File,
        extension: String = "pdf"
    ): Pair<File, Boolean> {
        if (!isEncrypted(sourceFile)) return sourceFile to false
        if (!tempDir.exists()) tempDir.mkdirs()
        val tmpFile = File(tempDir, "dec_${UUID.randomUUID()}.$extension")
        try {
            decryptStream(sourceFile, tmpFile)
            return tmpFile to true
        } catch (e: Exception) {
            runCatching { tmpFile.delete() }
            throw e
        }
    }

    /**
     * Decrypts [sourceFile] strictly in memory (or returns raw file bytes if plaintext)
     * so encrypted draft previews and manifests never touch plaintext disk storage.
     */
    fun decryptToBytes(sourceFile: File): ByteArray {
        if (!isEncrypted(sourceFile)) return sourceFile.readBytes()
        FileInputStream(sourceFile).use { fis ->
            val header = ByteArray(MAGIC_HEADER.size)
            if (readFully(fis, header) != MAGIC_HEADER.size || !header.contentEquals(MAGIC_HEADER)) {
                throw IOException("Invalid encrypted header")
            }
            val iv = ByteArray(IV_SIZE_BYTES)
            if (readFully(fis, iv) != IV_SIZE_BYTES) {
                throw IOException("Truncated GCM IV")
            }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(TAG_SIZE_BITS, iv))
            val out = java.io.ByteArrayOutputStream(sourceFile.length().toInt().coerceAtLeast(64))
            val buf = ByteArray(CHUNK_SIZE_BYTES)
            while (true) {
                val read = fis.read(buf)
                if (read == -1) break
                val dec = cipher.update(buf, 0, read)
                if (dec != null && dec.isNotEmpty()) out.write(dec)
            }
            val finalBytes = cipher.doFinal()
            if (finalBytes != null && finalBytes.isNotEmpty()) out.write(finalBytes)
            return out.toByteArray()
        }
    }

    /**
     * Atomically writes [plainBytes] encrypted with AES-256-GCM to [targetFile] with fsync.
     */
    fun writeEncryptedBytes(targetFile: File, plainBytes: ByteArray): Boolean {
        val parent = targetFile.parentFile ?: return false
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${targetFile.name}.${UUID.randomUUID().toString().take(8)}.enc.tmp")
        return try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
            val iv = cipher.iv
            if (iv == null || iv.size != IV_SIZE_BYTES) {
                throw IOException("Unexpected GCM IV length")
            }
            FileOutputStream(tmp).use { fos ->
                fos.write(MAGIC_HEADER)
                fos.write(iv)
                val encrypted = cipher.doFinal(plainBytes)
                if (encrypted != null && encrypted.isNotEmpty()) {
                    fos.write(encrypted)
                }
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            if (!isEncrypted(tmp)) throw IOException("Encrypted output verification failed")
            replaceSafelyWithoutDeletingOriginalFirst(tmp, targetFile)
            true
        } catch (_: Exception) {
            runCatching { tmp.delete() }
            false
        }
    }

    internal fun encryptStream(plainFile: File, outputFile: File) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
        val iv = cipher.iv
        if (iv == null || iv.size != IV_SIZE_BYTES) {
            throw IOException("Unexpected GCM IV length: ${iv?.size ?: -1}")
        }

        FileOutputStream(outputFile).use { fos ->
            fos.write(MAGIC_HEADER)
            fos.write(iv)
            FileInputStream(plainFile).use { fis ->
                val buffer = ByteArray(CHUNK_SIZE_BYTES)
                while (true) {
                    val read = fis.read(buffer)
                    if (read <= 0) break
                    val encryptedChunk = cipher.update(buffer, 0, read)
                    if (encryptedChunk != null && encryptedChunk.isNotEmpty()) {
                        fos.write(encryptedChunk)
                    }
                }
            }
            val finalBlock = cipher.doFinal()
            if (finalBlock != null && finalBlock.isNotEmpty()) {
                fos.write(finalBlock)
            }
            fos.flush()
            fos.fd.sync()
        }
    }

    internal fun decryptStream(encryptedFile: File, outputFile: File) {
        FileInputStream(encryptedFile).use { fis ->
            val header = ByteArray(MAGIC_HEADER.size)
            if (readFully(fis, header) != MAGIC_HEADER.size || !header.contentEquals(MAGIC_HEADER)) {
                throw IOException("Not a BestScan encrypted file")
            }
            val iv = ByteArray(IV_SIZE_BYTES)
            if (readFully(fis, iv) != IV_SIZE_BYTES) {
                throw IOException("Truncated IV in encrypted file")
            }
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(TAG_SIZE_BITS, iv))

            FileOutputStream(outputFile).use { fos ->
                val buffer = ByteArray(CHUNK_SIZE_BYTES)
                while (true) {
                    val read = fis.read(buffer)
                    if (read <= 0) break
                    val decryptedChunk = cipher.update(buffer, 0, read)
                    if (decryptedChunk != null && decryptedChunk.isNotEmpty()) {
                        fos.write(decryptedChunk)
                    }
                }
                val finalBlock = cipher.doFinal()
                if (finalBlock != null && finalBlock.isNotEmpty()) {
                    fos.write(finalBlock)
                }
                fos.flush()
                fos.fd.sync()
            }
        }
    }

    private fun readFully(input: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val read = input.read(buffer, total, buffer.size - total)
            if (read <= 0) break
            total += read
        }
        return total
    }

    /**
     * Replaces [destination] with [source] atomically via renameTo where supported (POSIX/Android),
     * and never deletes [destination] prior to a verified swap.
     */
    private fun replaceSafelyWithoutDeletingOriginalFirst(source: File, destination: File) {
        if (source.renameTo(destination)) return

        val parent = destination.parentFile
            ?: throw IOException("Missing parent directory for ${destination.name}")
        val rollbackBackup = File(parent, "${destination.name}.${UUID.randomUUID().toString().take(8)}.orig.tmp")
        if (destination.exists()) {
            if (!destination.renameTo(rollbackBackup)) {
                throw IOException("Failed to preserve original ${destination.name} before replacement")
            }
        }
        if (!source.renameTo(destination)) {
            if (rollbackBackup.exists()) {
                rollbackBackup.renameTo(destination)
            }
            throw IOException("Failed to replace ${destination.name} with ${source.name}")
        }
        if (rollbackBackup.exists()) {
            runCatching { rollbackBackup.delete() }
        }
    }
}

/**
 * Hardware-backed Android Keystore AES-256-GCM streaming file encryption for locked documents
 * and their thumbnails.
 */
object DocumentCrypto : FileCryptoOperations {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "bestscan_locked_docs_aes256_v1"

    private val engine = DocumentCryptoEngine(::getOrCreateKey)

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

    override fun isEncrypted(file: File): Boolean = engine.isEncrypted(file)

    override fun encryptFileInPlace(file: File): Boolean = engine.encryptFileInPlace(file)

    override fun decryptFileInPlace(file: File): Boolean = engine.decryptFileInPlace(file)

    fun decryptToBytes(sourceFile: File): ByteArray = engine.decryptToBytes(sourceFile)

    fun writeEncryptedBytes(targetFile: File, plainBytes: ByteArray): Boolean =
        engine.writeEncryptedBytes(targetFile, plainBytes)

    /**
     * Provides a readable plaintext file: if [sourceFile] is plaintext, returns it directly;
     * if encrypted, decrypts it into a temporary cache file under `cacheDir/decrypted_tmp/`
     * which the caller must delete when done (and which is also wiped on app startup and cleanup).
     */
    fun prepareReadableFile(
        context: Context,
        sourceFile: File,
        extension: String = "pdf"
    ): Pair<File, Boolean> {
        val tmpDir = File(context.cacheDir, "decrypted_tmp")
        return engine.prepareReadableFileInDir(tmpDir, sourceFile, extension)
    }

    fun wipeDecryptedCache(context: Context, maxAgeMillis: Long = 0L) {
        val tmpDir = File(context.cacheDir, "decrypted_tmp")
        if (!tmpDir.exists()) return
        val cutoff = System.currentTimeMillis() - maxAgeMillis
        tmpDir.listFiles()?.forEach { file ->
            if (maxAgeMillis == 0L || file.lastModified() < cutoff) {
                runCatching { file.delete() }
            }
        }
    }
}
