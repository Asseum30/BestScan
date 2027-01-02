package com.bestscan.app.viewmodel

import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.bestscan.app.data.DocumentRepository
import com.bestscan.app.data.PinUpdateErrorKind
import com.bestscan.app.data.PinUpdateResult
import com.bestscan.app.data.PreferencesManager
import com.bestscan.app.data.RepositoryMutationResult
import com.bestscan.app.domain.DocumentUseCases
import com.bestscan.app.domain.OperationErrorKind
import com.bestscan.app.domain.OperationResult
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.AppLanguagePreference
import com.bestscan.app.i18n.AppThemeMode
import com.bestscan.app.model.DocumentFolder
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.DocumentCrypto
import com.bestscan.app.util.PageBatchOutcome
import com.bestscan.app.util.PdfTools
import com.bestscan.app.util.SessionAuthorizationTracker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

enum class ScanModeRequest {
    DOCUMENT,
    ID_CARD,
    TIMESTAMP,
    APPEND_TO_DOC
}

enum class ImageImportMode {
    NEW_PDF,
    COLLAGE,
    APPEND_TO_DOC
}

enum class PendingStorageAction {
    GALLERY_IMAGES,
    LONG_IMAGE_GALLERY,
    DOWNLOADS_PDF
}

data class StudioSession(
    val sessionId: String,
    val sessionDir: File,
    val pages: List<com.bestscan.app.util.StudioPageState>,
    val selectedPageIndex: Int = 0,
    val initialTitle: String,
    val currentTitle: String = initialTitle,
    val scanMode: String,
    val applyTimestamp: Boolean,
    val editingExistingDocId: String? = null,
    val sourcePdfPath: String? = null,
    val sourcePageCount: Int = pages.size,
    val canRetake: Boolean = false,
    val isLockedSource: Boolean = false,
    val errorKind: OperationErrorKind? = null,
    val pendingRetryShareAfterSave: Boolean = false,
    val draftDurablyPersisted: Boolean = true,
    val isDraftPersistenceError: Boolean = false
) {
    val safeSelectedIndex: Int
        get() = selectedPageIndex.coerceIn(0, (pages.size - 1).coerceAtLeast(0))

    val isModified: Boolean
        get() {
            if (editingExistingDocId == null) return true
            if (currentTitle.trim() != initialTitle.trim()) return true
            if (pages.size != sourcePageCount) return true
            return pages.indices.any { idx ->
                val page = pages[idx]
                page.sourcePageIndex != idx || page.hasVisualEdits
            }
        }

    val needsDiscardConfirmation: Boolean
        get() = editingExistingDocId == null || isModified
}

data class BestScanUiState(
    val documents: List<ScannedDocument> = emptyList(),
    val folders: List<DocumentFolder> = emptyList(),
    val selectedTab: Int = 0,
    val activeDocumentId: String? = null,
    val sessionUnlockedDocIds: Set<String> = emptySet(),
    val sessionEpoch: Long = 1L,
    val libraryLoaded: Boolean = false,
    val isBusy: Boolean = false,
    val isStudioSaving: Boolean = false,
    val language: AppLanguage = AppLanguage.EN,
    val languagePreference: AppLanguagePreference = AppLanguagePreference.System,
    val themeMode: AppThemeMode = AppThemeMode.DARK,
    val metadataCorrupted: Boolean = false,
    val missingIndexRecoveryRequired: Boolean = false,
    val unindexedRecoveryFileCount: Int = 0,
    val recoveryNoticeDismissedForSession: Boolean = false,
    val failedEncryptionMigrationCount: Int = 0,
    val pendingPinRecoveryCount: Int = 0,
    val inconsistentProtectionDocIds: Set<String> = emptySet(),
    // Strictly in-memory OCR display state (never persisted to SavedStateHandle or rememberSaveable)
    val quickOcrResult: String? = null,
    val quickOcrSourceDocId: String? = null,
    // Session-scoped Studio Editor draft (durable atomic backup lives in private filesDir/studio_drafts)
    val studioSession: StudioSession? = null,
    // True when a locked Studio draft lost session auth and user cancelled PIN re-entry (preserves edits securely)
    val studioLockedHidden: Boolean = false
) {
    val activeDocument: ScannedDocument?
        get() = activeDocumentId?.let { id -> documents.find { it.id == id } }

    val pendingSecurityRecoveryCount: Int
        get() = failedEncryptionMigrationCount + pendingPinRecoveryCount
}

/**
 * ViewModel holding BestScan UI state and persisting non-sensitive in-flight workflow context
 * in SavedStateHandle across rotation and process death.
 *
 * Security lifecycle invariants:
 * - Session unlock grants ([SessionAuthorizationTracker]) are strictly in-memory and bound to a
 *   monotonically increasing foreground [sessionEpoch].
 * - Backgrounding clears grants and increments [sessionEpoch], ensuring async operations started
 *   before backgrounding can never restore expired authorization upon completion.
 * - Documents with inconsistent on-disk protection ([BestScanUiState.inconsistentProtectionDocIds])
 *   have any stale session grants immediately revoked and are blocked for all single and batch
 *   operations until verified recovery succeeds.
 * - Sensitive OCR output is held strictly in memory and cleared when authorization expires.
 * - Concurrent async operations use an atomic counter so `isBusy` never clears prematurely.
 */
