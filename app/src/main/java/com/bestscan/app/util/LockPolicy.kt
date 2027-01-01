package com.bestscan.app.util

import com.bestscan.app.model.ScannedDocument

/**
 * Centralized PIN lock policy used across all single-document and multi-select actions.
 */
data class PendingLockChallenge(
    val remainingLockedDocs: List<ScannedDocument>,
    val onDismissed: () -> Unit = {},
    val onAllUnlocked: () -> Unit
) {
    val currentDoc: ScannedDocument
        get() = remainingLockedDocs.first()

    fun advanceOrFinish(): PendingLockChallenge? {
        val next = remainingLockedDocs.drop(1)
        return if (next.isEmpty()) null else copy(remainingLockedDocs = next)
    }
}

object LockPolicy {

    fun lockedDocumentsIn(docs: List<ScannedDocument>): List<ScannedDocument> =
        docs.filter { it.isLocked }

    fun requiresPin(docs: List<ScannedDocument>): Boolean =
        docs.any { it.isLocked }

    /**
     * Checks whether [doc] may be displayed in the current in-memory foreground session.
     * Locked documents require their ID to be present in [sessionUnlockedDocIds], which is
     * never saved to SavedStateHandle and is cleared whenever the app goes to background.
     */
    fun isAuthorizedInSession(doc: ScannedDocument?, sessionUnlockedDocIds: Set<String>): Boolean {
        if (doc == null) return false
        return !doc.isLocked || sessionUnlockedDocIds.contains(doc.id)
    }

    /**
     * Returns true when a restored or currently referenced document is locked and no longer
     * authorized in the current foreground session (e.g., after process death or backgrounding).
     */
    fun needsSessionReauth(doc: ScannedDocument?, sessionUnlockedDocIds: Set<String>): Boolean {
        if (doc == null) return false
        return doc.isLocked && !sessionUnlockedDocIds.contains(doc.id)
    }

    /**
     * Returns all distinct locked documents among [candidates] that require PIN re-verification
     * in the current foreground session.
     */
    fun unauthorizedLockedDocs(
        candidates: List<ScannedDocument?>,
        sessionUnlockedDocIds: Set<String>
    ): List<ScannedDocument> = candidates
        .filterNotNull()
        .distinctBy { it.id }
        .filter { needsSessionReauth(it, sessionUnlockedDocIds) }

    /**
     * When a new document is derived from one or more source documents
     * (signed, watermarked, extracted, or merged), preserve the lock hash
     * if ANY source document was locked.
     */
    fun inheritedPinHash(sources: List<ScannedDocument>): String? =
        sources.firstOrNull { it.isLocked }?.pinHash
}
