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

    @Test
    fun restoredLockedDocumentAndDialogs_requirePinWhenSessionGrantsEmpty() {
        val hash = PinManager.hashPin("2468", iterations = 2_000)
        val unlocked = fakeDoc("u1")
        val lockedViewer = fakeDoc("l1", hash)
        val lockedShareSheet = fakeDoc("l2", hash)

        // Fresh process / post-background state: sessionUnlockedDocIds is empty
        val emptySession = emptySet<String>()
        assertTrue(LockPolicy.isAuthorizedInSession(unlocked, emptySession))
        assertFalse(LockPolicy.isAuthorizedInSession(lockedViewer, emptySession))
        assertTrue(LockPolicy.needsSessionReauth(lockedViewer, emptySession))
        assertFalse(LockPolicy.needsSessionReauth(unlocked, emptySession))

        val toReauth = LockPolicy.unauthorizedLockedDocs(
            candidates = listOf(unlocked, lockedViewer, lockedShareSheet, lockedViewer, null),
            sessionUnlockedDocIds = emptySession
        )
        assertEquals(listOf("l1", "l2"), toReauth.map { it.id })

        // Once l1 is verified in current foreground session, only l2 remains unauthorized
        val partialSession = setOf("l1")
        assertTrue(LockPolicy.isAuthorizedInSession(lockedViewer, partialSession))
        assertFalse(LockPolicy.isAuthorizedInSession(lockedShareSheet, partialSession))
        assertEquals(
            listOf("l2"),
            LockPolicy.unauthorizedLockedDocs(listOf(lockedViewer, lockedShareSheet), partialSession).map { it.id }
        )
    }

    @Test
    fun asyncOperationCompletingAfterBackground_cannotRestoreExpiredAuthorization() {
        val tracker = SessionAuthorizationTracker(initiallyForeground = true)
        assertTrue(tracker.grant("doc_source"))
        val opEpoch = tracker.captureForegroundEpoch()
        assertTrue(tracker.isEpochActive(opEpoch))

        // App enters background while async sign/watermark/merge/edit/pin operation is in flight
        assertTrue(tracker.onBackground(isChangingConfigurations = false))
        assertTrue(tracker.unlockedDocIds.isEmpty())
        assertFalse(tracker.isEpochActive(opEpoch))

        // Async operation completes while backgrounded — MUST NOT grant authorization
        assertFalse(tracker.grant("doc_derived", capturedEpoch = opEpoch))
        assertTrue(tracker.unlockedDocIds.isEmpty())

        // User returns to foreground — stale opEpoch STILL cannot restore authorization!
        tracker.onForeground()
        assertFalse(tracker.isEpochActive(opEpoch))
        assertFalse(tracker.grant("doc_derived", capturedEpoch = opEpoch))
        assertTrue(tracker.unlockedDocIds.isEmpty())

        // New explicit PIN verification in the new foreground epoch succeeds
        val newEpoch = tracker.captureForegroundEpoch()
        assertTrue(tracker.grant("doc_derived", capturedEpoch = newEpoch))
        assertEquals(setOf("doc_derived"), tracker.unlockedDocIds)
    }

    @Test
    fun screenRotation_preservesForegroundSessionEpochAndUnlockedDocs() {
        val tracker = SessionAuthorizationTracker(initiallyForeground = true)
        assertTrue(tracker.grant("doc_locked"))
        val epochBeforeRotation = tracker.captureForegroundEpoch()

        // Configuration change (rotation) must NOT clear authorization or bump epoch
        assertFalse(tracker.onBackground(isChangingConfigurations = true))
        tracker.onForeground()

        assertEquals(epochBeforeRotation, tracker.sessionEpoch)
        assertTrue(tracker.isEpochActive(epochBeforeRotation))
        assertEquals(setOf("doc_locked"), tracker.unlockedDocIds)
    }

    @Test
    fun evaluateAction_blocksSingleAndBatchActionsForInconsistentDocuments_whileAllowingHealthyOnes() {
        val hash = PinManager.hashPin("1357", iterations = 2_000)
        val inconsistent = fakeDoc("bad_1", pinHash = null) // metadata claims unlocked, disk is encrypted
        val healthyUnlocked = fakeDoc("ok_1", pinHash = null)
        val healthyLocked = fakeDoc("ok_2", pinHash = hash)
        val unavailable = setOf(inconsistent.id)

        // Single action on inconsistent doc -> blocked
        val singleBad = LockPolicy.evaluateAction(listOf(inconsistent), unavailable)
        assertTrue(singleBad is DocumentActionDecision.BlockedForRecovery)
        assertEquals(listOf(inconsistent.id), (singleBad as DocumentActionDecision.BlockedForRecovery).blockedDocs.map { it.id })

        // Batch action mixing inconsistent + healthy docs -> blocked
        val batchMixed = LockPolicy.evaluateAction(listOf(healthyUnlocked, inconsistent, healthyLocked), unavailable)
        assertTrue(batchMixed is DocumentActionDecision.BlockedForRecovery)
        assertEquals(listOf(inconsistent.id), (batchMixed as DocumentActionDecision.BlockedForRecovery).blockedDocs.map { it.id })

        // Stale session grant or unlocked metadata MUST NOT authorize an unavailable document
        assertFalse(LockPolicy.isAuthorizedInSession(inconsistent, setOf(inconsistent.id), unavailable))
        assertFalse(LockPolicy.isAuthorizedInSession(inconsistent, emptySet(), unavailable))
        assertTrue(
            LockPolicy.unauthorizedLockedDocs(listOf(inconsistent), emptySet(), unavailable).isEmpty()
        )

        // Healthy documents remain completely unaffected
        assertEquals(DocumentActionDecision.Allow, LockPolicy.evaluateAction(listOf(healthyUnlocked), unavailable))
        val lockedDecision = LockPolicy.evaluateAction(listOf(healthyUnlocked, healthyLocked), unavailable)
        assertTrue(lockedDecision is DocumentActionDecision.RequirePin)
        assertEquals(listOf(healthyLocked.id), (lockedDecision as DocumentActionDecision.RequirePin).lockedDocs.map { it.id })
        assertTrue(LockPolicy.isAuthorizedInSession(healthyUnlocked, emptySet(), unavailable))
        assertTrue(LockPolicy.isAuthorizedInSession(healthyLocked, setOf(healthyLocked.id), unavailable))
    }
}
