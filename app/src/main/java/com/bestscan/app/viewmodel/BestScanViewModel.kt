package com.bestscan.app.viewmodel

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.bestscan.app.data.DocumentRepository
import com.bestscan.app.data.PinUpdateResult
import com.bestscan.app.data.PreferencesManager
import com.bestscan.app.domain.DocumentUseCases
import com.bestscan.app.domain.OperationErrorKind
import com.bestscan.app.domain.OperationResult
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.AppThemeMode
import com.bestscan.app.model.DocumentFolder
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.DocumentCrypto
import com.bestscan.app.util.PdfTools
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File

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
    LONG_IMAGE,
    DOWNLOADS_PDF
}

data class BestScanUiState(
    val documents: List<ScannedDocument> = emptyList(),
    val folders: List<DocumentFolder> = emptyList(),
    val selectedTab: Int = 0,
    val activeDocumentId: String? = null,
    val sessionUnlockedDocIds: Set<String> = emptySet(),
    val libraryLoaded: Boolean = false,
    val isBusy: Boolean = false,
    val language: AppLanguage = AppLanguage.AR,
    val themeMode: AppThemeMode = AppThemeMode.DARK,
    val metadataCorrupted: Boolean = false
) {
    val activeDocument: ScannedDocument?
        get() = activeDocumentId?.let { id -> documents.find { it.id == id } }
}

/**
 * ViewModel holding BestScan UI state and persisting in-flight scan/import/viewer context
 * in SavedStateHandle so screen rotation and OS process death never lose user workflow state.
 * Session unlock grants ([BestScanUiState.sessionUnlockedDocIds]) are strictly in-memory so
 * process death and returning from background always re-require the PIN for locked documents.
 */
