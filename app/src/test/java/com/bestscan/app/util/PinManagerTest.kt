package com.bestscan.app.util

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
}
