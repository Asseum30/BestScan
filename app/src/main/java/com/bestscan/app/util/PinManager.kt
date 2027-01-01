package com.bestscan.app.util

import android.content.Context
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class CryptoProviderUnavailableException(message: String, cause: Throwable? = null) :
    GeneralSecurityException(message, cause)

enum class PinVerificationResult {
    MATCH,
    MISMATCH,
    CRYPTO_UNAVAILABLE
}

/**
 * Cryptographic PIN hashing and persistent brute-force rate limiting.
 *
 * Uses PBKDF2WithHmacSHA256 (65,536 iterations, 16-byte random salt, 256-bit key)
 * and constant-time digest comparison.
 *
 * Android API 24-25 compatibility:
 * - Android's JCA `SecretKeyFactory("PBKDF2WithHmacSHA256")` was introduced in API 26,
 *   while `Mac("HmacSHA256")` has been supported since API 1.
 * - When `SecretKeyFactory("PBKDF2WithHmacSHA256")` is unavailable, this class falls back
 *   to an exact RFC 2898 §5.2 PBKDF2-HMAC-SHA256 derivation over `Mac("HmacSHA256")`,
 *   producing bit-for-bit identical 256-bit derived keys with zero cryptographic downgrade.
 * - If no HMAC-SHA256 cryptographic provider is available, throws [CryptoProviderUnavailableException]
 *   and returns [PinVerificationResult.CRYPTO_UNAVAILABLE] from [verifyPinDetailed] instead of
 *   misclassifying the failure as an incorrect PIN.
 */
object PinManager {

    private const val HASH_PREFIX = "pbkdf2_sha256"
    private const val DEFAULT_ITERATIONS = 65_536
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_BYTES = 16

    @Volatile
    internal var pbkdf2Deriver: (CharArray, ByteArray, Int, Int) -> ByteArray = ::derivePbkdf2HmacSha256

    fun isHashed(storedValue: String?): Boolean {
        if (storedValue.isNullOrBlank()) return false
        val parts = storedValue.split(":")
        return parts.size == 4 && parts[0] == HASH_PREFIX
    }

    fun hashPin(pin: String, iterations: Int = DEFAULT_ITERATIONS): String {
        val salt = ByteArray(SALT_BYTES)
        SecureRandom().nextBytes(salt)
        val chars = pin.toCharArray()
        return try {
            val derived = pbkdf2Deriver(chars, salt, iterations, KEY_LENGTH_BITS)
            "$HASH_PREFIX:$iterations:${toHex(salt)}:${toHex(derived)}"
        } finally {
            chars.fill('\u0000')
        }
    }

    fun verifyPin(inputPin: String, storedValue: String?): Boolean {
        return when (verifyPinDetailed(inputPin, storedValue)) {
            PinVerificationResult.MATCH -> true
            PinVerificationResult.MISMATCH -> false
            PinVerificationResult.CRYPTO_UNAVAILABLE ->
                throw CryptoProviderUnavailableException("PBKDF2-HMAC-SHA256 provider unavailable")
        }
    }

    fun verifyPinDetailed(inputPin: String, storedValue: String?): PinVerificationResult {
        if (storedValue.isNullOrBlank()) return PinVerificationResult.MISMATCH
        val parts = storedValue.split(":")
        return if (parts.size == 4 && parts[0] == HASH_PREFIX) {
            val iterations = parts[1].toIntOrNull() ?: return PinVerificationResult.MISMATCH
            if (iterations < 1_000) return PinVerificationResult.MISMATCH
            val salt = try {
                fromHex(parts[2])
            } catch (_: IllegalArgumentException) {
                return PinVerificationResult.MISMATCH
            }
            val expected = try {
                fromHex(parts[3])
            } catch (_: IllegalArgumentException) {
                return PinVerificationResult.MISMATCH
            }
            if (salt.isEmpty() || expected.isEmpty()) return PinVerificationResult.MISMATCH

            val chars = inputPin.toCharArray()
            try {
                val actual = pbkdf2Deriver(chars, salt, iterations, expected.size * 8)
                if (MessageDigest.isEqual(expected, actual)) {
                    PinVerificationResult.MATCH
                } else {
                    PinVerificationResult.MISMATCH
                }
            } catch (_: CryptoProviderUnavailableException) {
                PinVerificationResult.CRYPTO_UNAVAILABLE
            } catch (_: GeneralSecurityException) {
                PinVerificationResult.CRYPTO_UNAVAILABLE
            } finally {
                chars.fill('\u0000')
            }
        } else {
            // Legacy v2.0.0 plaintext compatibility (migrated immediately on load)
            val matched = MessageDigest.isEqual(
                storedValue.toByteArray(Charsets.UTF_8),
                inputPin.toByteArray(Charsets.UTF_8)
            )
            if (matched) PinVerificationResult.MATCH else PinVerificationResult.MISMATCH
        }
    }

    /**
     * Migrates a legacy plaintext PIN to a salted PBKDF2 hash.
     * Already-hashed values are returned unchanged.
     */
    fun migrateIfNeeded(storedValue: String?): String? {
        if (storedValue.isNullOrBlank()) return null
        return if (isHashed(storedValue)) storedValue else hashPin(storedValue)
    }