class BestScanViewModel internal constructor(
    application: Application,
    private val savedStateHandle: SavedStateHandle,
    val repository: DocumentRepository,
    private val prefs: PreferencesManager = PreferencesManager(application),
    internal val studioDraftStore: com.bestscan.app.data.StudioDraftStore = com.bestscan.app.data.StudioDraftStore(application)
) : AndroidViewModel(application) {

    constructor(
        application: Application,
        savedStateHandle: SavedStateHandle
    ) : this(
        application,
        savedStateHandle,
        DocumentRepository(application),
        PreferencesManager(application),
        com.bestscan.app.data.StudioDraftStore(application)
    )

    companion object {
        private const val KEY_SELECTED_TAB = "selected_tab"
        private const val KEY_ACTIVE_DOC_ID = "active_doc_id"
        private const val KEY_SCAN_MODE = "pending_scan_mode"
        private const val KEY_IMAGE_MODE = "pending_image_mode"
        private const val KEY_APPEND_TARGET_ID = "append_target_doc_id"
        private const val KEY_STORAGE_ACTION = "pending_storage_action"
        private const val KEY_STORAGE_DOC_ID = "pending_storage_doc_id"
        private const val KEY_RETAKE_PAGE_INDEX = "pending_retake_page_index"
    }

    val useCases = DocumentUseCases(application, repository)

    private val sessionAuth = SessionAuthorizationTracker(initiallyForeground = true)
    private val activeBusyCount = AtomicInteger(0)
    private val studioSaveInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val draftPersistMutex = kotlinx.coroutines.sync.Mutex()
    private val latestDraftSnapshot = java.util.concurrent.atomic.AtomicReference<com.bestscan.app.data.PersistedStudioDraft?>(null)
    @Volatile
    private var lastCommittedDraft: com.bestscan.app.data.PersistedStudioDraft? = null
    @Volatile
    private var draftPersistJob: kotlinx.coroutines.Job? = null

    private val initialLanguagePair = prefs.resolveLanguage()

    private val _uiState = MutableStateFlow(
        BestScanUiState(
            selectedTab = savedStateHandle.get<Int>(KEY_SELECTED_TAB) ?: 0,
            activeDocumentId = savedStateHandle.get<String>(KEY_ACTIVE_DOC_ID),
            sessionEpoch = sessionAuth.sessionEpoch,
            language = initialLanguagePair.second,
            languagePreference = initialLanguagePair.first,
            themeMode = prefs.getThemeMode()
        )
    )
    val uiState: StateFlow<BestScanUiState> = _uiState.asStateFlow()

    var pendingScanMode: ScanModeRequest
        get() = runCatching {
            ScanModeRequest.valueOf(savedStateHandle.get<String>(KEY_SCAN_MODE) ?: ScanModeRequest.DOCUMENT.name)
        }.getOrDefault(ScanModeRequest.DOCUMENT)
        set(value) {
            savedStateHandle[KEY_SCAN_MODE] = value.name
        }

    var pendingImageImportMode: ImageImportMode
        get() = runCatching {
            ImageImportMode.valueOf(savedStateHandle.get<String>(KEY_IMAGE_MODE) ?: ImageImportMode.NEW_PDF.name)
        }.getOrDefault(ImageImportMode.NEW_PDF)
        set(value) {
            savedStateHandle[KEY_IMAGE_MODE] = value.name
        }

    var targetDocIdForAppend: String?
        get() = savedStateHandle.get<String>(KEY_APPEND_TARGET_ID)
        set(value) {
            savedStateHandle[KEY_APPEND_TARGET_ID] = value
        }

    var pendingStorageAction: PendingStorageAction?
        get() = savedStateHandle.get<String>(KEY_STORAGE_ACTION)?.let {
            runCatching { PendingStorageAction.valueOf(it) }.getOrNull()
        }
        set(value) {
            savedStateHandle[KEY_STORAGE_ACTION] = value?.name
        }

    var pendingStorageDocId: String?
        get() = savedStateHandle.get<String>(KEY_STORAGE_DOC_ID)
        set(value) {
            savedStateHandle[KEY_STORAGE_DOC_ID] = value
        }

    var pendingRetakePageIndex: Int?
        get() = savedStateHandle.get<Int>(KEY_RETAKE_PAGE_INDEX)
        set(value) {
            savedStateHandle[KEY_RETAKE_PAGE_INDEX] = value
        }

    val isStudioRetakePending: Boolean
        get() = pendingRetakePageIndex != null && _uiState.value.studioSession != null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            DocumentCrypto.wipeDecryptedCache(getApplication(), maxAgeMillis = 0L)
            PdfTools.cleanupShareCache(getApplication())
            com.bestscan.app.util.ImageEditorUtils.cleanupStudioCache(getApplication(), maxAgeMillis = 0L)
        }
        viewModelScope.launch {
            val docs = repository.loadDocuments()
            val folders = repository.loadFolders()
            syncRepositorySecurityState(docs = docs, folders = folders, markLibraryLoaded = true)
            // Cold-start durable draft reconciliation BEFORE any draft cleanup
            val restored = kotlinx.coroutines.withContext(Dispatchers.IO) {
                draftPersistMutex.lock()
                try {
                    studioDraftStore.reconcileAndLoadDraft(
                        libraryDocs = docs,
                        unavailableDocIds = repository.inconsistentProtectionDocIds,
                        libraryTrusted = repository.hasTrustedLibraryMetadata
                    )
                } finally {
                    draftPersistMutex.unlock()
                }
            }
            if (restored != null && _uiState.value.studioSession == null) {
                lastCommittedDraft = restored
                _uiState.update { state ->
                    if (state.studioSession != null) {
                        state
                    } else {
                        state.copy(
                            studioSession = StudioSession(
                                sessionId = restored.sessionId,
                                sessionDir = restored.sessionDir,
                                pages = restored.pages,
                                selectedPageIndex = restored.selectedPageIndex,
                                initialTitle = restored.initialTitle,
                                currentTitle = restored.currentTitle,
                                scanMode = restored.scanMode,
                                applyTimestamp = restored.applyTimestamp,
                                editingExistingDocId = restored.editingExistingDocId,
                                sourcePdfPath = restored.sourcePdfPath,
                                sourcePageCount = restored.sourcePageCount,
                                canRetake = restored.canRetake,
                                isLockedSource = restored.isLockedSource,
                                draftDurablyPersisted = true,
                                isDraftPersistenceError = false
                            ),
                            studioLockedHidden = restored.isLockedSource
                        )
                    }
                }
            }
        }
    }

    private fun syncRepositorySecurityState(
        docs: List<ScannedDocument>? = null,
        folders: List<DocumentFolder>? = null,
        markLibraryLoaded: Boolean = false
    ) {
        val inconsistentIds = repository.inconsistentProtectionDocIds
        if (inconsistentIds.isNotEmpty()) {
            sessionAuth.revokeAll(inconsistentIds)
        }
        _uiState.update { state ->
            val clearActive = state.activeDocumentId != null && inconsistentIds.contains(state.activeDocumentId)
            if (clearActive) {
                savedStateHandle[KEY_ACTIVE_DOC_ID] = null
            }
            val clearOcr = state.quickOcrSourceDocId != null && inconsistentIds.contains(state.quickOcrSourceDocId)
            // Detach UI access to a Studio draft whose source doc entered inconsistent protection state
            // WITHOUT deleting the encrypted draft on disk so it remains recoverable once resolved.
            val detachStudio = state.studioSession?.editingExistingDocId != null &&
                inconsistentIds.contains(state.studioSession.editingExistingDocId)
            state.copy(
                documents = docs ?: state.documents,
                folders = folders ?: state.folders,
                libraryLoaded = if (markLibraryLoaded) true else state.libraryLoaded,
                activeDocumentId = if (clearActive) null else state.activeDocumentId,
                sessionUnlockedDocIds = sessionAuth.unlockedDocIds,
                metadataCorrupted = repository.hasCorruptedMetadata,
                missingIndexRecoveryRequired = repository.hasUnindexedLibraryFiles,
                unindexedRecoveryFileCount = repository.unindexedRecoveryFileCount,
                recoveryNoticeDismissedForSession = if (!repository.hasUnindexedLibraryFiles) {
                    false
                } else {
                    state.recoveryNoticeDismissedForSession
                },
                failedEncryptionMigrationCount = repository.failedMigrationDocIds.size,
                pendingPinRecoveryCount = repository.pendingPinRecoveryCount,
                inconsistentProtectionDocIds = inconsistentIds,
                quickOcrResult = if (clearOcr) null else state.quickOcrResult,
                quickOcrSourceDocId = if (clearOcr) null else state.quickOcrSourceDocId,
                studioSession = if (detachStudio) null else state.studioSession,
                studioLockedHidden = if (detachStudio) false else state.studioLockedHidden
            )
        }
    }

    /**
     * Temporarily hides the missing-index recovery banner for the current in-memory session only.
     * Never deletes `recovery_unindexed.json`; the notice automatically reappears on restart
     * or process recreation until verified resolution clears the persistent marker.
     */
    fun dismissMissingIndexNoticeForSession() {
        _uiState.update { it.copy(recoveryNoticeDismissedForSession = true) }
    }

    fun isBlockedForRecovery(docId: String?): Boolean =
        docId != null && _uiState.value.inconsistentProtectionDocIds.contains(docId)

    fun invalidateUnavailableGrants(docIds: Collection<String>) {
        if (docIds.isEmpty()) return
        val idSet = docIds.toSet()
        sessionAuth.revokeAll(idSet)
        _uiState.update { state ->
            val clearActive = state.activeDocumentId != null && idSet.contains(state.activeDocumentId)
            if (clearActive) {
                savedStateHandle[KEY_ACTIVE_DOC_ID] = null
            }
            val clearOcr = state.quickOcrSourceDocId != null && idSet.contains(state.quickOcrSourceDocId)
            state.copy(
                activeDocumentId = if (clearActive) null else state.activeDocumentId,
                sessionUnlockedDocIds = sessionAuth.unlockedDocIds,
                quickOcrResult = if (clearOcr) null else state.quickOcrResult,
                quickOcrSourceDocId = if (clearOcr) null else state.quickOcrSourceDocId
            )
        }
    }

    fun refreshLibrary() {
        viewModelScope.launch {
            val docs = repository.loadDocuments()
            val folders = repository.loadFolders()
            syncRepositorySecurityState(docs = docs, folders = folders, markLibraryLoaded = true)
        }
    }

    fun retryEncryptionMigration(onComplete: (Boolean) -> Unit) = runBusy {
        val report = repository.retryLegacyEncryptionMigration()
        val docs = repository.loadDocuments()
        syncRepositorySecurityState(docs = docs, markLibraryLoaded = true)
        onComplete(
            !report.hasFailures &&
                repository.pendingPinRecoveryCount == 0 &&
                repository.inconsistentProtectionDocIds.isEmpty() &&
                !repository.hasUnindexedLibraryFiles
        )
    }

    fun selectTab(tab: Int) {
        savedStateHandle[KEY_SELECTED_TAB] = tab
        _uiState.update { it.copy(selectedTab = tab) }
    }

    fun onAppForeground() {
        sessionAuth.onForeground()
        viewModelScope.launch(Dispatchers.IO) {
            PdfTools.cleanupShareCache(getApplication())
        }
    }

    fun onAppBackground(isChangingConfigurations: Boolean) {
        val cleared = sessionAuth.onBackground(isChangingConfigurations)
        if (cleared) {
            _uiState.update { state ->
                state.copy(
                    sessionUnlockedDocIds = emptySet(),
                    sessionEpoch = sessionAuth.sessionEpoch,
                    quickOcrResult = null,
                    quickOcrSourceDocId = null
                )
            }
        }
    }

    fun markUnlockedForSession(docId: String, capturedEpoch: Long = sessionAuth.sessionEpoch): Boolean {
        if (isBlockedForRecovery(docId)) {
            sessionAuth.revoke(docId)
            _uiState.update { it.copy(sessionUnlockedDocIds = sessionAuth.unlockedDocIds) }
            return false
        }
        val granted = sessionAuth.grant(docId, capturedEpoch)
        if (granted) {
            _uiState.update { it.copy(sessionUnlockedDocIds = sessionAuth.unlockedDocIds) }
        }
        return granted
    }

    fun revokeSessionUnlock(docId: String) {
        sessionAuth.revoke(docId)
        _uiState.update { state ->
            val clearOcr = state.quickOcrSourceDocId == docId
            state.copy(
                sessionUnlockedDocIds = sessionAuth.unlockedDocIds,
                quickOcrResult = if (clearOcr) null else state.quickOcrResult,
                quickOcrSourceDocId = if (clearOcr) null else state.quickOcrSourceDocId
            )
        }
    }

    fun clearQuickOcr() {
        _uiState.update { it.copy(quickOcrResult = null, quickOcrSourceDocId = null) }
    }

    fun openActiveDocument(
        doc: ScannedDocument?,
        markSessionUnlocked: Boolean = false,
        capturedEpoch: Long = sessionAuth.sessionEpoch
    ) {
        if (doc != null && isBlockedForRecovery(doc.id)) {
            invalidateUnavailableGrants(listOf(doc.id))
            return
        }
        savedStateHandle[KEY_ACTIVE_DOC_ID] = doc?.id
        if (doc != null && markSessionUnlocked) {
            sessionAuth.grant(doc.id, capturedEpoch)
        }
        _uiState.update { state ->
            state.copy(
                activeDocumentId = doc?.id,
                sessionUnlockedDocIds = sessionAuth.unlockedDocIds
            )
        }
    }

    fun setLanguagePreference(preference: AppLanguagePreference, configuration: Configuration? = null) {
        prefs.setLanguagePreference(preference)
        val (effectivePref, effectiveLang) = prefs.resolveLanguage(configuration)
        _uiState.update { state ->
            if (state.languagePreference == effectivePref && state.language == effectiveLang) {
                state
            } else {
                state.copy(language = effectiveLang, languagePreference = effectivePref)
            }
        }
    }

    fun setLanguage(language: AppLanguage) {
        setLanguagePreference(AppLanguagePreference.Manual(language))
    }

    fun refreshLanguageFromSystem(configuration: Configuration? = null) {
        val (effectivePref, effectiveLang) = prefs.resolveLanguage(configuration)
        _uiState.update { state ->
            if (state.languagePreference == effectivePref && state.language == effectiveLang) {
                state
            } else {
                state.copy(language = effectiveLang, languagePreference = effectivePref)
            }
        }
    }

    fun cycleLanguage() {
        val list = AppLanguage.entries
        val next = list[(list.indexOf(_uiState.value.language) + 1) % list.size]
        setLanguagePreference(AppLanguagePreference.Manual(next))
    }

    fun setThemeMode(mode: AppThemeMode) {
        prefs.setThemeMode(mode)
        _uiState.update { it.copy(themeMode = mode) }
    }

    fun findDocumentById(id: String?): ScannedDocument? =
        id?.let { target -> _uiState.value.documents.find { it.id == target } }

    private fun runBusy(block: suspend () -> Unit) {
        viewModelScope.launch {
            val active = activeBusyCount.incrementAndGet()
            _uiState.update { it.copy(isBusy = active > 0) }
            try {
                block()
            } finally {
                val remaining = activeBusyCount.decrementAndGet().coerceAtLeast(0)
                syncRepositorySecurityState()
                _uiState.update { it.copy(isBusy = remaining > 0) }
            }
        }
    }

    private fun rejectIfUnavailable(
        docIds: Collection<String>,
        onError: (OperationErrorKind) -> Unit
    ): Boolean {
        val blocked = docIds.filter { isBlockedForRecovery(it) }
        if (blocked.isEmpty()) return false
        invalidateUnavailableGrants(blocked)
        onError(OperationErrorKind.PROTECTION_RECOVERY_REQUIRED)
        return true
    }

    private fun newStudioTitle(prefix: String): String {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
        return "$prefix $stamp"
    }

    private fun StudioSession.toPersistedDraft(): com.bestscan.app.data.PersistedStudioDraft =
        com.bestscan.app.data.PersistedStudioDraft(
            sessionId = sessionId,
            sessionDir = sessionDir,
            initialTitle = initialTitle,
            currentTitle = currentTitle,
            scanMode = scanMode,
            applyTimestamp = applyTimestamp,
            editingExistingDocId = editingExistingDocId,
            sourcePdfPath = sourcePdfPath,
            sourcePageCount = sourcePageCount,
            canRetake = canRetake,
            selectedPageIndex = safeSelectedIndex,
            isLockedSource = isLockedSource,
            pages = pages
        )

    private fun persistStudioSessionAsync(session: StudioSession) {
        latestDraftSnapshot.set(session.toPersistedDraft())
        draftPersistJob = viewModelScope.launch(Dispatchers.IO) {
            draftPersistMutex.lock()
            try {
                while (true) {
                    val snap = latestDraftSnapshot.getAndSet(null) ?: break
                    val ok = studioDraftStore.saveManifest(snap)
                    if (ok) {
                        lastCommittedDraft = snap
                        _uiState.update { state ->
                            val current = state.studioSession
                            if (current != null && current.sessionId == snap.sessionId) {
                                state.copy(
                                    studioSession = current.copy(
                                        draftDurablyPersisted = true,
                                        errorKind = if (current.isDraftPersistenceError) null else current.errorKind,
                                        isDraftPersistenceError = false
                                    )
                                )
                            } else {
                                state
                            }
                        }
                    } else {
                        _uiState.update { state ->
                            val current = state.studioSession
                            if (current != null && current.sessionId == snap.sessionId) {
                                state.copy(
                                    studioSession = current.copy(
                                        draftDurablyPersisted = false,
                                        errorKind = OperationErrorKind.DRAFT_PERSIST_FAILED,
                                        isDraftPersistenceError = true
                                    )
                                )
                            } else {
                                state
                            }
                        }
                        break
                    }
                }
            } finally {
                draftPersistMutex.unlock()
            }
        }
    }

    internal suspend fun flushPendingDraftPersistence(): Boolean {
        draftPersistJob?.join()
        return kotlinx.coroutines.withContext(Dispatchers.IO) {
            draftPersistMutex.lock()
            try {
                var allSucceeded = true
                while (true) {
                    val snap = latestDraftSnapshot.getAndSet(null) ?: break
                    val ok = studioDraftStore.saveManifest(snap)
                    if (ok) {
                        lastCommittedDraft = snap
                        _uiState.update { state ->
                            val current = state.studioSession
                            if (current != null && current.sessionId == snap.sessionId) {
                                state.copy(
                                    studioSession = current.copy(
                                        draftDurablyPersisted = true,
                                        errorKind = if (current.isDraftPersistenceError) null else current.errorKind,
                                        isDraftPersistenceError = false
                                    )
                                )
                            } else {
                                state
                            }
                        }
                    } else {
                        allSucceeded = false
                        _uiState.update { state ->
                            val current = state.studioSession
                            if (current != null && current.sessionId == snap.sessionId) {
                                state.copy(
                                    studioSession = current.copy(
                                        draftDurablyPersisted = false,
                                        errorKind = OperationErrorKind.DRAFT_PERSIST_FAILED,
                                        isDraftPersistenceError = true
                                    )
                                )
                            } else {
                                state
                            }
                        }
                        break
                    }
                }
                val current = _uiState.value.studioSession
                allSucceeded && (current == null || current.draftDurablyPersisted)
            } finally {
                draftPersistMutex.unlock()
            }
        }
    }

    fun retryStudioDraftPersistence() {
        val current = _uiState.value.studioSession ?: return
        if (_uiState.value.isStudioSaving) return
        persistStudioSessionAsync(current)
    }

    /**
     * Detaches the active Studio session from in-memory UI state WITHOUT deleting the draft
     * manifest or encrypted files on disk (used when a security-state check temporarily blocks
     * the target document).
     */
    fun detachUnavailableStudioSession() {
        pendingRetakePageIndex = null
        latestDraftSnapshot.set(null)
        _uiState.update { it.copy(studioSession = null, studioLockedHidden = false) }
    }

    private fun hasProtectedPausedOrPendingDraft(): Boolean {
        val state = _uiState.value
        if (state.studioSession?.isLockedSource == true && state.studioLockedHidden) {
            return true
        }
        if (state.studioSession == null && studioDraftStore.hasPendingManifest()) {
            return true
        }
        return false
    }

    private suspend fun startStudioSessionDurable(
        sessionDir: File,
        pages: List<com.bestscan.app.util.StudioPageState>,
        initialTitle: String,
        scanMode: String,
        applyTimestamp: Boolean,
        editingExistingDocId: String? = null,
        sourcePdfPath: String? = null,
        sourcePageCount: Int = pages.size,
        canRetake: Boolean = false,
        isLockedSource: Boolean = false
    ): OperationErrorKind? {
        if (hasProtectedPausedOrPendingDraft()) {
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                if (_uiState.value.studioSession?.sessionDir != sessionDir) {
                    runCatching { sessionDir.deleteRecursively() }
                }
            }
            return OperationErrorKind.LOCKED_DRAFT_ACTIVE
        }

        val previous = _uiState.value.studioSession
        val newSession = StudioSession(
            sessionId = java.util.UUID.randomUUID().toString(),
            sessionDir = sessionDir,
            pages = pages,
            selectedPageIndex = 0,
            initialTitle = initialTitle,
            currentTitle = initialTitle,
            scanMode = scanMode,
            applyTimestamp = applyTimestamp,
            editingExistingDocId = editingExistingDocId,
            sourcePdfPath = sourcePdfPath,
            sourcePageCount = sourcePageCount,
            canRetake = canRetake,
            isLockedSource = isLockedSource,
            draftDurablyPersisted = false,
            isDraftPersistenceError = false
        )
        val newDraft = newSession.toPersistedDraft()
        val persisted = kotlinx.coroutines.withContext(Dispatchers.IO) {
            draftPersistMutex.lock()
            try {
                // Re-check inside serialized persistence section so concurrent pause/load cannot be bypassed
                if (hasProtectedPausedOrPendingDraft()) {
                    if (previous?.sessionDir != sessionDir) {
                        runCatching { sessionDir.deleteRecursively() }
                    }
                    return@withContext null
                }
                val ok = studioDraftStore.saveManifest(newDraft)
                if (ok) {
                    latestDraftSnapshot.set(null)
                    lastCommittedDraft = newDraft
                    if (previous != null && previous.sessionDir != sessionDir) {
                        runCatching { previous.sessionDir.deleteRecursively() }
                    }
                } else if (previous != null && previous.sessionDir != sessionDir) {
                    // Never retire previous sessionDir on failed replacement; only clean unused staged dir
                    runCatching { sessionDir.deleteRecursively() }
                }
                ok
            } finally {
                draftPersistMutex.unlock()
            }
        }
        if (persisted == null) {
            return OperationErrorKind.LOCKED_DRAFT_ACTIVE
        }
        if (!persisted) {
            if (previous != null) {
                // Preserve last known good session & directory untouched and surface persistence error
                _uiState.update { state ->
                    val current = state.studioSession ?: previous
                    state.copy(
                        studioSession = current.copy(
                            errorKind = OperationErrorKind.DRAFT_PERSIST_FAILED,
                            isDraftPersistenceError = true
                        )
                    )
                }
            } else {
                // Keep newly staged pages on disk and open Studio with visible Retry banner
                pendingRetakePageIndex = null
                _uiState.update {
                    it.copy(
                        studioSession = newSession.copy(
                            draftDurablyPersisted = false,
                            errorKind = OperationErrorKind.DRAFT_PERSIST_FAILED,
                            isDraftPersistenceError = true
                        ),
                        studioLockedHidden = false
                    )
                }
            }
            return OperationErrorKind.DRAFT_PERSIST_FAILED
        }
        pendingRetakePageIndex = null
        _uiState.update {
            it.copy(
                studioSession = newSession.copy(
                    draftDurablyPersisted = true,
                    errorKind = null,
                    isDraftPersistenceError = false
                ),
                studioLockedHidden = false
            )
        }
        return null
    }

    fun updateStudioPage(index: Int, transform: (com.bestscan.app.util.StudioPageState) -> com.bestscan.app.util.StudioPageState) {
        if (_uiState.value.isStudioSaving) return
        var updatedSession: StudioSession? = null
        _uiState.update { state ->
            val current = state.studioSession ?: return@update state
            if (index !in current.pages.indices) return@update state
            val mutable = current.pages.toMutableList()
            mutable[index] = transform(mutable[index])
            val next = current.copy(
                pages = mutable,
                errorKind = null,
                draftDurablyPersisted = false,
                isDraftPersistenceError = false
            )
            updatedSession = next
            state.copy(studioSession = next)
        }
        updatedSession?.let(::persistStudioSessionAsync)
    }

    fun applyStudioSignature(index: Int, signatureBitmap: Bitmap) {
        if (_uiState.value.isStudioSaving) {
            if (!signatureBitmap.isRecycled) signatureBitmap.recycle()
            return
        }
        val session = _uiState.value.studioSession
        if (session == null || index !in session.pages.indices) {
            if (!signatureBitmap.isRecycled) signatureBitmap.recycle()
            return
        }
        val pageId = session.pages[index].id
        viewModelScope.launch {
            val sigFile = kotlinx.coroutines.withContext(Dispatchers.IO) {
                studioDraftStore.persistSignatureBitmap(
                    sessionDir = session.sessionDir,
                    pageId = pageId,
                    bitmap = signatureBitmap,
                    encrypt = session.isLockedSource
                )
            }
            if (!signatureBitmap.isRecycled) signatureBitmap.recycle()
            if (sigFile == null) {
                setStudioError(OperationErrorKind.DRAFT_PERSIST_FAILED, isDraftPersistenceError = true)
                return@launch
            }
            updateStudioPage(index) { page ->
                page.copy(signatureBitmap = null, signatureFilePath = sigFile.absolutePath)
            }
        }
    }

    fun selectStudioPage(index: Int) {
        var updatedSession: StudioSession? = null
        _uiState.update { state ->
            val current = state.studioSession ?: return@update state
            val clamped = index.coerceIn(0, (current.pages.size - 1).coerceAtLeast(0))
            if (clamped == current.selectedPageIndex) return@update state
            val next = current.copy(
                selectedPageIndex = clamped,
                draftDurablyPersisted = false
            )
            updatedSession = next
            state.copy(studioSession = next)
        }
        updatedSession?.let(::persistStudioSessionAsync)
    }

    fun deleteStudioPage(index: Int) {
        if (_uiState.value.isStudioSaving) return
        var updatedSession: StudioSession? = null
        _uiState.update { state ->
            val current = state.studioSession ?: return@update state
            if (current.pages.size <= 1 || index !in current.pages.indices) return@update state
            val remaining = current.pages.toMutableList().apply { removeAt(index) }
            val nextIndex = index.coerceAtMost(remaining.lastIndex)
            val next = current.copy(
                pages = remaining,
                selectedPageIndex = nextIndex,
                errorKind = null,
                draftDurablyPersisted = false,
                isDraftPersistenceError = false
            )
            updatedSession = next
            state.copy(studioSession = next)
        }
        updatedSession?.let(::persistStudioSessionAsync)
    }

    fun updateStudioTitle(newTitle: String) {
        if (_uiState.value.isStudioSaving) return
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return
        var updatedSession: StudioSession? = null
        _uiState.update { state ->
            val current = state.studioSession ?: return@update state
            val next = current.copy(
                currentTitle = trimmed,
                errorKind = null,
                draftDurablyPersisted = false,
                isDraftPersistenceError = false
            )
            updatedSession = next
            state.copy(studioSession = next)
        }
        updatedSession?.let(::persistStudioSessionAsync)
    }

    fun setStudioError(
        kind: OperationErrorKind?,
        retryShareAfterSave: Boolean = false,
        isDraftPersistenceError: Boolean = false
    ) {
        _uiState.update { state ->
            val current = state.studioSession ?: return@update state
            state.copy(
                studioSession = current.copy(
                    errorKind = kind,
                    pendingRetryShareAfterSave = retryShareAfterSave,
                    isDraftPersistenceError = if (kind == null) false else isDraftPersistenceError
                )
            )
        }
    }

    fun dismissStudioError() {
        setStudioError(null, retryShareAfterSave = false, isDraftPersistenceError = false)
    }

    /**
     * Hides a locked Studio draft after PIN re-entry is cancelled WITHOUT discarding edits
     * and without triggering a PIN prompt loop.
     */
    fun hideLockedStudioDraft() {
        _uiState.update { state ->
            if (state.studioSession?.isLockedSource == true) {
                state.copy(studioLockedHidden = true)
            } else {
                state
            }
        }
    }

    fun resumeLockedStudioDraft() {
        _uiState.update { state ->
            if (state.studioSession != null) {
                state.copy(studioLockedHidden = false)
            } else {
                state
            }
        }
    }

    fun prepareStudioRetake(pageIndex: Int) {
        val current = _uiState.value.studioSession ?: return
        if (_uiState.value.isStudioSaving) return
        pendingRetakePageIndex = pageIndex.coerceIn(0, (current.pages.size - 1).coerceAtLeast(0))
    }

    fun handleStudioRetakeCancelled(errorKind: OperationErrorKind? = null) {
        pendingRetakePageIndex = null
        if (errorKind != null) {
            setStudioError(errorKind)
        }
    }

    fun cancelStudioSession() {
        if (_uiState.value.isStudioSaving) return
        val current = _uiState.value.studioSession ?: return
        pendingRetakePageIndex = null
        latestDraftSnapshot.set(null)
        lastCommittedDraft = null
        _uiState.update { it.copy(studioSession = null, studioLockedHidden = false) }
        draftPersistJob = viewModelScope.launch(Dispatchers.IO) {
            draftPersistMutex.lock()
            try {
                latestDraftSnapshot.set(null)
                lastCommittedDraft = null
                studioDraftStore.clearActiveDraft(current.sessionDir)
            } finally {
                draftPersistMutex.unlock()
            }
        }
    }

    fun openDocumentInStudio(
        doc: ScannedDocument,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(listOf(doc.id), onError)) return
        if (hasProtectedPausedOrPendingDraft()) {
            onError(OperationErrorKind.LOCKED_DRAFT_ACTIVE)
            return
        }
        val capturedEpoch = sessionAuth.captureForegroundEpoch()
        runBusy {
            val sessionDir = studioDraftStore.createSessionDir("doc")
            when (val res = useCases.stagePdfForStudio(doc, sessionDir)) {
                is OperationResult.Success -> {
                    if (doc.isLocked && !sessionAuth.isEpochActive(capturedEpoch)) {
                        runCatching { sessionDir.deleteRecursively() }
                        return@runBusy
                    }
                    val pages = res.value.mapIndexed { idx, file ->
                        com.bestscan.app.util.StudioPageState(
                            sourceFile = file,
                            sourcePageIndex = idx
                        )
                    }
                    val startErr = startStudioSessionDurable(
                        sessionDir = sessionDir,
                        pages = pages,
                        initialTitle = doc.name,
                        scanMode = doc.scanMode,
                        applyTimestamp = false,
                        editingExistingDocId = doc.id,
                        sourcePdfPath = doc.pdfPath,
                        sourcePageCount = doc.pageCount,
                        canRetake = false,
                        isLockedSource = doc.isLocked
                    )
                    if (startErr == OperationErrorKind.LOCKED_DRAFT_ACTIVE) {
                        onError(startErr)
                    }
                }
                is OperationResult.Failure -> {
                    runCatching { sessionDir.deleteRecursively() }
                    onError(res.kind)
                }
            }
        }
    }

    @Volatile
    internal var onBeforeStudioDraftCleanupForTest: (suspend () -> Unit)? = null

    fun completeStudioSession(
        shareAfterSave: Boolean,
        onSaved: (ScannedDocument, Boolean) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) {
        val session = _uiState.value.studioSession ?: return
        if (session.pages.isEmpty()) {
            setStudioError(OperationErrorKind.GENERIC, shareAfterSave)
            onError(OperationErrorKind.GENERIC)
            return
        }
        val editingDocId = session.editingExistingDocId
        if (editingDocId != null && rejectIfUnavailable(listOf(editingDocId), onError)) {
            detachUnavailableStudioSession()
            return
        }
        if (!studioSaveInFlight.compareAndSet(false, true)) {
            return
        }
        val capturedEpoch = sessionAuth.captureForegroundEpoch()
        _uiState.update { state ->
            state.copy(
                isStudioSaving = true,
                studioSession = state.studioSession?.copy(errorKind = null, isDraftPersistenceError = false)
            )
        }
        runBusy {
            try {
                val result: OperationResult<ScannedDocument> = if (editingDocId != null) {
                    val target = findDocumentById(editingDocId)
                        ?: repository.loadDocuments().find { it.id == editingDocId }
                    if (target == null) {
                        OperationResult.Failure(OperationErrorKind.GENERIC)
                    } else if (target.isLocked && !sessionAuth.isEpochActive(capturedEpoch)) {
                        OperationResult.Failure(OperationErrorKind.GENERIC)
                    } else {
                        useCases.saveStudioEditedDocument(
                            sourceDoc = target,
                            pages = session.pages,
                            newName = session.currentTitle,
                            expectedSourcePdfPath = session.sourcePdfPath,
                            expectedSourcePageCount = session.sourcePageCount,
                            studioSessionId = session.sessionId
                        )
                    }
                } else {
                    useCases.saveStudioNewDocument(
                        pages = session.pages,
                        title = session.currentTitle,
                        scanMode = session.scanMode,
                        applyTimestamp = session.applyTimestamp,
                        studioSessionId = session.sessionId
                    )
                }

                val docs = repository.loadDocuments()
                syncRepositorySecurityState(docs = docs)

                when (result) {
                    is OperationResult.Success -> {
                        onBeforeStudioDraftCleanupForTest?.invoke()
                        pendingRetakePageIndex = null
                        kotlinx.coroutines.withContext(Dispatchers.IO) {
                            draftPersistMutex.lock()
                            try {
                                latestDraftSnapshot.set(null)
                                lastCommittedDraft = null
                                studioDraftStore.clearActiveDraft(session.sessionDir)
                            } finally {
                                draftPersistMutex.unlock()
                            }
                        }
                        _uiState.update {
                            it.copy(
                                studioSession = null,
                                studioLockedHidden = false
                            )
                        }
                        val grantUnlock = editingDocId != null && sessionAuth.isEpochActive(capturedEpoch)
                        openActiveDocument(
                            result.value,
                            markSessionUnlocked = grantUnlock,
                            capturedEpoch = capturedEpoch
                        )
                        onSaved(result.value, shareAfterSave)
                    }
                    is OperationResult.Failure -> {
                        // Keep Studio draft & all user edits intact and surface visible error inside Studio
                        setStudioError(result.kind, retryShareAfterSave = shareAfterSave, isDraftPersistenceError = false)
                        onError(result.kind)
                    }
                }
            } finally {
                studioSaveInFlight.set(false)
                _uiState.update { it.copy(isStudioSaving = false) }
            }
        }
    }

    fun handleScanResult(
        pdfUri: Uri?,
        pdfPageCount: Int,
        pageImageUris: List<Uri>,
        onSuccess: (ScannedDocument, Int, Int) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        val retakeIdx = pendingRetakePageIndex
        val activeStudio = _uiState.value.studioSession
        if (retakeIdx != null && activeStudio != null) {
            pendingRetakePageIndex = null
            if (pageImageUris.isEmpty()) {
                setStudioError(OperationErrorKind.GENERIC)
                return@runBusy
            }
            when (val staged = useCases.stageUrisForStudio(pageImageUris, activeStudio.sessionDir, encryptFiles = activeStudio.isLockedSource)) {
                is OperationResult.Success -> {
                    val targetIdx = retakeIdx.coerceIn(0, (activeStudio.pages.size - 1).coerceAtLeast(0))
                    val oldPage = activeStudio.pages[targetIdx]
                    val replacementPages = staged.value.map { file ->
                        com.bestscan.app.util.StudioPageState(sourceFile = file, sourcePageIndex = null)
                    }
                    val updatedPages = buildList {
                        addAll(activeStudio.pages.subList(0, targetIdx))
                        addAll(replacementPages)
                        if (targetIdx + 1 < activeStudio.pages.size) {
                            addAll(activeStudio.pages.subList(targetIdx + 1, activeStudio.pages.size))
                        }
                    }
                    val nextSession = activeStudio.copy(
                        pages = updatedPages,
                        selectedPageIndex = targetIdx,
                        errorKind = null,
                        draftDurablyPersisted = true,
                        isDraftPersistenceError = false
                    )
                    val nextDraft = nextSession.toPersistedDraft()
                    val persisted = kotlinx.coroutines.withContext(Dispatchers.IO) {
                        draftPersistMutex.lock()
                        try {
                            val ok = studioDraftStore.saveManifest(nextDraft)
                            if (ok) {
                                latestDraftSnapshot.set(null)
                                lastCommittedDraft = nextDraft
                            }
                            ok
                        } finally {
                            draftPersistMutex.unlock()
                        }
                    }
                    if (!persisted) {
                        kotlinx.coroutines.withContext(Dispatchers.IO) {
                            staged.value.forEach { runCatching { it.delete() } }
                        }
                        setStudioError(OperationErrorKind.DRAFT_PERSIST_FAILED, isDraftPersistenceError = true)
                        return@runBusy
                    }
                    _uiState.update { it.copy(studioSession = nextSession) }
                    // Delete replaced page image only AFTER manifest succeeded and only if unreferenced
                    if (updatedPages.none { it.sourceFile.absolutePath == oldPage.sourceFile.absolutePath }) {
                        kotlinx.coroutines.withContext(Dispatchers.IO) {
                            draftPersistMutex.lock()
                            try {
                                runCatching { oldPage.sourceFile.delete() }
                                oldPage.signatureFilePath?.let { sig -> runCatching { File(sig).delete() } }
                            } finally {
                                draftPersistMutex.unlock()
                            }
                        }
                    }
                }
                is OperationResult.Failure -> {
                    // Keep the entire existing draft & edits intact on retake staging failure
                    setStudioError(staged.kind)
                }
            }
            return@runBusy
        }

        if ((pendingScanMode == ScanModeRequest.DOCUMENT || pendingScanMode == ScanModeRequest.TIMESTAMP) &&
            pageImageUris.isNotEmpty()
        ) {
            if (hasProtectedPausedOrPendingDraft()) {
                onError(OperationErrorKind.LOCKED_DRAFT_ACTIVE)
                return@runBusy
            }
            val sessionDir = studioDraftStore.createSessionDir("scan")
            when (val staged = useCases.stageUrisForStudio(pageImageUris, sessionDir)) {
                is OperationResult.Success -> {
                    val isTs = pendingScanMode == ScanModeRequest.TIMESTAMP
                    val pages = staged.value.map { file ->
                        com.bestscan.app.util.StudioPageState(sourceFile = file, sourcePageIndex = null)
                    }
                    val startErr = startStudioSessionDurable(
                        sessionDir = sessionDir,
                        pages = pages,
                        initialTitle = newStudioTitle("BestScan"),
                        scanMode = if (isTs) "Timestamp" else "PDF",
                        applyTimestamp = isTs,
                        editingExistingDocId = null,
                        canRetake = true,
                        isLockedSource = false
                    )
                    if (startErr == OperationErrorKind.LOCKED_DRAFT_ACTIVE) {
                        onError(startErr)
                    }
                    return@runBusy
                }
                is OperationResult.Failure -> {
                    runCatching { sessionDir.deleteRecursively() }
                    // Retain recoverable original PDF when page staging fails if pdfUri is available
                    if (pdfUri == null) {
                        onError(staged.kind)
                        return@runBusy
                    }
                }
            }
        }

        var succeededPages = pdfPageCount
        var failedPages = 0
        val result: OperationResult<ScannedDocument> = when (pendingScanMode) {
            ScanModeRequest.ID_CARD -> useCases.saveIdCard(pageImageUris)
            ScanModeRequest.TIMESTAMP -> {
                if (pdfUri != null) useCases.saveScannedDocument(pdfUri, pdfPageCount, "Timestamp", true)
                else OperationResult.Failure(OperationErrorKind.GENERIC)
            }
            ScanModeRequest.APPEND_TO_DOC -> {
                val target = findDocumentById(targetDocIdForAppend)
                    ?: repository.loadDocuments().find { it.id == targetDocIdForAppend }
                if (target != null && (isBlockedForRecovery(target.id) || repository.inconsistentProtectionDocIds.contains(target.id))) {
                    invalidateUnavailableGrants(listOf(target.id))
                    OperationResult.Failure(OperationErrorKind.PROTECTION_RECOVERY_REQUIRED)
                } else if (target != null && pageImageUris.isNotEmpty()) {
                    when (val batch = useCases.appendPages(target, pageImageUris)) {
                        is OperationResult.Success -> {
                            succeededPages = batch.value.succeededPages
                            failedPages = batch.value.failedPages
                            OperationResult.Success(batch.value.document)
                        }
                        is OperationResult.Failure -> batch
                    }
                } else {
                    OperationResult.Failure(OperationErrorKind.GENERIC)
                }
            }
            ScanModeRequest.DOCUMENT -> {
                if (pdfUri != null) useCases.saveScannedDocument(pdfUri, pdfPageCount, "PDF", false)
                else OperationResult.Failure(OperationErrorKind.GENERIC)
            }
        }
        val docs = repository.loadDocuments()
        syncRepositorySecurityState(docs = docs)
        when (result) {
            is OperationResult.Success -> {
                // Never auto-grant session unlock for locked docs returning from external camera activity
                openActiveDocument(result.value, markSessionUnlocked = false)
                onSuccess(result.value, succeededPages, failedPages)
            }
            is OperationResult.Failure -> onError(result.kind)
        }
    }

    fun handleImportedImages(
        uris: List<Uri>,
        onSuccess: (ScannedDocument, Int, Int) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        if (pendingImageImportMode == ImageImportMode.NEW_PDF && uris.isNotEmpty()) {
            val sessionDir = studioDraftStore.createSessionDir("img")
            when (val staged = useCases.stageUrisForStudio(uris, sessionDir)) {
                is OperationResult.Success -> {
                    val pages = staged.value.map { file ->
                        com.bestscan.app.util.StudioPageState(sourceFile = file, sourcePageIndex = null)
                    }
                    startStudioSessionDurable(
                        sessionDir = sessionDir,
                        pages = pages,
                        initialTitle = newStudioTitle("Images"),
                        scanMode = "IMG→PDF",
                        applyTimestamp = false,
                        editingExistingDocId = null,
                        canRetake = false,
                        isLockedSource = false
                    )
                    return@runBusy
                }
                is OperationResult.Failure -> {
                    runCatching { sessionDir.deleteRecursively() }
                    onError(staged.kind)
                    return@runBusy
                }
            }
        }

        var succeededPages = uris.size
        var failedPages = 0
        val result: OperationResult<ScannedDocument> = when (pendingImageImportMode) {
            ImageImportMode.COLLAGE -> useCases.createCollage(uris)
            ImageImportMode.APPEND_TO_DOC -> {
                val target = findDocumentById(targetDocIdForAppend)
                    ?: repository.loadDocuments().find { it.id == targetDocIdForAppend }
                if (target != null && (isBlockedForRecovery(target.id) || repository.inconsistentProtectionDocIds.contains(target.id))) {
                    invalidateUnavailableGrants(listOf(target.id))
                    OperationResult.Failure(OperationErrorKind.PROTECTION_RECOVERY_REQUIRED)
                } else if (target != null) {
                    when (val batch = useCases.appendPages(target, uris)) {
                        is OperationResult.Success -> {
                            succeededPages = batch.value.succeededPages
                            failedPages = batch.value.failedPages
                            OperationResult.Success(batch.value.document)
                        }
                        is OperationResult.Failure -> batch
                    }
                } else {
                    OperationResult.Failure(OperationErrorKind.GENERIC)
                }
            }
            ImageImportMode.NEW_PDF -> {
                when (val batch = useCases.importImages(uris)) {
                    is OperationResult.Success -> {
                        succeededPages = batch.value.succeededPages
                        failedPages = batch.value.failedPages
                        OperationResult.Success(batch.value.document)
                    }
                    is OperationResult.Failure -> batch
                }
            }
        }
        val docs = repository.loadDocuments()
        syncRepositorySecurityState(docs = docs)
        when (result) {
            is OperationResult.Success -> {
                openActiveDocument(result.value, markSessionUnlocked = false)
                onSuccess(result.value, succeededPages, failedPages)
            }
            is OperationResult.Failure -> onError(result.kind)
        }
    }

    fun handleImportedPdf(
        uri: Uri,
        displayName: String?,
        onSuccess: (ScannedDocument) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        val result = useCases.importPdf(uri, displayName)
        val docs = repository.loadDocuments()
        syncRepositorySecurityState(docs = docs)
        when (result) {
            is OperationResult.Success -> {
                openActiveDocument(result.value, markSessionUnlocked = false)
                onSuccess(result.value)
            }
            is OperationResult.Failure -> onError(result.kind)
        }
    }

    fun createFolder(name: String) {
        viewModelScope.launch {
            val folders = repository.createFolder(name)
            syncRepositorySecurityState(folders = folders)
        }
    }

    private fun handleMutationResult(
        result: RepositoryMutationResult,
        onError: (OperationErrorKind) -> Unit
    ): Boolean = when (result) {
        is RepositoryMutationResult.Success -> {
            syncRepositorySecurityState(docs = result.documents)
            true
        }
        is RepositoryMutationResult.Failure -> {
            syncRepositorySecurityState(docs = result.documents)
            if (result.isMetadataCorrupted) {
                _uiState.update { it.copy(metadataCorrupted = true) }
            }
            val kind = when {
                result.isMetadataCorrupted -> OperationErrorKind.METADATA_CORRUPTED
                result.isLowStorage -> OperationErrorKind.LOW_STORAGE
                else -> OperationErrorKind.GENERIC
            }
            onError(kind)
            false
        }
    }

    fun renameDocument(id: String, newName: String, onError: (OperationErrorKind) -> Unit = {}) {
        if (rejectIfUnavailable(listOf(id), onError)) return
        viewModelScope.launch {
            val result = repository.renameDocumentResult(id, newName)
            handleMutationResult(result, onError)
        }
    }

    fun updateTags(id: String, tags: List<String>, onError: (OperationErrorKind) -> Unit = {}) {
        if (rejectIfUnavailable(listOf(id), onError)) return
        viewModelScope.launch {
            val result = repository.updateDocumentTagsResult(id, tags)
            handleMutationResult(result, onError)
        }
    }

    fun updatePin(
        id: String,
        rawPin: String?,
        onDone: (Boolean) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(listOf(id), onError)) return
        val capturedEpoch = sessionAuth.captureForegroundEpoch()
        runBusy {
            when (val result = repository.updateDocumentPin(id, rawPin)) {
                is PinUpdateResult.Success -> {
                    if (result.pinRemoved) {
                        sessionAuth.revoke(id)
                    } else if (_uiState.value.activeDocumentId == id) {
                        // Only keep the currently open viewer unlocked if foreground session epoch is still active
                        sessionAuth.grant(id, capturedEpoch)
                    } else {
                        sessionAuth.revoke(id)
                    }
                    syncRepositorySecurityState(docs = result.documents)
                    onDone(result.pinRemoved)
                }
                is PinUpdateResult.Failure -> {
                    syncRepositorySecurityState(docs = result.documents)
                    if (result.storageCorrupted) {
                        _uiState.update { it.copy(metadataCorrupted = true) }
                    }
                    val kind = when {
                        repository.inconsistentProtectionDocIds.contains(id) -> OperationErrorKind.PROTECTION_RECOVERY_REQUIRED
                        result.errorKind == PinUpdateErrorKind.LOW_STORAGE -> OperationErrorKind.LOW_STORAGE
                        result.errorKind == PinUpdateErrorKind.STORAGE_CORRUPTED -> OperationErrorKind.METADATA_CORRUPTED
                        else -> OperationErrorKind.GENERIC
                    }
                    onError(kind)
                }
            }
        }
    }

    fun moveDocumentsToFolder(ids: Set<String>, folderId: String?, onError: (OperationErrorKind) -> Unit = {}) {
        if (rejectIfUnavailable(ids, onError)) return
        viewModelScope.launch {
            val result = repository.moveDocumentsToFolderResult(ids, folderId)
            handleMutationResult(result, onError)
        }
    }

    fun deleteDocuments(ids: Set<String>, onError: (OperationErrorKind) -> Unit = {}) {
        if (rejectIfUnavailable(ids, onError)) return
        viewModelScope.launch {
            val result = repository.deleteDocumentsResult(ids)
            if (handleMutationResult(result, onError)) {
                sessionAuth.revokeAll(ids)
                _uiState.update { state ->
                    val activeRemoved = state.activeDocumentId != null && ids.contains(state.activeDocumentId)
                    if (activeRemoved) savedStateHandle[KEY_ACTIVE_DOC_ID] = null
                    val ocrRemoved = state.quickOcrSourceDocId != null && ids.contains(state.quickOcrSourceDocId)
                    state.copy(
                        activeDocumentId = if (activeRemoved) null else state.activeDocumentId,
                        sessionUnlockedDocIds = sessionAuth.unlockedDocIds,
                        quickOcrResult = if (ocrRemoved) null else state.quickOcrResult,
                        quickOcrSourceDocId = if (ocrRemoved) null else state.quickOcrSourceDocId
                    )
                }
            }
        }
    }

    fun signDocument(
        doc: ScannedDocument,
        sigBitmap: Bitmap,
        pageIndex: Int,
        onSuccess: (ScannedDocument) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(listOf(doc.id), onError)) {
            if (!sigBitmap.isRecycled) sigBitmap.recycle()
            return
        }
        val capturedEpoch = sessionAuth.captureForegroundEpoch()
        runBusy {
            val res = useCases.signDocument(doc, sigBitmap, pageIndex)
            syncRepositorySecurityState(docs = repository.loadDocuments())
            when (res) {
                is OperationResult.Success -> {
                    openActiveDocument(res.value, markSessionUnlocked = true, capturedEpoch = capturedEpoch)
                    onSuccess(res.value)
                }
                is OperationResult.Failure -> onError(res.kind)
            }
        }
    }

    fun watermarkDocument(
        doc: ScannedDocument,
        text: String,
        onSuccess: (ScannedDocument) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(listOf(doc.id), onError)) return
        val capturedEpoch = sessionAuth.captureForegroundEpoch()
        runBusy {
            val res = useCases.watermarkDocument(doc, text)
            syncRepositorySecurityState(docs = repository.loadDocuments())
            when (res) {
                is OperationResult.Success -> {
                    openActiveDocument(res.value, markSessionUnlocked = true, capturedEpoch = capturedEpoch)
                    onSuccess(res.value)
                }
                is OperationResult.Failure -> onError(res.kind)
            }
        }
    }

    fun editPages(
        doc: ScannedDocument,
        indices: List<Int>,
        asNewCopy: Boolean,
        onSuccess: (ScannedDocument) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(listOf(doc.id), onError)) return
        val capturedEpoch = sessionAuth.captureForegroundEpoch()
        runBusy {
            val res = useCases.editPages(doc, indices, asNewCopy)
            syncRepositorySecurityState(docs = repository.loadDocuments())
            when (res) {
                is OperationResult.Success -> {
                    openActiveDocument(res.value, markSessionUnlocked = true, capturedEpoch = capturedEpoch)
                    onSuccess(res.value)
                }
                is OperationResult.Failure -> onError(res.kind)
            }
        }
    }

    fun mergeDocuments(
        docsToMerge: List<ScannedDocument>,
        mergedName: String,
        onSuccess: (ScannedDocument) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(docsToMerge.map { it.id }, onError)) return
        val capturedEpoch = sessionAuth.captureForegroundEpoch()
        runBusy {
            val res = useCases.mergeDocuments(docsToMerge, mergedName)
            syncRepositorySecurityState(docs = repository.loadDocuments())
            when (res) {
                is OperationResult.Success -> {
                    openActiveDocument(res.value, markSessionUnlocked = true, capturedEpoch = capturedEpoch)
                    onSuccess(res.value)
                }
                is OperationResult.Failure -> onError(res.kind)
            }
        }
    }

    fun extractOcr(
        doc: ScannedDocument,
        emptyFallback: String,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(listOf(doc.id), onError)) return
        val capturedEpoch = sessionAuth.captureForegroundEpoch()
        runBusy {
            when (val res = useCases.extractOcrText(doc, _uiState.value.language)) {
                is OperationResult.Success -> {
                    // Bind OCR result display strictly to active foreground session epoch
                    if (!isBlockedForRecovery(doc.id) && (!doc.isLocked || sessionAuth.isEpochActive(capturedEpoch))) {
                        _uiState.update {
                            it.copy(
                                quickOcrResult = res.value.ifBlank { emptyFallback },
                                quickOcrSourceDocId = doc.id
                            )
                        }
                    }
                }
                is OperationResult.Failure -> onError(res.kind)
            }
        }
    }

    fun exportWord(
        doc: ScannedDocument,
        emptyFallback: String,
        mode: com.bestscan.app.util.WordExportMode = com.bestscan.app.util.WordExportMode.PRESERVE_LAYOUT_WITH_IMAGE,
        onReady: (File) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(listOf(doc.id), onError)) return
        runBusy {
            when (val res = useCases.exportWordFile(doc, _uiState.value.language, emptyFallback, mode)) {
                is OperationResult.Success -> onReady(res.value)
                is OperationResult.Failure -> onError(res.kind)
            }
        }
    }

    fun exportExcel(
        doc: ScannedDocument,
        onReady: (File) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(listOf(doc.id), onError)) return
        runBusy {
            when (val res = useCases.exportExcelFile(doc, _uiState.value.language)) {
                is OperationResult.Success -> onReady(res.value)
                is OperationResult.Failure -> onError(res.kind)
            }
        }
    }

    fun exportGallery(
        doc: ScannedDocument,
        onSuccess: (PageBatchOutcome) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(listOf(doc.id), onError)) return
        runBusy {
            when (val res = useCases.exportGalleryImages(doc)) {
                is OperationResult.Success -> onSuccess(res.value)
                is OperationResult.Failure -> onError(res.kind)
            }
        }
    }

    /**
     * Generates private cached Long Image(s) strictly for sharing (`saveToGallery = false`).
     */
    fun createLongImagesForShare(
        doc: ScannedDocument,
        onReady: (List<File>) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(listOf(doc.id), onError)) return
        runBusy {
            when (val res = useCases.createLongImagesForShare(doc)) {
                is OperationResult.Success -> onReady(res.value)
                is OperationResult.Failure -> onError(res.kind)
            }
        }
    }

    /**
     * Explicitly saves Long Image(s) to the public Gallery.
     */
    fun saveLongImagesToGallery(
        doc: ScannedDocument,
        onSuccess: (PageBatchOutcome) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(listOf(doc.id), onError)) return
        runBusy {
            when (val res = useCases.saveLongImagesToGallery(doc)) {
                is OperationResult.Success -> onSuccess(res.value)
                is OperationResult.Failure -> onError(res.kind)
            }
        }
    }

    fun exportDownloads(
        doc: ScannedDocument,
        onSuccess: () -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(listOf(doc.id), onError)) return
        runBusy {
            when (val res = useCases.exportToDownloads(doc)) {
                is OperationResult.Success -> onSuccess()
                is OperationResult.Failure -> onError(res.kind)
            }
        }
    }
}
