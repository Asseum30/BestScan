package com.bestscan.app.util

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PinManagerTest {

    @Test
    fun hashAndVerify_roundTripSucceedsAndUsesUniqueSalt() {
        val hash1 = PinManager.hashPin("1234", iterations = 2_000)
        val hash2 = PinManager.hashPin("1234", iterations = 2_000)

        assertTrue(PinManager.isHashed(hash1))
        assertNotEquals("Salted hashes must differ for identical PINs", hash1, hash2)
        assertTrue(PinManager.verifyPin("1234", hash1))
        assertTrue(PinManager.verifyPin("1234", hash2))
        assertFalse(PinManager.verifyPin("4321", hash1))
        assertFalse(PinManager.verifyPin("", hash1))
    }

    @Test
    fun migrateIfNeeded_convertsLegacyPlaintextPinToSaltedHash() {
        val migrated = PinManager.migrateIfNeeded("9876")
        assertTrue(PinManager.isHashed(migrated))
        assertNotEquals("9876", migrated)
        assertTrue(PinManager.verifyPin("9876", migrated))
        assertFalse(PinManager.verifyPin("1111", migrated))

        // Already-hashed value stays identical
        assertEquals(migrated, PinManager.migrateIfNeeded(migrated))
        assertNull(PinManager.migrateIfNeeded(null))
        assertNull(PinManager.migrateIfNeeded(""))
    }

    @Test
    fun cooldownSchedule_escalatesOnRepeatedFailures() {
        assertEquals(0L, PinManager.cooldownMillisForFailures(1))
        assertEquals(0L, PinManager.cooldownMillisForFailures(2))
        assertEquals(5_000L, PinManager.cooldownMillisForFailures(3))
        assertEquals(15_000L, PinManager.cooldownMillisForFailures(4))
        assertEquals(30_000L, PinManager.cooldownMillisForFailures(5))
        assertEquals(60_000L, PinManager.cooldownMillisForFailures(6))
        assertEquals(300_000L, PinManager.cooldownMillisForFailures(7))
        assertEquals(300_000L, PinManager.cooldownMillisForFailures(20))
    }

    @Test
    fun api24FallbackPbkdf2ViaMac_matchesJcaSecretKeyFactoryAndRfcVectorsBitForBit() {
        // Known PBKDF2-HMAC-SHA256 standard test vectors (password="password", salt="salt")
        val v1 = PinManager.pbkdf2HmacSha256ViaMac("password".toCharArray(), "salt".toByteArray(), 1, 256)
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            v1.joinToString("") { "%02x".format(it) }
        )

        val v2 = PinManager.pbkdf2HmacSha256ViaMac("password".toCharArray(), "salt".toByteArray(), 2, 256)
        assertEquals(
            "ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43",
            v2.joinToString("") { "%02x".format(it) }
        )

        val v4096 = PinManager.pbkdf2HmacSha256ViaMac("password".toCharArray(), "salt".toByteArray(), 4096, 256)
        assertEquals(
            "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
            v4096.joinToString("") { "%02x".format(it) }
        )

        // Multi-block (512-bit) derivation matches JCA SecretKeyFactory identically
        val salt = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
        val jcaBytes = PinManager.derivePbkdf2HmacSha256("2468".toCharArray(), salt, 2_000, 512)
        val macBytes = PinManager.pbkdf2HmacSha256ViaMac("2468".toCharArray(), salt, 2_000, 512)
        assertArrayEquals("API 24-25 fallback must match JCA PBKDF2WithHmacSHA256 bit-for-bit", jcaBytes, macBytes)

        // Hash created via JCA verifies identically via API 24-25 Mac fallback and vice versa
        val jcaHash = PinManager.hashPin("7531", iterations = 2_000)
        val originalDeriver = PinManager.pbkdf2Deriver
        try {
            PinManager.pbkdf2Deriver = PinManager::pbkdf2HmacSha256ViaMac
            assertEquals(PinVerificationResult.MATCH, PinManager.verifyPinDetailed("7531", jcaHash))
            assertEquals(PinVerificationResult.MISMATCH, PinManager.verifyPinDetailed("0000", jcaHash))

            val macHash = PinManager.hashPin("8642", iterations = 2_000)
            PinManager.pbkdf2Deriver = PinManager::derivePbkdf2HmacSha256
            assertEquals(PinVerificationResult.MATCH, PinManager.verifyPinDetailed("8642", macHash))
        } finally {
            PinManager.pbkdf2Deriver = originalDeriver
        }
    }

    @Test
    fun unavailableCryptoProvider_isNeverClassifiedAsIncorrectPin() {
        val hash = PinManager.hashPin("2468", iterations = 2_000)
        val originalDeriver = PinManager.pbkdf2Deriver
        try {
            PinManager.pbkdf2Deriver = { _, _, _, _ ->
                throw CryptoProviderUnavailableException("Simulated missing JCA provider")
            }
            val result = PinManager.verifyPinDetailed("2468", hash)
            assertEquals(PinVerificationResult.CRYPTO_UNAVAILABLE, result)
        } finally {
            PinManager.pbkdf2Deriver = originalDeriver
        }
    }
}
