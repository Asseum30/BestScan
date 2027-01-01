package com.bestscan.app.util

import android.content.Context
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Cryptographic PIN hashing and persistent brute-force rate limiting.
 *
 * Uses PBKDF2WithHmacSHA256 (65,536 iterations, 16-byte random salt, 256-bit key)
 * and constant-time digest comparison. Uses java.util.Base64 (API 26+) fallback-safe
 * hex encoding so unit tests run identically on JVM and Android API 24+.
 */
object PinManager {

    private const val HASH_PREFIX = "pbkdf2_sha256"
    private const val DEFAULT_ITERATIONS = 65_536
    private const val KEY_LENGTH_BITS = 256
    private const val SALT_BYTES = 16

    fun isHashed(storedValue: String?): Boolean {
        if (storedValue.isNullOrBlank()) return false
        val parts = storedValue.split(":")
        return parts.size == 4 && parts[0] == HASH_PREFIX
    }

    fun hashPin(pin: String, iterations: Int = DEFAULT_ITERATIONS): String {
        val salt = ByteArray(SALT_BYTES)
        SecureRandom().nextBytes(salt)
        val derived = pbkdf2(pin.toCharArray(), salt, iterations, KEY_LENGTH_BITS)
        return "$HASH_PREFIX:$iterations:${toHex(salt)}:${toHex(derived)}"
    }

    fun verifyPin(inputPin: String, storedValue: String?): Boolean {
        if (storedValue.isNullOrBlank()) return false
        val parts = storedValue.split(":")
        return if (parts.size == 4 && parts[0] == HASH_PREFIX) {
            try {
                val iterations = parts[1].toInt()
                if (iterations < 1_000) return false
                val salt = fromHex(parts[2])
                val expected = fromHex(parts[3])
                if (salt.isEmpty() || expected.isEmpty()) return false
                val actual = pbkdf2(inputPin.toCharArray(), salt, iterations, expected.size * 8)
                MessageDigest.isEqual(expected, actual)
            } catch (_: Exception) {
                false
            }
        } else {
            // Legacy v2.0.0 plaintext compatibility (migrated immediately on load)
            MessageDigest.isEqual(
                storedValue.toByteArray(Charsets.UTF_8),
                inputPin.toByteArray(Charsets.UTF_8)
            )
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

    private fun pbkdf2(password: CharArray, salt: ByteArray, iterations: Int, keyBits: Int): ByteArray {
        val spec = PBEKeySpec(password, salt, iterations, keyBits)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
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
