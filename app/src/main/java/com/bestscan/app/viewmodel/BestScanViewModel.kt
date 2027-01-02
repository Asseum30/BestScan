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
    val pageFiles: List<File>,
    val initialTitle: String,
    val scanMode: String,
    val applyTimestamp: Boolean,
    val editingExistingDocId: String? = null,
    val canRetake: Boolean = false
)

data class BestScanUiState(
    val documents: List<ScannedDocument> = emptyList(),
    val folders: List<DocumentFolder> = emptyList(),
    val selectedTab: Int = 0,
    val activeDocumentId: String? = null,
    val sessionUnlockedDocIds: Set<String> = emptySet(),
    val sessionEpoch: Long = 1L,
    val libraryLoaded: Boolean = false,
    val isBusy: Boolean = false,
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
    // Strictly in-memory active Studio Editor session (temp files live in cacheDir/studio_tmp)
    val studioSession: StudioSession? = null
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
    private val prefs: PreferencesManager = PreferencesManager(application)
) : AndroidViewModel(application) {

    constructor(
        application: Application,
        savedStateHandle: SavedStateHandle
    ) : this(application, savedStateHandle, DocumentRepository(application), PreferencesManager(application))

    companion object {
        private const val KEY_SELECTED_TAB = "selected_tab"
        private const val KEY_ACTIVE_DOC_ID = "active_doc_id"
        private const val KEY_SCAN_MODE = "pending_scan_mode"
        private const val KEY_IMAGE_MODE = "pending_image_mode"
        private const val KEY_APPEND_TARGET_ID = "append_target_doc_id"
        private const val KEY_STORAGE_ACTION = "pending_storage_action"
        private const val KEY_STORAGE_DOC_ID = "pending_storage_doc_id"
    }

    val useCases = DocumentUseCases(application, repository)

    private val sessionAuth = SessionAuthorizationTracker(initiallyForeground = true)
    private val activeBusyCount = AtomicInteger(0)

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
        var orphanStudioDir: File? = null
        _uiState.update { state ->
            val clearActive = state.activeDocumentId != null && inconsistentIds.contains(state.activeDocumentId)
            if (clearActive) {
                savedStateHandle[KEY_ACTIVE_DOC_ID] = null
            }
            val clearOcr = state.quickOcrSourceDocId != null && inconsistentIds.contains(state.quickOcrSourceDocId)
            val clearStudio = state.studioSession?.editingExistingDocId != null &&
                inconsistentIds.contains(state.studioSession.editingExistingDocId)
            if (clearStudio) {
                orphanStudioDir = state.studioSession?.sessionDir
            }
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
                studioSession = if (clearStudio) null else state.studioSession
            )
        }
        orphanStudioDir?.let { dir ->
            viewModelScope.launch(Dispatchers.IO) { runCatching { dir.deleteRecursively() } }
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

    private fun startStudioSession(
        sessionDir: File,
        pageFiles: List<File>,
        initialTitle: String,
        scanMode: String,
        applyTimestamp: Boolean,
        editingExistingDocId: String? = null,
        canRetake: Boolean = false
    ) {
        val previous = _uiState.value.studioSession
        if (previous != null && previous.sessionDir != sessionDir) {
            viewModelScope.launch(Dispatchers.IO) { runCatching { previous.sessionDir.deleteRecursively() } }
        }
        _uiState.update {
            it.copy(
                studioSession = StudioSession(
                    sessionId = java.util.UUID.randomUUID().toString(),
                    sessionDir = sessionDir,
                    pageFiles = pageFiles,
                    initialTitle = initialTitle,
                    scanMode = scanMode,
                    applyTimestamp = applyTimestamp,
                    editingExistingDocId = editingExistingDocId,
                    canRetake = canRetake
                )
            )
        }
    }

    fun cancelStudioSession() {
        val current = _uiState.value.studioSession ?: return
        _uiState.update { it.copy(studioSession = null) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { current.sessionDir.deleteRecursively() }
        }
    }

    fun openDocumentInStudio(
        doc: ScannedDocument,
        onError: (OperationErrorKind) -> Unit
    ) {
        if (rejectIfUnavailable(listOf(doc.id), onError)) return
        val capturedEpoch = sessionAuth.captureForegroundEpoch()
        runBusy {
            val sessionDir = File(
                com.bestscan.app.util.ImageEditorUtils.studioCacheRoot(getApplication()),
                "doc_${java.util.UUID.randomUUID().toString().take(8)}"
            )
            when (val res = useCases.stagePdfForStudio(doc, sessionDir)) {
                is OperationResult.Success -> {
                    if (doc.isLocked && !sessionAuth.isEpochActive(capturedEpoch)) {
                        runCatching { sessionDir.deleteRecursively() }
                        return@runBusy
                    }
                    startStudioSession(
                        sessionDir = sessionDir,
                        pageFiles = res.value,
                        initialTitle = doc.name,
                        scanMode = doc.scanMode,
                        applyTimestamp = false,
                        editingExistingDocId = doc.id,
                        canRetake = false
                    )
                }
                is OperationResult.Failure -> {
                    runCatching { sessionDir.deleteRecursively() }
                    onError(res.kind)
                }
            }
        }
    }

    fun completeStudioSession(
        pages: List<com.bestscan.app.util.StudioPageState>,
        title: String,
        shareAfterSave: Boolean,
        onSaved: (ScannedDocument, Boolean) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) {
        val session = _uiState.value.studioSession ?: return
        val editingDocId = session.editingExistingDocId
        if (editingDocId != null && rejectIfUnavailable(listOf(editingDocId), onError)) {
            cancelStudioSession()
            return
        }
        val capturedEpoch = sessionAuth.captureForegroundEpoch()
        runBusy {
            val result: OperationResult<ScannedDocument> = if (editingDocId != null) {
                val target = findDocumentById(editingDocId)
                    ?: repository.loadDocuments().find { it.id == editingDocId }
                if (target == null) {
                    OperationResult.Failure(OperationErrorKind.GENERIC)
                } else {
                    useCases.saveStudioEditedDocument(target, pages, title)
                }
            } else {
                useCases.saveStudioNewDocument(
                    pages = pages,
                    title = title,
                    scanMode = session.scanMode,
                    applyTimestamp = session.applyTimestamp
                )
            }

            val docs = repository.loadDocuments()
            syncRepositorySecurityState(docs = docs)

            when (result) {
                is OperationResult.Success -> {
                    _uiState.update { it.copy(studioSession = null) }
                    runCatching { session.sessionDir.deleteRecursively() }
                    val grantUnlock = editingDocId != null && sessionAuth.isEpochActive(capturedEpoch)
                    openActiveDocument(
                        result.value,
                        markSessionUnlocked = grantUnlock,
                        capturedEpoch = capturedEpoch
                    )
                    onSaved(result.value, shareAfterSave)
                }
                is OperationResult.Failure -> onError(result.kind)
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
        if ((pendingScanMode == ScanModeRequest.DOCUMENT || pendingScanMode == ScanModeRequest.TIMESTAMP) &&
            pageImageUris.isNotEmpty()
        ) {
            val sessionDir = File(
                com.bestscan.app.util.ImageEditorUtils.studioCacheRoot(getApplication()),
                "scan_${java.util.UUID.randomUUID().toString().take(8)}"
            )
            when (val staged = useCases.stageUrisForStudio(pageImageUris, sessionDir)) {
                is OperationResult.Success -> {
                    val isTs = pendingScanMode == ScanModeRequest.TIMESTAMP
                    startStudioSession(
                        sessionDir = sessionDir,
                        pageFiles = staged.value,
                        initialTitle = newStudioTitle("BestScan"),
                        scanMode = if (isTs) "Timestamp" else "PDF",
                        applyTimestamp = isTs,
                        editingExistingDocId = null,
                        canRetake = true
                    )
                    return@runBusy
                }
                is OperationResult.Failure -> {
                    runCatching { sessionDir.deleteRecursively() }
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
            val sessionDir = File(
                com.bestscan.app.util.ImageEditorUtils.studioCacheRoot(getApplication()),
                "img_${java.util.UUID.randomUUID().toString().take(8)}"
            )
            when (val staged = useCases.stageUrisForStudio(uris, sessionDir)) {
                is OperationResult.Success -> {
                    startStudioSession(
                        sessionDir = sessionDir,
                        pageFiles = staged.value,
                        initialTitle = newStudioTitle("Images"),
                        scanMode = "IMG→PDF",
                        applyTimestamp = false,
                        editingExistingDocId = null,
                        canRetake = false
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