class BestScanViewModel(
    application: Application,
    private val savedStateHandle: SavedStateHandle
) : AndroidViewModel(application) {

    companion object {
        private const val KEY_SELECTED_TAB = "selected_tab"
        private const val KEY_ACTIVE_DOC_ID = "active_doc_id"
        private const val KEY_SCAN_MODE = "pending_scan_mode"
        private const val KEY_IMAGE_MODE = "pending_image_mode"
        private const val KEY_APPEND_TARGET_ID = "append_target_doc_id"
        private const val KEY_STORAGE_ACTION = "pending_storage_action"
        private const val KEY_STORAGE_DOC_ID = "pending_storage_doc_id"
    }

    private val prefs = PreferencesManager(application)
    val repository = DocumentRepository(application)
    val useCases = DocumentUseCases(application, repository)

    private val _uiState = MutableStateFlow(
        BestScanUiState(
            selectedTab = savedStateHandle.get<Int>(KEY_SELECTED_TAB) ?: 0,
            activeDocumentId = savedStateHandle.get<String>(KEY_ACTIVE_DOC_ID),
            language = prefs.getLanguage(),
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
            DocumentCrypto.wipeDecryptedCache(getApplication())
            PdfTools.cleanupShareCache(getApplication())
        }
        refreshLibrary()
    }

    fun refreshLibrary() {
        viewModelScope.launch {
            val docs = repository.loadDocuments()
            val folders = repository.loadFolders()
            _uiState.update {
                it.copy(
                    documents = docs,
                    folders = folders,
                    libraryLoaded = true,
                    metadataCorrupted = repository.hasCorruptedMetadata
                )
            }
        }
    }

    fun selectTab(tab: Int) {
        savedStateHandle[KEY_SELECTED_TAB] = tab
        _uiState.update { it.copy(selectedTab = tab) }
    }

    fun markUnlockedForSession(docId: String) {
        _uiState.update { it.copy(sessionUnlockedDocIds = it.sessionUnlockedDocIds + docId) }
    }

    fun revokeSessionUnlock(docId: String) {
        _uiState.update { it.copy(sessionUnlockedDocIds = it.sessionUnlockedDocIds - docId) }
    }

    fun clearSessionUnlocks() {
        _uiState.update { it.copy(sessionUnlockedDocIds = emptySet()) }
    }

    fun openActiveDocument(doc: ScannedDocument?, markSessionUnlocked: Boolean = false) {
        savedStateHandle[KEY_ACTIVE_DOC_ID] = doc?.id
        _uiState.update { state ->
            val updatedUnlocked = if (doc != null && markSessionUnlocked) {
                state.sessionUnlockedDocIds + doc.id
            } else {
                state.sessionUnlockedDocIds
            }
            state.copy(
                activeDocumentId = doc?.id,
                sessionUnlockedDocIds = updatedUnlocked
            )
        }
    }

    fun setLanguage(language: AppLanguage) {
        prefs.setLanguage(language)
        _uiState.update { it.copy(language = language) }
    }

    fun cycleLanguage() {
        val list = AppLanguage.entries
        val next = list[(list.indexOf(_uiState.value.language) + 1) % list.size]
        setLanguage(next)
    }

    fun setThemeMode(mode: AppThemeMode) {
        prefs.setThemeMode(mode)
        _uiState.update { it.copy(themeMode = mode) }
    }

    fun findDocumentById(id: String?): ScannedDocument? =
        id?.let { target -> _uiState.value.documents.find { it.id == target } }

    private fun runBusy(block: suspend () -> Unit) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            try {
                block()
            } finally {
                _uiState.update { it.copy(isBusy = false, metadataCorrupted = repository.hasCorruptedMetadata) }
            }
        }
    }

    fun handleScanResult(
        pdfUri: Uri?,
        pdfPageCount: Int,
        pageImageUris: List<Uri>,
        onSuccess: (ScannedDocument) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        val result: OperationResult<ScannedDocument> = when (pendingScanMode) {
            ScanModeRequest.ID_CARD -> useCases.saveIdCard(pageImageUris)
            ScanModeRequest.TIMESTAMP -> {
                if (pdfUri != null) useCases.saveScannedDocument(pdfUri, pdfPageCount, "Timestamp", true)
                else OperationResult.Failure(OperationErrorKind.GENERIC)
            }
            ScanModeRequest.APPEND_TO_DOC -> {
                val target = findDocumentById(targetDocIdForAppend)
                    ?: repository.loadDocuments().find { it.id == targetDocIdForAppend }
                if (target != null && pageImageUris.isNotEmpty()) useCases.appendPages(target, pageImageUris)
                else OperationResult.Failure(OperationErrorKind.GENERIC)
            }
            ScanModeRequest.DOCUMENT -> {
                if (pdfUri != null) useCases.saveScannedDocument(pdfUri, pdfPageCount, "PDF", false)
                else OperationResult.Failure(OperationErrorKind.GENERIC)
            }
        }
        val docs = repository.loadDocuments()
        _uiState.update { it.copy(documents = docs) }
        when (result) {
            is OperationResult.Success -> {
                openActiveDocument(result.value)
                onSuccess(result.value)
            }
            is OperationResult.Failure -> onError(result.kind)
        }
    }

    fun handleImportedImages(
        uris: List<Uri>,
        onSuccess: (ScannedDocument) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        val result = when (pendingImageImportMode) {
            ImageImportMode.COLLAGE -> useCases.createCollage(uris)
            ImageImportMode.APPEND_TO_DOC -> {
                val target = findDocumentById(targetDocIdForAppend)
                    ?: repository.loadDocuments().find { it.id == targetDocIdForAppend }
                if (target != null) useCases.appendPages(target, uris)
                else OperationResult.Failure(OperationErrorKind.GENERIC)
            }
            ImageImportMode.NEW_PDF -> useCases.importImages(uris)
        }
        val docs = repository.loadDocuments()
        _uiState.update { it.copy(documents = docs) }
        when (result) {
            is OperationResult.Success -> {
                openActiveDocument(result.value)
                onSuccess(result.value)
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
        _uiState.update { it.copy(documents = docs) }
        when (result) {
            is OperationResult.Success -> {
                openActiveDocument(result.value)
                onSuccess(result.value)
            }
            is OperationResult.Failure -> onError(result.kind)
        }
    }

    fun createFolder(name: String) {
        viewModelScope.launch {
            val folders = repository.createFolder(name)
            _uiState.update { it.copy(folders = folders, metadataCorrupted = repository.hasCorruptedMetadata) }
        }
    }

    fun renameDocument(id: String, newName: String) {
        viewModelScope.launch {
            val docs = repository.renameDocument(id, newName)
            _uiState.update { it.copy(documents = docs) }
        }
    }

    fun updateTags(id: String, tags: List<String>) {
        viewModelScope.launch {
            val docs = repository.updateDocumentTags(id, tags)
            _uiState.update { it.copy(documents = docs) }
        }
    }

    fun updatePin(
        id: String,
        rawPin: String?,
        onDone: (Boolean) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        when (val result = repository.updateDocumentPin(id, rawPin)) {
            is PinUpdateResult.Success -> {
                _uiState.update { state ->
                    val updatedUnlocked = when {
                        result.pinRemoved -> state.sessionUnlockedDocIds - id
                        state.activeDocumentId == id -> state.sessionUnlockedDocIds + id
                        else -> state.sessionUnlockedDocIds - id
                    }
                    state.copy(
                        documents = result.documents,
                        sessionUnlockedDocIds = updatedUnlocked
                    )
                }
                onDone(result.pinRemoved)
            }
            is PinUpdateResult.Failure -> {
                _uiState.update {
                    it.copy(
                        documents = result.documents,
                        metadataCorrupted = it.metadataCorrupted || result.storageCorrupted
                    )
                }
                val kind = if (result.storageCorrupted) {
                    OperationErrorKind.METADATA_CORRUPTED
                } else {
                    OperationErrorKind.GENERIC
                }
                onError(kind)
            }
        }
    }

    fun moveDocumentsToFolder(ids: Set<String>, folderId: String?) {
        viewModelScope.launch {
            val docs = repository.moveDocumentsToFolder(ids, folderId)
            _uiState.update { it.copy(documents = docs) }
        }
    }

    fun deleteDocuments(ids: Set<String>) {
        viewModelScope.launch {
            val docs = repository.deleteDocuments(ids)
            _uiState.update { state ->
                val activeRemoved = state.activeDocumentId != null && ids.contains(state.activeDocumentId)
                if (activeRemoved) savedStateHandle[KEY_ACTIVE_DOC_ID] = null
                state.copy(
                    documents = docs,
                    activeDocumentId = if (activeRemoved) null else state.activeDocumentId,
                    sessionUnlockedDocIds = state.sessionUnlockedDocIds - ids
                )
            }
        }
    }

    fun signDocument(
        doc: ScannedDocument,
        sigBitmap: Bitmap,
        pageIndex: Int,
        onSuccess: (ScannedDocument) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        val res = useCases.signDocument(doc, sigBitmap, pageIndex)
        _uiState.update { it.copy(documents = repository.loadDocuments()) }
        when (res) {
            is OperationResult.Success -> {
                openActiveDocument(res.value, markSessionUnlocked = true)
                onSuccess(res.value)
            }
            is OperationResult.Failure -> onError(res.kind)
        }
    }

    fun watermarkDocument(
        doc: ScannedDocument,
        text: String,
        onSuccess: (ScannedDocument) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        val res = useCases.watermarkDocument(doc, text)
        _uiState.update { it.copy(documents = repository.loadDocuments()) }
        when (res) {
            is OperationResult.Success -> {
                openActiveDocument(res.value, markSessionUnlocked = true)
                onSuccess(res.value)
            }
            is OperationResult.Failure -> onError(res.kind)
        }
    }

    fun editPages(
        doc: ScannedDocument,
        indices: List<Int>,
        asNewCopy: Boolean,
        onSuccess: (ScannedDocument) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        val res = useCases.editPages(doc, indices, asNewCopy)
        _uiState.update { it.copy(documents = repository.loadDocuments()) }
        when (res) {
            is OperationResult.Success -> {
                openActiveDocument(res.value, markSessionUnlocked = true)
                onSuccess(res.value)
            }
            is OperationResult.Failure -> onError(res.kind)
        }
    }

    fun mergeDocuments(
        docsToMerge: List<ScannedDocument>,
        mergedName: String,
        onSuccess: (ScannedDocument) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        val res = useCases.mergeDocuments(docsToMerge, mergedName)
        _uiState.update { it.copy(documents = repository.loadDocuments()) }
        when (res) {
            is OperationResult.Success -> {
                openActiveDocument(res.value, markSessionUnlocked = true)
                onSuccess(res.value)
            }
            is OperationResult.Failure -> onError(res.kind)
        }
    }

    fun extractOcr(
        doc: ScannedDocument,
        onSuccess: (String) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        when (val res = useCases.extractOcrText(doc, _uiState.value.language)) {
            is OperationResult.Success -> onSuccess(res.value)
            is OperationResult.Failure -> onError(res.kind)
        }
    }

    fun exportWord(
        doc: ScannedDocument,
        emptyFallback: String,
        onReady: (File) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        when (val res = useCases.exportWordFile(doc, _uiState.value.language, emptyFallback)) {
            is OperationResult.Success -> onReady(res.value)
            is OperationResult.Failure -> onError(res.kind)
        }
    }

    fun exportExcel(
        doc: ScannedDocument,
        onReady: (File) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        when (val res = useCases.exportExcelFile(doc, _uiState.value.language)) {
            is OperationResult.Success -> onReady(res.value)
            is OperationResult.Failure -> onError(res.kind)
        }
    }

    fun exportGallery(
        doc: ScannedDocument,
        onSuccess: (Int) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        when (val res = useCases.exportGalleryImages(doc)) {
            is OperationResult.Success -> onSuccess(res.value)
            is OperationResult.Failure -> onError(res.kind)
        }
    }

    fun exportLongImages(
        doc: ScannedDocument,
        onReady: (List<File>) -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        when (val res = useCases.exportLongImages(doc)) {
            is OperationResult.Success -> onReady(res.value)
            is OperationResult.Failure -> onError(res.kind)
        }
    }

    fun exportDownloads(
        doc: ScannedDocument,
        onSuccess: () -> Unit,
        onError: (OperationErrorKind) -> Unit
    ) = runBusy {
        when (val res = useCases.exportToDownloads(doc)) {
            is OperationResult.Success -> onSuccess()
            is OperationResult.Failure -> onError(res.kind)
        }
    }
}
