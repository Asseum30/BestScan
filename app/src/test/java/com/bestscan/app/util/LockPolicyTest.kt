package com.bestscan.app.util

import com.bestscan.app.model.ScannedDocument
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LockPolicyTest {

    private fun fakeDoc(id: String, pinHash: String? = null) = ScannedDocument(
        id = id,
        name = "Doc $id",
        pdfPath = "/tmp/$id.pdf",
        thumbnailPath = null,
        pageCount = 1,
        createdAt = 1L,
        pinHash = pinHash
    )

    @Test
    fun multiSelect_requiresPinForEveryLockedDocument() {
        val hashA = PinManager.hashPin("1111", iterations = 2_000)
        val hashB = PinManager.hashPin("2222", iterations = 2_000)
        val docs = listOf(fakeDoc("1"), fakeDoc("2", hashA), fakeDoc("3"), fakeDoc("4", hashB))

        val locked = LockPolicy.lockedDocumentsIn(docs)
        assertTrue(LockPolicy.requiresPin(docs))
        assertEquals(listOf("2", "4"), locked.map { it.id })

        var unlocked = false
        var challenge: PendingLockChallenge? = PendingLockChallenge(locked) { unlocked = true }
        assertEquals("2", challenge!!.currentDoc.id)
        challenge = challenge.advanceOrFinish()
        assertNotNull(challenge)
        assertEquals("4", challenge!!.currentDoc.id)
        assertFalse(unlocked)
        val finished = challenge.advanceOrFinish()
        assertNull(finished)
    }

    @Test
    fun derivedDocument_inheritsLockIfAnySourceIsLocked() {
        val hash = PinManager.hashPin("4321", iterations = 2_000)
        val unlockedDoc = fakeDoc("u")
        val lockedDoc = fakeDoc("l", hash)

        assertNull(LockPolicy.inheritedPinHash(listOf(unlockedDoc)))
        assertEquals(hash, LockPolicy.inheritedPinHash(listOf(lockedDoc)))
        assertEquals(hash, LockPolicy.inheritedPinHash(listOf(unlockedDoc, lockedDoc)))
    }
}