    /**
     * Computes cooldown delay in milliseconds based on consecutive failed attempts.
     * 1-2 failures: 0s | 3: 5s | 4: 15s | 5: 30s | 6: 60s | 7+: 300s
     */
    fun cooldownMillisForFailures(failures: Int): Long = when {
        failures < 3 -> 0L
        failures == 3 -> 5_000L
        failures == 4 -> 15_000L
        failures == 5 -> 30_000L
        failures == 6 -> 60_000L
        else -> 300_000L
    }

    internal fun derivePbkdf2HmacSha256(
        password: CharArray,
        salt: ByteArray,
        iterations: Int,
        keyBits: Int
    ): ByteArray {
        val spec = PBEKeySpec(password, salt, iterations, keyBits)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } catch (_: NoSuchAlgorithmException) {
            // Android API 24 & 25 lack SecretKeyFactory("PBKDF2WithHmacSHA256");
            // fall back to exact RFC 2898 §5.2 PBKDF2-HMAC-SHA256 over JCA Mac("HmacSHA256").
            pbkdf2HmacSha256ViaMac(password, salt, iterations, keyBits)
        } finally {
            spec.clearPassword()
        }
    }

    /**
     * Exact RFC 2898 §5.2 PBKDF2-HMAC-SHA256 implementation using JCA `Mac("HmacSHA256")`
     * (supported on all Android versions since API 1). Produces bit-for-bit identical output
     * to `SecretKeyFactory("PBKDF2WithHmacSHA256")` with zero downgrade.
     */
    internal fun pbkdf2HmacSha256ViaMac(
        password: CharArray,
        salt: ByteArray,
        iterations: Int,
        keyBits: Int
    ): ByteArray {
        require(iterations > 0) { "iterations must be positive" }
        require(keyBits > 0 && keyBits % 8 == 0) { "keyBits must be a positive multiple of 8" }

        val dkLen = keyBits / 8
        val mac = try {
            Mac.getInstance("HmacSHA256")
        } catch (e: NoSuchAlgorithmException) {
            throw CryptoProviderUnavailableException("HmacSHA256 provider unavailable", e)
        }

        val encoded: ByteBuffer = Charsets.UTF_8.encode(CharBuffer.wrap(password))
        val passwordBytes = ByteArray(encoded.remaining())
        encoded.get(passwordBytes)
        if (encoded.hasArray()) {
            encoded.array().fill(0)
        }

        return try {
            // JCA SecretKeySpec rejects an empty byte array; RFC 2104 pads a zero-length key with 0x00 bytes anyway.
            val keyBytes = if (passwordBytes.isEmpty()) ByteArray(1) else passwordBytes
            mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
            val hLen = mac.macLength
            val blocks = (dkLen + hLen - 1) / hLen
            val output = ByteArray(blocks * hLen)
            val blockIndexBytes = ByteArray(4)

            for (block in 1..blocks) {
                blockIndexBytes[0] = (block ushr 24).toByte()
                blockIndexBytes[1] = (block ushr 16).toByte()
                blockIndexBytes[2] = (block ushr 8).toByte()
                blockIndexBytes[3] = block.toByte()

                mac.reset()
                mac.update(salt)
                mac.update(blockIndexBytes)
                var u = mac.doFinal()
                val t = u.copyOf()

                for (iter in 2..iterations) {
                    mac.reset()
                    u = mac.doFinal(u)
                    for (j in t.indices) {
                        t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                    }
                }
                System.arraycopy(t, 0, output, (block - 1) * hLen, hLen)
                t.fill(0)
                u.fill(0)
            }
            output.copyOf(dkLen)
        } catch (e: GeneralSecurityException) {
            throw CryptoProviderUnavailableException("PBKDF2-HMAC-SHA256 derivation failed", e)
        } finally {
            passwordBytes.fill(0)
        }
    }

    private fun toHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val hexDigits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = hexDigits[v ushr 4]
            chars[i * 2 + 1] = hexDigits[v and 0x0F]
        }
        return String(chars)
    }

    private fun fromHex(hex: String): ByteArray {
        if (hex.length % 2 != 0) throw IllegalArgumentException("Invalid hex length")
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) throw IllegalArgumentException("Invalid hex char")
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}

/**
 * Persists failed PIN attempt counters and lockout deadlines per document ID
 * so dismissing the dialog or restarting the app cannot bypass cooldown delays.
 */
class PinAttemptTracker(context: Context) {
    private val prefs = context.getSharedPreferences("bestscan_pin_attempts", Context.MODE_PRIVATE)

    fun remainingCooldownMillis(docId: String, nowMillis: Long = System.currentTimeMillis()): Long {
        val unlockAt = prefs.getLong("unlock_$docId", 0L)
        return (unlockAt - nowMillis).coerceAtLeast(0L)
    }

    fun recordFailure(docId: String, nowMillis: Long = System.currentTimeMillis()): Long {
        val failures = prefs.getInt("fail_$docId", 0) + 1
        val cooldown = PinManager.cooldownMillisForFailures(failures)
        val unlockAt = if (cooldown > 0L) nowMillis + cooldown else 0L
        prefs.edit()
            .putInt("fail_$docId", failures)
            .putLong("unlock_$docId", unlockAt)
            .apply()
        return cooldown
    }

    fun recordSuccess(docId: String) {
        prefs.edit()
            .remove("fail_$docId")
            .remove("unlock_$docId")
            .apply()
    }
}
