package com.bestscan.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import com.bestscan.app.domain.OperationErrorKind
import com.bestscan.app.i18n.LocalAppStrings
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.ui.screens.DocumentPickerDialog
import com.bestscan.app.ui.screens.FilesTab
import com.bestscan.app.ui.screens.HomeTab
import com.bestscan.app.ui.screens.MeTab
import com.bestscan.app.ui.screens.PageEditorDialog
import com.bestscan.app.ui.screens.PdfViewerScreen
import com.bestscan.app.ui.screens.PinDialog
import com.bestscan.app.ui.screens.PostScanEditorScreen
import com.bestscan.app.ui.screens.QrResultDialog
import com.bestscan.app.ui.screens.SignatureDialog
import com.bestscan.app.ui.screens.SmartShareBottomSheet
import com.bestscan.app.ui.screens.ToolAction
import com.bestscan.app.ui.screens.ToolsTab
import com.bestscan.app.ui.screens.WatermarkDialog
import com.bestscan.app.ui.screens.WordExportModeDialog
import com.bestscan.app.ui.theme.BestScanTheme
import com.bestscan.app.util.ClipboardHelper
import com.bestscan.app.util.DocumentActionDecision
import com.bestscan.app.util.LockPolicy
import com.bestscan.app.util.PdfTools
import com.bestscan.app.util.PendingLockChallenge
import com.bestscan.app.util.WordExportMode
import com.bestscan.app.viewmodel.BestScanViewModel
import com.bestscan.app.viewmodel.ImageImportMode
import com.bestscan.app.viewmodel.PendingStorageAction
import com.bestscan.app.viewmodel.ScanModeRequest
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_JPEG
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_PDF
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : ComponentActivity() {

    internal var hostViewModel: BestScanViewModel? = null
        private set

    companion object {
        @Volatile
        internal var testViewModelFactoryOverride: androidx.lifecycle.ViewModelProvider.Factory? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        PDFBoxResourceLoader.init(applicationContext)

        setContent {
            val vm: BestScanViewModel = viewModel(factory = testViewModelFactoryOverride)
            hostViewModel = vm
            val state by vm.uiState.collectAsState()

            BestScanTheme(language = state.language, themeMode = state.themeMode) {
                BestScanAppHost(activity = this, vm = vm)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        hostViewModel?.refreshLanguageFromSystem(newConfig)
    }
}

@Composable
internal fun BestScanAppHost(
    activity: ComponentActivity,
    vm: BestScanViewModel
) {
    val s = LocalAppStrings.current
    val state by vm.uiState.collectAsState()
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    // Non-sensitive dialog IDs saved across rotation; locked targets always re-check session authorization.
    // Sensitive OCR text is kept strictly in memory in BestScanViewModel (never rememberSaveable).
    var shareSheetDocId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingToolName by rememberSaveable { mutableStateOf<String?>(null) }
    var docForWatermarkId by rememberSaveable { mutableStateOf<String?>(null) }
    var docForSignatureId by rememberSaveable { mutableStateOf<String?>(null) }
    var docForPageEditorId by rememberSaveable { mutableStateOf<String?>(null) }
    var docForWordExportId by rememberSaveable { mutableStateOf<String?>(null) }
    var docForPinSetupId by rememberSaveable { mutableStateOf<String?>(null) }
    var qrResultValue by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingLockChallenge by remember { mutableStateOf<PendingLockChallenge?>(null) }
    var isInForeground by remember {
        mutableStateOf(activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }

    // Clear in-memory session unlock grants and bump session epoch whenever app enters background (not on rotation).
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    isInForeground = true
                    vm.onAppForeground()
                    vm.refreshLanguageFromSystem()
                }
                Lifecycle.Event.ON_STOP -> {
                    isInForeground = false
                    if (!activity.isChangingConfigurations) {
                        pendingLockChallenge = null
                        docForPinSetupId = null
                    }
                    vm.onAppBackground(isChangingConfigurations = activity.isChangingConfigurations)
                }
                else -> Unit
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }

    fun errorMessageFor(kind: OperationErrorKind): String = when (kind) {
        OperationErrorKind.CORRUPT_OR_ENCRYPTED_PDF -> s.errorCorruptPdf
        OperationErrorKind.NO_APP_TO_HANDLE -> s.errorNoApp
        OperationErrorKind.METADATA_CORRUPTED -> s.errorMetadataCorrupted
        OperationErrorKind.LOW_STORAGE -> s.errorLowStorage
        OperationErrorKind.CRYPTO_UNAVAILABLE -> s.errorCryptoUnavailable
        OperationErrorKind.PROTECTION_RECOVERY_REQUIRED -> s.errorProtectionRecoveryRequired
        OperationErrorKind.DRAFT_PERSIST_FAILED -> s.errorDraftPersistFailed
        OperationErrorKind.LOCKED_DRAFT_ACTIVE -> s.errorLockedDraftActive
        OperationErrorKind.GENERIC -> s.errorGeneric
    }

    fun showError(kind: OperationErrorKind) {
        val msg = errorMessageFor(kind)
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(msg)
        }
    }

    fun showBatchSaveFeedback(succeeded: Int, failed: Int, allSucceededMessage: String) {
        val msg = if (failed > 0) {
            String.format(Locale.getDefault(), s.partialPagesNotice, succeeded, failed)
        } else {
            allSucceededMessage
        }
        scope.launch { snackbarHostState.showSnackbar(msg) }
    }

    LaunchedEffect(state.metadataCorrupted) {
        if (state.metadataCorrupted) {
            snackbarHostState.showSnackbar(s.errorMetadataCorrupted)
        }
    }

    // Surface inconsistent lock/encryption protection state with a Retry recovery action
    LaunchedEffect(state.inconsistentProtectionDocIds) {
        if (state.inconsistentProtectionDocIds.isNotEmpty()) {
            val res = snackbarHostState.showSnackbar(
                message = s.errorProtectionRecoveryRequired,
                actionLabel = s.retry,
                duration = SnackbarDuration.Long
            )
            if (res == SnackbarResult.ActionPerformed) {
                vm.retryEncryptionMigration { allRecovered ->
                    if (allRecovered) {
                        scope.launch { snackbarHostState.showSnackbar(s.savedSuccess) }
                    }
                }
            }
        }
    }

    // Surface legacy encryption migration failures or pending PIN transaction recovery with a Retry action
    LaunchedEffect(state.pendingSecurityRecoveryCount) {
        if (state.pendingSecurityRecoveryCount > 0 && state.inconsistentProtectionDocIds.isEmpty()) {
            val res = snackbarHostState.showSnackbar(
                message = String.format(
                    Locale.getDefault(),
                    s.errorMigrationFailed,
                    state.pendingSecurityRecoveryCount
                ),
                actionLabel = s.retry,
                duration = SnackbarDuration.Long
            )
            if (res == SnackbarResult.ActionPerformed) {
                vm.retryEncryptionMigration { allRecovered ->
                    if (allRecovered) {
                        scope.launch { snackbarHostState.showSnackbar(s.savedSuccess) }
                    }
                }
            }
        }
    }

    fun requireAllUnlocked(
        targetDocs: List<ScannedDocument>,
        onDismissed: () -> Unit = {},
        onAuthorized: () -> Unit
    ) {
        when (val decision = LockPolicy.evaluateAction(targetDocs, state.inconsistentProtectionDocIds)) {
            is DocumentActionDecision.BlockedForRecovery -> {
                vm.invalidateUnavailableGrants(decision.blockedDocs.map { it.id })
                onDismissed()
                showError(OperationErrorKind.PROTECTION_RECOVERY_REQUIRED)
            }
            is DocumentActionDecision.RequirePin -> {
                pendingLockChallenge = PendingLockChallenge(
                    remainingLockedDocs = decision.lockedDocs,
                    onDismissed = onDismissed,
                    onAllUnlocked = onAuthorized
                )
            }
            DocumentActionDecision.Allow -> onAuthorized()
        }
    }

    fun requireUnlocked(
        doc: ScannedDocument,
        onDismissed: () -> Unit = {},
        onAuthorized: (ScannedDocument) -> Unit
    ) {
        requireAllUnlocked(listOf(doc), onDismissed = onDismissed) { onAuthorized(doc) }
    }

    fun getFileDisplayName(uri: Uri): String? = runCatching {
        activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()

    // Share as Long Image: strictly private temporary cache ONLY (saveToGallery = false, zero storage permission!)
    fun shareLongImage(doc: ScannedDocument) {
        vm.createLongImagesForShare(
            doc = doc,
            onReady = { files ->
                if (files.size > 1) {
                    scope.launch {
                        snackbarHostState.showSnackbar(
                            String.format(Locale.getDefault(), s.longImageSplitNotice, files.size)
                        )
                    }
                }
                if (!PdfTools.shareMultipleFiles(activity, files, "image/jpeg", doc.name)) {
                    files.forEach { runCatching { it.delete() } }
                    showError(OperationErrorKind.NO_APP_TO_HANDLE)
                }
            },
            onError = ::showError
        )
    }

    fun executeStorageExport(action: PendingStorageAction, doc: ScannedDocument) {
        when (action) {
            PendingStorageAction.GALLERY_IMAGES -> vm.exportGallery(
                doc = doc,
                onSuccess = { outcome ->
                    showBatchSaveFeedback(outcome.succeededCount, outcome.failedCount, s.gallerySavedSuccess)
                },
                onError = ::showError
            )
            PendingStorageAction.LONG_IMAGE_GALLERY -> vm.saveLongImagesToGallery(
                doc = doc,
                onSuccess = { outcome ->
                    showBatchSaveFeedback(outcome.succeededCount, outcome.failedCount, s.gallerySavedSuccess)
                },
                onError = ::showError
            )
            PendingStorageAction.DOWNLOADS_PDF -> vm.exportDownloads(
                doc = doc,
                onSuccess = { scope.launch { snackbarHostState.showSnackbar(s.downloadsSavedSuccess) } },
                onError = ::showError
            )
        }
    }

    // Android 7-9 (API 24-28) runtime storage permission launcher (ONLY for explicit public Gallery/Downloads saves)
    val storagePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = vm.pendingStorageAction
        val doc = vm.findDocumentById(vm.pendingStorageDocId)
        vm.pendingStorageAction = null
        vm.pendingStorageDocId = null
        if (granted && action != null && doc != null) {
            if (LockPolicy.isAuthorizedInSession(doc, state.sessionUnlockedDocIds, state.inconsistentProtectionDocIds)) {
                executeStorageExport(action, doc)
            } else {
                requireUnlocked(doc) { executeStorageExport(action, it) }
            }
        } else if (!granted) {
            scope.launch { snackbarHostState.showSnackbar(s.errorPermissionDenied) }
        }
    }

    fun requestStorageExport(action: PendingStorageAction, doc: ScannedDocument) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val hasPerm = ContextCompat.checkSelfPermission(
                activity,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPerm) {
                vm.pendingStorageAction = action
                vm.pendingStorageDocId = doc.id
                storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                return
            }
        }
        executeStorageExport(action, doc)
    }

    val scannerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
            if (scanResult == null) {
                if (vm.isStudioRetakePending) vm.handleStudioRetakeCancelled(OperationErrorKind.GENERIC)
                return@rememberLauncherForActivityResult
            }
            vm.handleScanResult(
                pdfUri = scanResult.pdf?.uri,
                pdfPageCount = scanResult.pdf?.pageCount ?: 0,
                pageImageUris = scanResult.pages?.map { it.imageUri }.orEmpty(),
                onSuccess = { _, succeeded, failed ->
                    showBatchSaveFeedback(succeeded, failed, s.savedSuccess)
                },
                onError = ::showError
            )
        } else if (vm.isStudioRetakePending) {
            // Camera cancelled or permission denied: keep existing Studio draft & edits intact
            vm.handleStudioRetakeCancelled()
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        vm.handleImportedImages(
            uris = uris,
            onSuccess = { _, succeeded, failed ->
                showBatchSaveFeedback(succeeded, failed, s.savedSuccess)
            },
            onError = ::showError
        )
    }

    val pdfPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        vm.handleImportedPdf(
            uri = uri,
            displayName = getFileDisplayName(uri),
            onSuccess = { scope.launch { snackbarHostState.showSnackbar(s.savedSuccess) } },
            onError = ::showError
        )
    }

    fun launchDocumentScanner(mode: ScanModeRequest, appendTarget: ScannedDocument? = null) {
        vm.pendingScanMode = mode
        vm.targetDocIdForAppend = appendTarget?.id
        val builder = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setScannerMode(SCANNER_MODE_FULL)

        when (mode) {
            ScanModeRequest.ID_CARD -> builder.setPageLimit(2).setResultFormats(RESULT_FORMAT_JPEG)
            ScanModeRequest.APPEND_TO_DOC -> builder.setPageLimit(20).setResultFormats(RESULT_FORMAT_JPEG)
            else -> builder.setPageLimit(50).setResultFormats(RESULT_FORMAT_PDF, RESULT_FORMAT_JPEG)
        }

        GmsDocumentScanning.getClient(builder.build())
            .getStartScanIntent(activity)
            .addOnSuccessListener { intentSender ->
                runCatching {
                    scannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
                }.onFailure {
                    if (vm.isStudioRetakePending) {
                        vm.handleStudioRetakeCancelled(OperationErrorKind.GENERIC)
                    } else {
                        showError(OperationErrorKind.GENERIC)
                    }
                }
            }
            .addOnFailureListener {
                if (vm.isStudioRetakePending) {
                    vm.handleStudioRetakeCancelled(OperationErrorKind.GENERIC)
                } else {
                    showError(OperationErrorKind.GENERIC)
                }
            }
    }

    fun launchQrScanner() {
        GmsBarcodeScanning.getClient(activity).startScan()
            .addOnSuccessListener { barcode -> barcode.rawValue?.let { qrResultValue = it } }
            .addOnFailureListener { showError(OperationErrorKind.GENERIC) }
    }

    fun performWordExportAndShare(doc: ScannedDocument, mode: WordExportMode) {
        vm.exportWord(
            doc = doc,
            emptyFallback = s.ocrEmpty,
            mode = mode,
            onReady = { docx ->
                if (!PdfTools.shareFile(
                        activity,
                        docx,
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        "${doc.name}.docx"
                    )
                ) {
                    runCatching { docx.delete() }
                    showError(OperationErrorKind.NO_APP_TO_HANDLE)
                }
            },
            onError = ::showError
        )
    }

    fun exportWordAndShare(doc: ScannedDocument) {
        docForWordExportId = doc.id
    }

    fun exportExcelAndShare(doc: ScannedDocument) {
        vm.exportExcel(
            doc = doc,
            onReady = { csv ->
                if (!PdfTools.shareFile(activity, csv, "text/csv", "${doc.name}.csv")) {
                    runCatching { csv.delete() }
                    showError(OperationErrorKind.NO_APP_TO_HANDLE)
                }
            },
            onError = ::showError
        )
    }

    fun executeToolOnDocument(action: ToolAction, doc: ScannedDocument) {
        if (LockPolicy.isUnavailableForRecovery(doc, state.inconsistentProtectionDocIds)) {
            vm.invalidateUnavailableGrants(listOf(doc.id))
            showError(OperationErrorKind.PROTECTION_RECOVERY_REQUIRED)
            return
        }
        if (action == ToolAction.LOCK_DOC) {
            docForPinSetupId = doc.id
            return
        }
        requireUnlocked(doc) { authorized ->
            when (action) {
                ToolAction.EXTRACT_TEXT -> vm.extractOcr(
                    doc = authorized,
                    emptyFallback = s.ocrEmpty,
                    onError = ::showError
                )
                ToolAction.TO_WORD -> exportWordAndShare(authorized)
                ToolAction.TO_EXCEL -> exportExcelAndShare(authorized)
                ToolAction.PDF_TO_IMAGES -> requestStorageExport(PendingStorageAction.GALLERY_IMAGES, authorized)
                ToolAction.PDF_TO_LONG_IMAGE -> shareLongImage(authorized)
                ToolAction.SIGN -> docForSignatureId = authorized.id
                ToolAction.ADD_WATERMARK -> docForWatermarkId = authorized.id
                ToolAction.EXTRACT_PAGES, ToolAction.REORDER_PAGES -> docForPageEditorId = authorized.id
                ToolAction.PRINT -> {
                    scope.launch {
                        val ok = PdfTools.printPdfAsync(activity, File(authorized.pdfPath), authorized.name)
                        if (!ok) showError(OperationErrorKind.NO_APP_TO_HANDLE)
                    }
                }
                else -> vm.openActiveDocument(authorized, markSessionUnlocked = true)
            }
        }
    }

    fun handleToolAction(action: ToolAction) {
        when (action) {
            ToolAction.SMART_SCAN -> launchDocumentScanner(ScanModeRequest.DOCUMENT)
            ToolAction.ID_CARDS -> launchDocumentScanner(ScanModeRequest.ID_CARD)
            ToolAction.TIMESTAMP_SCAN -> launchDocumentScanner(ScanModeRequest.TIMESTAMP)
            ToolAction.COLLAGE -> {
                vm.pendingImageImportMode = ImageImportMode.COLLAGE
                runCatching { imagePickerLauncher.launch("image/*") }
                    .onFailure { showError(OperationErrorKind.NO_APP_TO_HANDLE) }
            }
            ToolAction.IMPORT_IMAGES -> {
                vm.pendingImageImportMode = ImageImportMode.NEW_PDF
                runCatching { imagePickerLauncher.launch("image/*") }
                    .onFailure { showError(OperationErrorKind.NO_APP_TO_HANDLE) }
            }
            ToolAction.IMPORT_FILES -> {
                runCatching { pdfPickerLauncher.launch(arrayOf("application/pdf")) }
                    .onFailure { showError(OperationErrorKind.NO_APP_TO_HANDLE) }
            }
            ToolAction.MERGE_FILES -> {
                if (state.documents.size < 2) {
                    scope.launch { snackbarHostState.showSnackbar(s.selectTwoDocs) }
                } else {
                    vm.selectTab(1)
                }
            }
            ToolAction.SCAN_QR -> launchQrScanner()
            else -> pendingToolName = action.name
        }
    }

    val activeDoc = state.activeDocument
    val shareDoc = vm.findDocumentById(shareSheetDocId)
    val watermarkDoc = vm.findDocumentById(docForWatermarkId)
    val signatureDoc = vm.findDocumentById(docForSignatureId)
    val pageEditorDoc = vm.findDocumentById(docForPageEditorId)
    val wordExportDoc = vm.findDocumentById(docForWordExportId)
    val ocrSourceDoc = vm.findDocumentById(state.quickOcrSourceDocId)
    val studioSession = state.studioSession
    val studioEditingDoc = vm.findDocumentById(studioSession?.editingExistingDocId)

    // Immediately close any open/restored dialog or viewer whose target has an inconsistent lock state
    LaunchedEffect(
        state.inconsistentProtectionDocIds,
        state.activeDocumentId,
        shareSheetDocId,
        docForWatermarkId,
        docForSignatureId,
        docForPageEditorId,
        docForWordExportId,
        docForPinSetupId,
        state.quickOcrSourceDocId,
        studioSession?.editingExistingDocId
    ) {
        val unavailable = state.inconsistentProtectionDocIds
        if (unavailable.isNotEmpty()) {
            if (state.activeDocumentId in unavailable) vm.openActiveDocument(null)
            if (shareSheetDocId in unavailable) shareSheetDocId = null
            if (docForWatermarkId in unavailable) docForWatermarkId = null
            if (docForSignatureId in unavailable) docForSignatureId = null
            if (docForPageEditorId in unavailable) docForPageEditorId = null
            if (docForWordExportId in unavailable) docForWordExportId = null
            if (docForPinSetupId in unavailable) docForPinSetupId = null
            if (state.quickOcrSourceDocId in unavailable) vm.clearQuickOcr()
            if (studioSession?.editingExistingDocId in unavailable) vm.detachUnavailableStudioSession()
            if (pendingLockChallenge?.remainingLockedDocs?.any { it.id in unavailable } == true) {
                pendingLockChallenge = null
            }
        }
    }

    val unauthorizedRestoredDocs = remember(
        activeDoc,
        shareDoc,
        watermarkDoc,
        signatureDoc,
        pageEditorDoc,
        wordExportDoc,
        ocrSourceDoc,
        studioEditingDoc,
        state.studioLockedHidden,
        state.sessionUnlockedDocIds,
        state.inconsistentProtectionDocIds
    ) {
        LockPolicy.unauthorizedLockedDocs(
            candidates = listOf(
                activeDoc,
                shareDoc,
                watermarkDoc,
                signatureDoc,
                pageEditorDoc,
                wordExportDoc,
                ocrSourceDoc,
                studioEditingDoc.takeIf { !state.studioLockedHidden }
            ),
            sessionUnlockedDocIds = state.sessionUnlockedDocIds,
            unavailableDocIds = state.inconsistentProtectionDocIds
        )
    }

    LaunchedEffect(unauthorizedRestoredDocs, pendingLockChallenge, isInForeground) {
        if (isInForeground && pendingLockChallenge == null && unauthorizedRestoredDocs.isNotEmpty()) {
            val idsToClearOnCancel = unauthorizedRestoredDocs.map { it.id }.toSet()
            pendingLockChallenge = PendingLockChallenge(
                remainingLockedDocs = unauthorizedRestoredDocs,
                onDismissed = {
                    if (state.activeDocumentId in idsToClearOnCancel) vm.openActiveDocument(null)
                    if (shareSheetDocId in idsToClearOnCancel) shareSheetDocId = null
                    if (docForWatermarkId in idsToClearOnCancel) docForWatermarkId = null
                    if (docForSignatureId in idsToClearOnCancel) docForSignatureId = null
                    if (docForPageEditorId in idsToClearOnCancel) docForPageEditorId = null
                    if (docForWordExportId in idsToClearOnCancel) docForWordExportId = null
                    if (state.quickOcrSourceDocId in idsToClearOnCancel) vm.clearQuickOcr()
                    // Hide locked Studio draft securely without discarding edits or looping PIN prompts
                    if (studioSession?.editingExistingDocId in idsToClearOnCancel) vm.hideLockedStudioDraft()
                },
                onAllUnlocked = { /* Each verified doc is added to sessionUnlockedDocIds in PinDialog.onSuccess */ }
            )
        }
    }

    val authorizedActiveDoc = activeDoc?.takeIf {
        LockPolicy.isAuthorizedInSession(it, state.sessionUnlockedDocIds, state.inconsistentProtectionDocIds)
    }
    val authorizedStudioSession = studioSession?.takeIf { session ->
        !state.studioLockedHidden && (
            session.editingExistingDocId == null ||
                (
                    studioEditingDoc != null &&
                        LockPolicy.isAuthorizedInSession(
                            studioEditingDoc,
                            state.sessionUnlockedDocIds,
                            state.inconsistentProtectionDocIds
                        )
                    )
            )
    }

    // Protect locked-document screens, PIN entry, and Recent Apps previews with FLAG_SECURE
    val protectScreenContent = (authorizedActiveDoc?.isLocked == true) ||
        (authorizedStudioSession != null && (studioEditingDoc?.isLocked == true || authorizedStudioSession.isLockedSource)) ||
        (shareDoc?.isLocked == true && LockPolicy.isAuthorizedInSession(shareDoc, state.sessionUnlockedDocIds, state.inconsistentProtectionDocIds)) ||
        (watermarkDoc?.isLocked == true && LockPolicy.isAuthorizedInSession(watermarkDoc, state.sessionUnlockedDocIds, state.inconsistentProtectionDocIds)) ||
        (signatureDoc?.isLocked == true && LockPolicy.isAuthorizedInSession(signatureDoc, state.sessionUnlockedDocIds, state.inconsistentProtectionDocIds)) ||
        (pageEditorDoc?.isLocked == true && LockPolicy.isAuthorizedInSession(pageEditorDoc, state.sessionUnlockedDocIds, state.inconsistentProtectionDocIds)) ||
        (wordExportDoc?.isLocked == true && LockPolicy.isAuthorizedInSession(wordExportDoc, state.sessionUnlockedDocIds, state.inconsistentProtectionDocIds)) ||
        (ocrSourceDoc?.isLocked == true && state.quickOcrResult != null) ||
        pendingLockChallenge != null ||
        docForPinSetupId != null

    DisposableEffect(activity, protectScreenContent) {
        if (protectScreenContent) {
            activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    if (authorizedStudioSession != null) {
        val executeStudioSave: (Boolean) -> Unit = { shareAfterSave ->
            vm.completeStudioSession(
                shareAfterSave = shareAfterSave,
                onSaved = { savedDoc, openShare ->
                    scope.launch { snackbarHostState.showSnackbar(s.savedSuccess) }
                    if (openShare) {
                        requireUnlocked(savedDoc) { shareSheetDocId = it.id }
                    }
                },
                onError = { /* Error is rendered visibly inside PostScanEditorScreen with Retry */ }
            )
        }
        PostScanEditorScreen(
            session = authorizedStudioSession,
            isSaving = state.isStudioSaving,
            errorMessage = authorizedStudioSession.errorKind?.let(::errorMessageFor),
            onDismissError = vm::dismissStudioError,
            onRetrySave = {
                if (authorizedStudioSession.isDraftPersistenceError) {
                    vm.retryStudioDraftPersistence()
                } else {
                    executeStudioSave(authorizedStudioSession.pendingRetryShareAfterSave)
                }
            },
            onUpdatePage = vm::updateStudioPage,
            onApplySignature = vm::applyStudioSignature,
            onSelectPage = vm::selectStudioPage,
            onDeletePage = vm::deleteStudioPage,
            onUpdateTitle = vm::updateStudioTitle,
            onConfirmDiscard = vm::cancelStudioSession,
            onRetake = { pageIndex ->
                // Preserve existing draft until replacement scan succeeds
                vm.prepareStudioRetake(pageIndex)
                launchDocumentScanner(ScanModeRequest.DOCUMENT)
            },
            onComplete = executeStudioSave
        )
    } else if (authorizedActiveDoc != null) {
        PdfViewerScreen(
            document = authorizedActiveDoc,
            sessionEpoch = state.sessionEpoch,
            onBack = {
                vm.openActiveDocument(null)
                vm.revokeSessionUnlock(authorizedActiveDoc.id)
            },
            onAddPagesFromCamera = { launchDocumentScanner(ScanModeRequest.APPEND_TO_DOC, it) },
            onAddPagesFromGallery = {
                vm.targetDocIdForAppend = it.id
                vm.pendingImageImportMode = ImageImportMode.APPEND_TO_DOC
                runCatching { imagePickerLauncher.launch("image/*") }
                    .onFailure { showError(OperationErrorKind.NO_APP_TO_HANDLE) }
            },
            onRenameDocument = { doc, newName -> vm.renameDocument(doc.id, newName, ::showError) },
            onUpdateTags = { doc, tags -> vm.updateTags(doc.id, tags, ::showError) },
            onSignDocument = { doc, sigBmp, pageIdx ->
                vm.signDocument(
                    doc = doc,
                    sigBitmap = sigBmp,
                    pageIndex = pageIdx,
                    onSuccess = { scope.launch { snackbarHostState.showSnackbar(s.savedSuccess) } },
                    onError = ::showError
                )
            },
            onApplyWatermark = { doc, wm ->
                vm.watermarkDocument(
                    doc = doc,
                    text = wm,
                    onSuccess = { scope.launch { snackbarHostState.showSnackbar(s.savedSuccess) } },
                    onError = ::showError
                )
            },
            onSavePageOrder = { doc, indices, asNewCopy ->
                vm.editPages(
                    doc = doc,
                    indices = indices,
                    asNewCopy = asNewCopy,
                    onSuccess = { scope.launch { snackbarHostState.showSnackbar(s.savedSuccess) } },
                    onError = ::showError
                )
            },
            onUpdatePin = { doc, pin ->
                vm.updatePin(
                    id = doc.id,
                    rawPin = pin,
                    onDone = { removed ->
                        scope.launch { snackbarHostState.showSnackbar(if (removed) s.pinRemoved else s.savedSuccess) }
                    },
                    onError = ::showError
                )
            },
            onOpenShareSheet = { shareSheetDocId = it.id },
            onExportWord = ::exportWordAndShare,
            onExportExcel = ::exportExcelAndShare,
            onSaveToGallery = { requestStorageExport(PendingStorageAction.GALLERY_IMAGES, it) },
            onSaveLongImageToGallery = { requestStorageExport(PendingStorageAction.LONG_IMAGE_GALLERY, it) },
            onShareLongImage = ::shareLongImage,
            onSaveToDownloads = { requestStorageExport(PendingStorageAction.DOWNLOADS_PDF, it) },
            onDeleteDocument = { vm.deleteDocuments(setOf(it.id), ::showError) },
            onOpenStudioEditor = { doc -> vm.openDocumentInStudio(doc, ::showError) }
        )
    } else {
        BackHandler(enabled = state.selectedTab != 0) {
            vm.selectTab(0)
        }
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            floatingActionButton = {
                if (state.selectedTab != 3) {
                    FloatingActionButton(
                        onClick = { launchDocumentScanner(ScanModeRequest.DOCUMENT) },
                        shape = CircleShape,
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ) {
                        Icon(Icons.Default.CameraAlt, contentDescription = s.smartScan)
                    }
                }
            },
            bottomBar = {
                NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                    NavigationBarItem(
                        selected = state.selectedTab == 0,
                        onClick = { vm.selectTab(0) },
                        icon = { Icon(Icons.Default.Home, contentDescription = s.navHome) },
                        label = { Text(s.navHome) }
                    )
                    NavigationBarItem(
                        selected = state.selectedTab == 1,
                        onClick = { vm.selectTab(1) },
                        icon = { Icon(Icons.Default.Folder, contentDescription = s.navFiles) },
                        label = { Text(s.navFiles) }
                    )
                    NavigationBarItem(
                        selected = state.selectedTab == 2,
                        onClick = { vm.selectTab(2) },
                        icon = { Icon(Icons.Default.Apps, contentDescription = s.navTools) },
                        label = { Text(s.navTools) }
                    )
                    NavigationBarItem(
                        selected = state.selectedTab == 3,
                        onClick = { vm.selectTab(3) },
                        icon = { Icon(Icons.Default.Person, contentDescription = s.navMe) },
                        label = { Text(s.navMe) }
                    )
                }
            }
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (state.isBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

                if (state.missingIndexRecoveryRequired && !state.recoveryNoticeDismissedForSession) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer
                        )
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Warning,
                                    contentDescription = null,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = String.format(
                                        Locale.getDefault(),
                                        s.missingIndexBannerTitle,
                                        state.unindexedRecoveryFileCount.coerceAtLeast(1)
                                    ),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = vm::dismissMissingIndexNoticeForSession) {
                                    Text(
                                        text = s.dismiss,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                            Text(
                                text = s.errorMissingIndexRecovery,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }

                var showDiscardLockedDraftConfirm by remember { mutableStateOf(false) }
                if (state.studioSession == null || !state.studioLockedHidden) {
                    showDiscardLockedDraftConfirm = false
                }

                if (state.studioSession != null && state.studioLockedHidden) {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = s.studioLockedDraftTitle,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = s.studioLockedDraftBody,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.End
                            ) {
                                TextButton(onClick = { showDiscardLockedDraftConfirm = true }) {
                                    Text(s.studioDiscard, color = MaterialTheme.colorScheme.error)
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Button(onClick = vm::resumeLockedStudioDraft) {
                                    Text(s.studioResumeDraft)
                                }
                            }
                        }
                    }
                }

                if (showDiscardLockedDraftConfirm && state.studioSession != null && state.studioLockedHidden) {
                    AlertDialog(
                        onDismissRequest = { showDiscardLockedDraftConfirm = false },
                        title = { Text(s.studioDiscardTitle) },
                        text = { Text(s.studioDiscardEditBody) },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    showDiscardLockedDraftConfirm = false
                                    vm.cancelStudioSession()
                                }
                            ) {
                                Text(s.studioDiscard, color = MaterialTheme.colorScheme.error)
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { showDiscardLockedDraftConfirm = false }) {
                                Text(s.studioContinueEditing)
                            }
                        }
                    )
                }

                Box(modifier = Modifier.weight(1f)) {
                    when (state.selectedTab) {
                        0 -> HomeTab(
                            documents = state.documents,
                            unavailableDocIds = state.inconsistentProtectionDocIds,
                            currentLanguage = state.language,
                            languagePreference = state.languagePreference,
                            onSelectLanguagePreference = vm::setLanguagePreference,
                            onSmartScan = { launchDocumentScanner(ScanModeRequest.DOCUMENT) },
                            onOpenToolsTab = { vm.selectTab(2) },
                            onOpenFilesTab = { vm.selectTab(1) },
                            onImportImages = { handleToolAction(ToolAction.IMPORT_IMAGES) },
                            onImportFiles = { handleToolAction(ToolAction.IMPORT_FILES) },
                            onScanIdCard = { handleToolAction(ToolAction.ID_CARDS) },
                            onQuickOcr = { handleToolAction(ToolAction.EXTRACT_TEXT) },
                            onScanQr = { handleToolAction(ToolAction.SCAN_QR) },
                            onOpenDocument = { doc ->
                                requireUnlocked(doc) { vm.openActiveDocument(it, markSessionUnlocked = true) }
                            },
                            onShareDocument = { doc -> requireUnlocked(doc) { shareSheetDocId = it.id } },
                            onExportWord = { doc -> requireUnlocked(doc, onAuthorized = ::exportWordAndShare) }
                        )

                        1 -> FilesTab(
                            documents = state.documents,
                            folders = state.folders,
                            unavailableDocIds = state.inconsistentProtectionDocIds,
                            onImportFiles = { handleToolAction(ToolAction.IMPORT_FILES) },
                            onImportImages = { handleToolAction(ToolAction.IMPORT_IMAGES) },
                            onCreateFolder = vm::createFolder,
                            onOpenDocument = { doc ->
                                requireUnlocked(doc) { vm.openActiveDocument(it, markSessionUnlocked = true) }
                            },
                            onShareDocument = { doc -> requireUnlocked(doc) { shareSheetDocId = it.id } },
                            onRenameDocument = { doc, newName ->
                                requireUnlocked(doc) { vm.renameDocument(it.id, newName, ::showError) }
                            },
                            onDeleteDocuments = { ids ->
                                val targets = state.documents.filter { ids.contains(it.id) }
                                requireAllUnlocked(targets) { vm.deleteDocuments(ids, ::showError) }
                            },
                            onMoveToFolder = { ids, folderId ->
                                val targets = state.documents.filter { ids.contains(it.id) }
                                requireAllUnlocked(targets) { vm.moveDocumentsToFolder(ids, folderId, ::showError) }
                            },
                            onMergeDocuments = { docsToMerge, name ->
                                requireAllUnlocked(docsToMerge) {
                                    vm.mergeDocuments(
                                        docsToMerge = docsToMerge,
                                        mergedName = name,
                                        onSuccess = { scope.launch { snackbarHostState.showSnackbar(s.savedSuccess) } },
                                        onError = ::showError
                                    )
                                }
                            }
                        )

                        2 -> ToolsTab(onToolClick = ::handleToolAction)

                        3 -> MeTab(
                            documents = state.documents,
                            currentLanguage = state.language,
                            languagePreference = state.languagePreference,
                            currentTheme = state.themeMode,
                            onSelectLanguagePreference = vm::setLanguagePreference,
                            onSelectTheme = vm::setThemeMode,
                            onPrintQuick = { handleToolAction(ToolAction.PRINT) }
                        )
                    }
                }
            }
        }
    }

    shareDoc?.takeIf {
        LockPolicy.isAuthorizedInSession(it, state.sessionUnlockedDocIds, state.inconsistentProtectionDocIds)
    }?.let { doc ->
        SmartShareBottomSheet(
            document = doc,
            onDismiss = { shareSheetDocId = null },
            onSharePdf = {
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        PdfTools.sharePdf(activity, File(doc.pdfPath), doc.name)
                    }
                    if (!ok) showError(OperationErrorKind.NO_APP_TO_HANDLE)
                }
            },
            onShareImages = {
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        PdfTools.sharePdfAsImages(activity, File(doc.pdfPath), doc.name)
                    }
                    if (!ok) showError(OperationErrorKind.NO_APP_TO_HANDLE)
                }
            },
            onShareLongImage = { shareLongImage(doc) },
            onSaveLongImageToGallery = { requestStorageExport(PendingStorageAction.LONG_IMAGE_GALLERY, doc) },
            onShareWord = { exportWordAndShare(doc) },
            onShareExcel = { exportExcelAndShare(doc) },
            onSaveDownloads = { requestStorageExport(PendingStorageAction.DOWNLOADS_PDF, doc) }
        )
    }

    pendingLockChallenge?.let { challenge ->
        val docToVerify = challenge.currentDoc
        PinDialog(
            docId = docToVerify.id,
            isSettingNewPin = false,
            storedPinHash = docToVerify.pinHash,
            documentName = docToVerify.name,
            sessionEpoch = state.sessionEpoch,
            onDismiss = {
                pendingLockChallenge = null
                challenge.onDismissed()
            },
            onSuccess = {
                vm.markUnlockedForSession(docToVerify.id, capturedEpoch = state.sessionEpoch)
                val next = challenge.advanceOrFinish()
                pendingLockChallenge = next
                if (next == null) challenge.onAllUnlocked()
            }
        )
    }

    pendingToolName?.let { actionName ->
        val action = runCatching { ToolAction.valueOf(actionName) }.getOrNull()
        if (action != null) {
            DocumentPickerDialog(
                title = s.selectDocument,
                documents = state.documents,
                unavailableDocIds = state.inconsistentProtectionDocIds,
                onDismiss = { pendingToolName = null },
                onPicked = { picked ->
                    pendingToolName = null
                    executeToolOnDocument(action, picked)
                }
            )
        }
    }

    watermarkDoc?.takeIf {
        LockPolicy.isAuthorizedInSession(it, state.sessionUnlockedDocIds, state.inconsistentProtectionDocIds)
    }?.let { doc ->
        WatermarkDialog(
            onDismiss = { docForWatermarkId = null },
            onApply = { wm ->
                docForWatermarkId = null
                vm.watermarkDocument(
                    doc = doc,
                    text = wm,
                    onSuccess = { scope.launch { snackbarHostState.showSnackbar(s.savedSuccess) } },
                    onError = ::showError
                )
            }
        )
    }

    signatureDoc?.takeIf {
        LockPolicy.isAuthorizedInSession(it, state.sessionUnlockedDocIds, state.inconsistentProtectionDocIds)
    }?.let { doc ->
        SignatureDialog(
            onDismiss = { docForSignatureId = null },
            onSignatureConfirmed = { bmp ->
                docForSignatureId = null
                vm.signDocument(
                    doc = doc,
                    sigBitmap = bmp,
                    pageIndex = (doc.pageCount - 1).coerceAtLeast(0),
                    onSuccess = { scope.launch { snackbarHostState.showSnackbar(s.savedSuccess) } },
                    onError = ::showError
                )
            }
        )
    }

    pageEditorDoc?.takeIf {
        LockPolicy.isAuthorizedInSession(it, state.sessionUnlockedDocIds, state.inconsistentProtectionDocIds)
    }?.let { doc ->
        PageEditorDialog(
            pageCount = doc.pageCount.coerceAtLeast(1),
            onDismiss = { docForPageEditorId = null },
            onSaveOrder = { order ->
                docForPageEditorId = null
                vm.editPages(
                    doc = doc,
                    indices = order,
                    asNewCopy = false,
                    onSuccess = { scope.launch { snackbarHostState.showSnackbar(s.savedSuccess) } },
                    onError = ::showError
                )
            },
            onExtractPages = { picked ->
                docForPageEditorId = null
                vm.editPages(
                    doc = doc,
                    indices = picked,
                    asNewCopy = true,
                    onSuccess = { scope.launch { snackbarHostState.showSnackbar(s.savedSuccess) } },
                    onError = ::showError
                )
            }
        )
    }

    vm.findDocumentById(docForPinSetupId)
        ?.takeIf { !LockPolicy.isUnavailableForRecovery(it, state.inconsistentProtectionDocIds) }
        ?.let { doc ->
            PinDialog(
                docId = doc.id,
                isSettingNewPin = true,
                storedPinHash = doc.pinHash,
                documentName = doc.name,
                sessionEpoch = state.sessionEpoch,
                onDismiss = { docForPinSetupId = null },
                onSuccess = { newPin ->
                    docForPinSetupId = null
                    vm.updatePin(
                        id = doc.id,
                        rawPin = newPin,
                        onDone = { removed ->
                            scope.launch { snackbarHostState.showSnackbar(if (removed) s.pinRemoved else s.savedSuccess) }
                        },
                        onError = ::showError
                    )
                }
            )
        }

    val ocrText = state.quickOcrResult
    val canDisplayQuickOcr = ocrText != null && (
        state.quickOcrSourceDocId == null ||
            (
                state.libraryLoaded &&
                    LockPolicy.isAuthorizedInSession(
                        ocrSourceDoc,
                        state.sessionUnlockedDocIds,
                        state.inconsistentProtectionDocIds
                    )
                )
        )
    if (canDisplayQuickOcr) {
        val text = ocrText!!
        AlertDialog(
            onDismissRequest = { vm.clearQuickOcr() },
            title = { Text(s.ocrTitle) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(260.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(text)
                }
            },
            confirmButton = {
                Button(onClick = {
                    ClipboardHelper.copyText(
                        context = activity,
                        label = "BestScan OCR",
                        text = text,
                        isSensitive = true
                    )
                    Toast.makeText(activity, s.copiedSuccess, Toast.LENGTH_SHORT).show()
                }) {
                    Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(s.copy)
                }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, text)
                        }
                        if (!PdfTools.safeStartActivity(activity, Intent.createChooser(send, s.share))) {
                            showError(OperationErrorKind.NO_APP_TO_HANDLE)
                        }
                    }) { Text(s.share) }
                    TextButton(onClick = { vm.clearQuickOcr() }) { Text(s.close) }
                }
            }
        )
    }

    qrResultValue?.let { value ->
        QrResultDialog(rawValue = value, onDismiss = { qrResultValue = null })
    }

    wordExportDoc?.takeIf {
        LockPolicy.isAuthorizedInSession(it, state.sessionUnlockedDocIds, state.inconsistentProtectionDocIds)
    }?.let { doc ->
        WordExportModeDialog(
            onDismiss = { docForWordExportId = null },
            onSelectMode = { mode ->
                docForWordExportId = null
                performWordExportAndShare(doc, mode)
            }
        )
    }
}
