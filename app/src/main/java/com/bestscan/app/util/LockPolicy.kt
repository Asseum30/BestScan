package com.bestscan.app.util

import com.bestscan.app.model.ScannedDocument

/**
 * Centralized PIN lock policy used across all single-document and multi-select actions.
 */
data class PendingLockChallenge(
    val remainingLockedDocs: List<ScannedDocument>,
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
     * When a new document is derived from one or more source documents
     * (signed, watermarked, extracted, or merged), preserve the lock hash
     * if ANY source document was locked.
     */
    fun inheritedPinHash(sources: List<ScannedDocument>): String? =
        sources.firstOrNull { it.isLocked }?.pinHash
}
