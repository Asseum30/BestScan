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

/**
 * In-memory foreground session authorization tracker bound to monotonically increasing session epochs.
 *
 * - Never persisted to SavedStateHandle or disk (automatically empty after process death).
 * - When the app enters the background (excluding configuration changes like screen rotation),
 *   all unlocked grants are cleared and [sessionEpoch] increments.
 * - Any asynchronous operation (sign, watermark, merge, extract, reorder, PIN update, OCR) captures
 *   [captureForegroundEpoch] before starting and can ONLY grant/preserve authorization on completion
 *   if the foreground session epoch is still unchanged.
 */
class SessionAuthorizationTracker(initiallyForeground: Boolean = true) {

    var sessionEpoch: Long = 1L
        private set

    var isForeground: Boolean = initiallyForeground
        private set

    private val unlockedIds = LinkedHashSet<String>()

    val unlockedDocIds: Set<String>
        get() = unlockedIds.toSet()

    fun onForeground() {
        isForeground = true
    }

    /**
     * Call on `ON_STOP`. When [isChangingConfigurations] is true (e.g., screen rotation),
     * keeps the active foreground session and unlocked documents intact.
     */
    fun onBackground(isChangingConfigurations: Boolean): Boolean {
        if (isChangingConfigurations) return false
        isForeground = false
        sessionEpoch += 1L
        unlockedIds.clear()
        return true
    }

    /**
     * Captures the active foreground epoch before launching an async operation, or `-1L` if not foreground.
     */
    fun captureForegroundEpoch(): Long = if (isForeground) sessionEpoch else -1L

    /**
     * Returns true iff [capturedEpoch] still matches the current active foreground session.
     */
    fun isEpochActive(capturedEpoch: Long): Boolean =
        isForeground && capturedEpoch > 0L && capturedEpoch == sessionEpoch

    /**
     * Grants in-memory session access to [docId] only when the foreground session is active
     * and (if provided) [capturedEpoch] has not expired.
     */
    fun grant(docId: String, capturedEpoch: Long = sessionEpoch): Boolean {
        if (!isEpochActive(capturedEpoch)) return false
        unlockedIds.add(docId)
        return true
    }

    fun revoke(docId: String) {
        unlockedIds.remove(docId)
    }

    fun revokeAll(docIds: Collection<String>) {
        unlockedIds.removeAll(docIds.toSet())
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
