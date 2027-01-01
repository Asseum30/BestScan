package com.bestscan.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bestscan.app.data.DocumentRepository
import com.bestscan.app.data.PreferencesManager
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.AppThemeMode
import com.bestscan.app.i18n.LocalAppStrings
import com.bestscan.app.model.DocumentFolder
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.ui.screens.DocumentPickerDialog
import com.bestscan.app.ui.screens.FilesTab
import com.bestscan.app.ui.screens.HomeTab
import com.bestscan.app.ui.screens.MeTab
import com.bestscan.app.ui.screens.PageEditorDialog
import com.bestscan.app.ui.screens.PdfViewerScreen
import com.bestscan.app.ui.screens.PinDialog
import com.bestscan.app.ui.screens.QrResultDialog
import com.bestscan.app.ui.screens.SignatureDialog
import com.bestscan.app.ui.screens.SmartShareBottomSheet
import com.bestscan.app.ui.screens.ToolAction
import com.bestscan.app.ui.screens.ToolsTab
import com.bestscan.app.ui.screens.WatermarkDialog
import com.bestscan.app.ui.theme.BestScanTheme
import com.bestscan.app.util.LockPolicy
import com.bestscan.app.util.OcrHelper
import com.bestscan.app.util.PdfTools
import com.bestscan.app.util.PendingLockChallenge
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_JPEG
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.RESULT_FORMAT_PDF
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions.SCANNER_MODE_FULL
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(applicationContext)

        val repository = DocumentRepository(applicationContext)
        val prefs = PreferencesManager(applicationContext)

        setContent {
            var language by remember { mutableStateOf(prefs.getLanguage()) }
            var themeMode by remember { mutableStateOf(prefs.getThemeMode()) }

            BestScanTheme(language = language, themeMode = themeMode) {
                BestScanApp(
                    activity = this,
                    repository = repository,
                    language = language,
                    themeMode = themeMode,
                    onLanguageChange = {
                        language = it
                        prefs.setLanguage(it)
                    },
                    onThemeChange = {
                        themeMode = it
                        prefs.setThemeMode(it)
                    }
                )
            }
        }
    }
}

private enum class ScanModeRequest {
    DOCUMENT,
    ID_CARD,
    TIMESTAMP,
    APPEND_TO_DOC
}

private enum class ImageImportMode {
    NEW_PDF,
    COLLAGE,
    APPEND_TO_DOC
}

@Composable
private fun BestScanApp(
    activity: Activity,
    repository: DocumentRepository,
    language: AppLanguage,
    themeMode: AppThemeMode,
    onLanguageChange: (AppLanguage) -> Unit,
    onThemeChange: (AppThemeMode) -> Unit
) {
    val s = LocalAppStrings.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var selectedTab by remember { mutableIntStateOf(0) }
    var documents by remember { mutableStateOf<List<ScannedDocument>>(emptyList()) }
    var folders by remember { mutableStateOf<List<DocumentFolder>>(emptyList()) }
    var activeDocument by remember { mutableStateOf<ScannedDocument?>(null) }
    var isBusy by remember { mutableStateOf(false) }

    // Pending actions state
    var pendingScanMode by remember { mutableStateOf(ScanModeRequest.DOCUMENT) }
    var pendingImageImportMode by remember { mutableStateOf(ImageImportMode.NEW_PDF) }
    var targetDocForAppend by remember { mutableStateOf<ScannedDocument?>(null) }

    // Global sheets & dialogs
    var shareSheetDoc by remember { mutableStateOf<ScannedDocument?>(null) }
    var pendingLockChallenge by remember { mutableStateOf<PendingLockChallenge?>(null) }
    var pendingToolForPicker by remember { mutableStateOf<ToolAction?>(null) }
    var docForWatermark by remember { mutableStateOf<ScannedDocument?>(null) }
    var docForSignature by remember { mutableStateOf<ScannedDocument?>(null) }
    var docForPageEditor by remember { mutableStateOf<ScannedDocument?>(null) }
    var docForPinSetup by remember { mutableStateOf<ScannedDocument?>(null) }
    var quickOcrResult by remember { mutableStateOf<String?>(null) }
    var qrResultValue by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        documents = repository.loadDocuments()
        folders = repository.loadFolders()
    }

    /**
     * Centralized PIN enforcement gate: EVERY action on one or more documents
     * (open, share, print, OCR, convert, save, edit, sign, watermark, rename,
     * move, delete, merge) must pass through this gate.
     */
    fun requireAllUnlocked(targetDocs: List<ScannedDocument>, onAuthorized: () -> Unit) {
        val locked = LockPolicy.lockedDocumentsIn(targetDocs)
        if (locked.isEmpty()) {
            onAuthorized()
        } else {
            pendingLockChallenge = PendingLockChallenge(locked, onAuthorized)
        }
    }

    fun requireUnlocked(doc: ScannedDocument, onAuthorized: (ScannedDocument) -> Unit) {
        requireAllUnlocked(listOf(doc)) { onAuthorized(doc) }
    }

    fun getFileDisplayName(uri: Uri): String? {
        return try {
            activity.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        } catch (e: Exception) {
            null
        }
    }

    // 1. Google ML Kit Document Scanner Launcher
    val scannerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(result.data) ?: return@rememberLauncherForActivityResult
            scope.launch {
                isBusy = true
                val updatedOrNew: ScannedDocument? = when (pendingScanMode) {
                    ScanModeRequest.ID_CARD -> {
                        val uris = scanResult.pages?.map { it.imageUri }.orEmpty()
                        repository.saveIdCardDocument(uris)
                    }
                    ScanModeRequest.TIMESTAMP -> {
                        scanResult.pdf?.let { pdf ->
                            repository.saveScannedPdf(pdf.uri, pdf.pageCount, "Timestamp", applyTimestamp = true)
                        }
                    }
                    ScanModeRequest.APPEND_TO_DOC -> {
                        val target = targetDocForAppend
                        val uris = scanResult.pages?.map { it.imageUri }.orEmpty()
                        if (target != null && uris.isNotEmpty()) {
                            repository.appendPagesToDocument(target, uris)
                        } else null
                    }
                    ScanModeRequest.DOCUMENT -> {
                        scanResult.pdf?.let { pdf ->
                            repository.saveScannedPdf(pdf.uri, pdf.pageCount, "PDF", applyTimestamp = false)
                        }
                    }
                }
                documents = repository.loadDocuments()
                isBusy = false

                if (updatedOrNew != null) {
                    activeDocument = updatedOrNew
                    snackbarHostState.showSnackbar(s.savedSuccess)
                } else {
                    snackbarHostState.showSnackbar(s.errorGeneric)
                }
            }
        }
    }

    // 2. Gallery Multi-Image Picker Launcher (Import Images / Collage / Append)
    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            isBusy = true
            val resultDoc = when (pendingImageImportMode) {
                ImageImportMode.COLLAGE -> repository.createCollageDocument(uris)
                ImageImportMode.APPEND_TO_DOC -> targetDocForAppend?.let { repository.appendPagesToDocument(it, uris) }
                ImageImportMode.NEW_PDF -> repository.importImagesAsDocument(uris)
            }
            documents = repository.loadDocuments()
            isBusy = false
            if (resultDoc != null) {
                activeDocument = resultDoc
                snackbarHostState.showSnackbar(s.savedSuccess)
            } else {
                snackbarHostState.showSnackbar(s.errorGeneric)
            }
        }
    }

    // 3. System PDF File Picker (Import existing PDF files)
    val pdfPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            isBusy = true
            val imported = repository.importPdfFile(uri, getFileDisplayName(uri))
            documents = repository.loadDocuments()
            isBusy = false
            if (imported != null) {
                activeDocument = imported
                snackbarHostState.showSnackbar(s.savedSuccess)
            } else {
                snackbarHostState.showSnackbar(s.errorGeneric)
            }
        }
    }

    fun launchDocumentScanner(mode: ScanModeRequest, appendTarget: ScannedDocument? = null) {
        pendingScanMode = mode
        targetDocForAppend = appendTarget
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
                scannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener {
                scope.launch { snackbarHostState.showSnackbar(s.errorGeneric) }
            }
    }

    fun launchQrScanner() {
        GmsBarcodeScanning.getClient(activity).startScan()
            .addOnSuccessListener { barcode ->
                barcode.rawValue?.let { qrResultValue = it }
            }
            .addOnFailureListener {
                scope.launch { snackbarHostState.showSnackbar(s.errorGeneric) }
            }
    }

    fun exportWordAndShare(doc: ScannedDocument) {
        scope.launch {
            isBusy = true
            try {
                val text = OcrHelper.extractTextFromPdf(
                    context = activity,
                    pdfFile = File(doc.pdfPath),
                    preferArabic = language == AppLanguage.AR
                )
                val docx = withContext(Dispatchers.IO) {
                    PdfTools.createWordDocx(activity, doc.name, text, emptyFallback = s.ocrEmpty)
                }
                if (!PdfTools.shareFile(
                        activity,
                        docx,
                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                        "${doc.name}.docx"
                    )
                ) {
                    snackbarHostState.showSnackbar(s.errorGeneric)
                }
            } catch (_: Exception) {
                snackbarHostState.showSnackbar(s.errorGeneric)
            } finally {
                isBusy = false
            }
        }
    }

    fun exportExcelAndShare(doc: ScannedDocument) {
        scope.launch {
            isBusy = true
            try {
                val text = OcrHelper.extractTextFromPdf(
                    context = activity,
                    pdfFile = File(doc.pdfPath),
                    preferArabic = language == AppLanguage.AR
                )
                val csv = withContext(Dispatchers.IO) {
                    PdfTools.createExcelCsv(activity, doc.name, text)
                }
                if (!PdfTools.shareFile(activity, csv, "text/csv", "${doc.name}.csv")) {
                    snackbarHostState.showSnackbar(s.errorGeneric)
                }
            } catch (_: Exception) {
                snackbarHostState.showSnackbar(s.errorGeneric)
            } finally {
                isBusy = false
            }
        }
    }

    fun saveDocToGallery(doc: ScannedDocument) {
        scope.launch {
            isBusy = true
            try {
                val count = withContext(Dispatchers.IO) {
                    PdfTools.exportPdfToGalleryImages(activity, File(doc.pdfPath), doc.name)
                }
                snackbarHostState.showSnackbar(if (count > 0) s.gallerySavedSuccess else s.errorGeneric)
            } catch (_: Exception) {
                snackbarHostState.showSnackbar(s.errorGeneric)
            } finally {
                isBusy = false
            }
        }
    }

    fun exportLongImageAndShare(doc: ScannedDocument) {
        scope.launch {
            isBusy = true
            try {
                val file = withContext(Dispatchers.IO) {
                    PdfTools.exportPdfToLongImage(activity, File(doc.pdfPath), doc.name, saveToGallery = true)
                }
                if (file != null) {
                    PdfTools.shareFile(activity, file, "image/jpeg", "${doc.name}_long.jpg")
                } else {
                    snackbarHostState.showSnackbar(s.errorGeneric)
                }
            } catch (_: Exception) {
                snackbarHostState.showSnackbar(s.errorGeneric)
            } finally {
                isBusy = false
            }
        }
    }

    fun saveDocToDownloads(doc: ScannedDocument) {
        scope.launch {
            isBusy = true
            try {
                val ok = withContext(Dispatchers.IO) {
                    PdfTools.exportPdfToDownloads(activity, File(doc.pdfPath), doc.name)
                }
                snackbarHostState.showSnackbar(if (ok) s.downloadsSavedSuccess else s.errorGeneric)
            } catch (_: Exception) {
                snackbarHostState.showSnackbar(s.errorGeneric)
            } finally {
                isBusy = false
            }
        }
    }

    fun executeToolOnDocument(action: ToolAction, doc: ScannedDocument) {
        if (action == ToolAction.LOCK_DOC) {
            // PinDialog itself requires verifying the current PIN before unlocking or changing PIN.
            docForPinSetup = doc
            return
        }
        requireUnlocked(doc) { authorized ->
            when (action) {
                ToolAction.EXTRACT_TEXT -> scope.launch {
                    isBusy = true
                    try {
                        val text = OcrHelper.extractTextFromPdf(
                            context = activity,
                            pdfFile = File(authorized.pdfPath),
                            preferArabic = language == AppLanguage.AR
                        )
                        quickOcrResult = text.ifBlank { s.ocrEmpty }
                    } catch (_: Exception) {
                        snackbarHostState.showSnackbar(s.errorGeneric)
                    } finally {
                        isBusy = false
                    }
                }
                ToolAction.TO_WORD -> exportWordAndShare(authorized)
                ToolAction.TO_EXCEL -> exportExcelAndShare(authorized)
                ToolAction.PDF_TO_IMAGES -> saveDocToGallery(authorized)
                ToolAction.PDF_TO_LONG_IMAGE -> exportLongImageAndShare(authorized)
                ToolAction.SIGN -> docForSignature = authorized
                ToolAction.ADD_WATERMARK -> docForWatermark = authorized
                ToolAction.EXTRACT_PAGES, ToolAction.REORDER_PAGES -> docForPageEditor = authorized
                ToolAction.PRINT -> PdfTools.printPdf(activity, File(authorized.pdfPath), authorized.name)
                else -> activeDocument = authorized
            }
        }
    }

    fun handleToolAction(action: ToolAction) {
        when (action) {
            ToolAction.SMART_SCAN -> launchDocumentScanner(ScanModeRequest.DOCUMENT)
            ToolAction.ID_CARDS -> launchDocumentScanner(ScanModeRequest.ID_CARD)
            ToolAction.TIMESTAMP_SCAN -> launchDocumentScanner(ScanModeRequest.TIMESTAMP)
            ToolAction.COLLAGE -> {
                pendingImageImportMode = ImageImportMode.COLLAGE
                imagePickerLauncher.launch("image/*")
            }
            ToolAction.IMPORT_IMAGES -> {
                pendingImageImportMode = ImageImportMode.NEW_PDF
                imagePickerLauncher.launch("image/*")
            }
            ToolAction.IMPORT_FILES -> pdfPickerLauncher.launch(arrayOf("application/pdf"))
            ToolAction.MERGE_FILES -> {
                if (documents.size < 2) {
                    scope.launch { snackbarHostState.showSnackbar(s.selectTwoDocs) }
                } else {
                    selectedTab = 1
                }
            }
            ToolAction.SCAN_QR -> launchQrScanner()
            else -> pendingToolForPicker = action
        }
    }

    val currentDoc = activeDocument
    if (currentDoc != null) {
        PdfViewerScreen(
            document = currentDoc,
            onBack = { activeDocument = null },
            onAddPagesFromCamera = { launchDocumentScanner(ScanModeRequest.APPEND_TO_DOC, it) },
            onAddPagesFromGallery = {
                targetDocForAppend = it
                pendingImageImportMode = ImageImportMode.APPEND_TO_DOC
                imagePickerLauncher.launch("image/*")
            },
            onRenameDocument = { doc, newName ->
                scope.launch {
                    documents = repository.renameDocument(doc.id, newName)
                    activeDocument = documents.find { it.id == doc.id }
                }
            },
            onUpdateTags = { doc, tags ->
                scope.launch {
                    documents = repository.updateDocumentTags(doc.id, tags)
                    activeDocument = documents.find { it.id == doc.id }
                }
            },
            onSignDocument = { doc, sigBmp, pageIdx ->
                scope.launch {
                    isBusy = true
                    val signed = repository.saveSignedDocument(doc, sigBmp, pageIdx)
                    sigBmp.recycle()
                    documents = repository.loadDocuments()
                    isBusy = false
                    if (signed != null) {
                        activeDocument = signed
                        snackbarHostState.showSnackbar(s.savedSuccess)
                    }
                }
            },
            onApplyWatermark = { doc, wm ->
                scope.launch {
                    isBusy = true
                    val wmDoc = repository.saveWatermarkedDocument(doc, wm)
                    documents = repository.loadDocuments()
                    isBusy = false
                    if (wmDoc != null) {
                        activeDocument = wmDoc
                        snackbarHostState.showSnackbar(s.savedSuccess)
                    }
                }
            },
            onSavePageOrder = { doc, indices, asNewCopy ->
                scope.launch {
                    isBusy = true
                    val edited = repository.saveEditedPagesDocument(doc, indices, asNewCopy)
                    documents = repository.loadDocuments()
                    isBusy = false
                    if (edited != null) {
                        activeDocument = edited
                        snackbarHostState.showSnackbar(s.savedSuccess)
                    }
                }
            },
            onUpdatePin = { doc, pin ->
                scope.launch {
                    documents = repository.updateDocumentPin(doc.id, pin)
                    activeDocument = documents.find { it.id == doc.id }
                    snackbarHostState.showSnackbar(if (pin == null) s.pinRemoved else s.savedSuccess)
                }
            },
            onOpenShareSheet = { shareSheetDoc = it },
            onExportWord = { exportWordAndShare(it) },
            onExportExcel = { exportExcelAndShare(it) },
            onSaveToGallery = { saveDocToGallery(it) },
            onExportLongImage = { exportLongImageAndShare(it) },
            onSaveToDownloads = { saveDocToDownloads(it) },
            onDeleteDocument = { doc ->
                scope.launch {
                    documents = repository.deleteDocuments(setOf(doc.id))
                    activeDocument = null
                }
            }
        )
    } else {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            floatingActionButton = {
                if (selectedTab != 3) {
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
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        icon = { Icon(Icons.Default.Home, contentDescription = s.navHome) },
                        label = { Text(s.navHome) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        icon = { Icon(Icons.Default.Folder, contentDescription = s.navFiles) },
                        label = { Text(s.navFiles) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 2,
                        onClick = { selectedTab = 2 },
                        icon = { Icon(Icons.Default.Apps, contentDescription = s.navTools) },
                        label = { Text(s.navTools) }
                    )
                    NavigationBarItem(
                        selected = selectedTab == 3,
                        onClick = { selectedTab = 3 },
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
                if (isBusy) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())

                Box(modifier = Modifier.weight(1f)) {
                    when (selectedTab) {
                        0 -> HomeTab(
                            documents = documents,
                            currentLanguage = language,
                            onCycleLanguage = {
                                val list = AppLanguage.entries
                                val next = list[(list.indexOf(language) + 1) % list.size]
                                onLanguageChange(next)
                            },
                            onSmartScan = { launchDocumentScanner(ScanModeRequest.DOCUMENT) },
                            onOpenToolsTab = { selectedTab = 2 },
                            onOpenFilesTab = { selectedTab = 1 },
                            onImportImages = { handleToolAction(ToolAction.IMPORT_IMAGES) },
                            onImportFiles = { handleToolAction(ToolAction.IMPORT_FILES) },
                            onScanIdCard = { handleToolAction(ToolAction.ID_CARDS) },
                            onQuickOcr = { handleToolAction(ToolAction.EXTRACT_TEXT) },
                            onScanQr = { handleToolAction(ToolAction.SCAN_QR) },
                            onOpenDocument = { doc -> requireUnlocked(doc) { activeDocument = it } },
                            onShareDocument = { doc -> requireUnlocked(doc) { shareSheetDoc = it } },
                            onExportWord = { doc -> requireUnlocked(doc) { exportWordAndShare(it) } }
                        )

                        1 -> FilesTab(
                            documents = documents,
                            folders = folders,
                            onImportFiles = { handleToolAction(ToolAction.IMPORT_FILES) },
                            onImportImages = { handleToolAction(ToolAction.IMPORT_IMAGES) },
                            onCreateFolder = { name ->
                                scope.launch { folders = repository.createFolder(name) }
                            },
                            onOpenDocument = { doc -> requireUnlocked(doc) { activeDocument = it } },
                            onShareDocument = { doc -> requireUnlocked(doc) { shareSheetDoc = it } },
                            onRenameDocument = { doc, newName ->
                                requireUnlocked(doc) { authorized ->
                                    scope.launch { documents = repository.renameDocument(authorized.id, newName) }
                                }
                            },
                            onDeleteDocuments = { ids ->
                                val targets = documents.filter { ids.contains(it.id) }
                                requireAllUnlocked(targets) {
                                    scope.launch { documents = repository.deleteDocuments(ids) }
                                }
                            },
                            onMoveToFolder = { ids, folderId ->
                                val targets = documents.filter { ids.contains(it.id) }
                                requireAllUnlocked(targets) {
                                    scope.launch { documents = repository.moveDocumentsToFolder(ids, folderId) }
                                }
                            },
                            onMergeDocuments = { docsToMerge, name ->
                                requireAllUnlocked(docsToMerge) {
                                    scope.launch {
                                        isBusy = true
                                        val merged = repository.mergeDocuments(docsToMerge, name)
                                        documents = repository.loadDocuments()
                                        isBusy = false
                                        if (merged != null) {
                                            activeDocument = merged
                                            snackbarHostState.showSnackbar(s.savedSuccess)
                                        }
                                    }
                                }
                            }
                        )

                        2 -> ToolsTab(onToolClick = { handleToolAction(it) })

                        3 -> MeTab(
                            documents = documents,
                            currentLanguage = language,
                            currentTheme = themeMode,
                            onSelectLanguage = onLanguageChange,
                            onSelectTheme = onThemeChange,
                            onPrintQuick = { handleToolAction(ToolAction.PRINT) }
                        )
                    }
                }
            }
        }
    }

    // Global Smart Share Sheet
    shareSheetDoc?.let { doc ->
        SmartShareBottomSheet(
            document = doc,
            onDismiss = { shareSheetDoc = null },
            onSharePdf = { PdfTools.sharePdf(activity, File(doc.pdfPath), doc.name) },
            onShareImages = {
                scope.launch {
                    isBusy = true
                    withContext(Dispatchers.IO) { PdfTools.sharePdfAsImages(activity, File(doc.pdfPath), doc.name) }
                    isBusy = false
                }
            },
            onShareLongImage = { exportLongImageAndShare(doc) },
            onShareWord = { exportWordAndShare(doc) },
            onShareExcel = { exportExcelAndShare(doc) },
            onSaveDownloads = { saveDocToDownloads(doc) }
        )
    }

    // Centralized PIN verification for ANY gated action (single or multi-select batch)
    pendingLockChallenge?.let { challenge ->
        val docToVerify = challenge.currentDoc
        PinDialog(
            docId = docToVerify.id,
            isSettingNewPin = false,
            storedPinHash = docToVerify.pinHash,
            documentName = docToVerify.name,
            onDismiss = { pendingLockChallenge = null },
            onSuccess = {
                val next = challenge.advanceOrFinish()
                pendingLockChallenge = next
                if (next == null) {
                    challenge.onAllUnlocked()
                }
            }
        )
    }

    // Document picker when launching a document tool from ToolsTab
    pendingToolForPicker?.let { action ->
        DocumentPickerDialog(
            title = s.selectDocument,
            documents = documents,
            onDismiss = { pendingToolForPicker = null },
            onPicked = { picked ->
                pendingToolForPicker = null
                executeToolOnDocument(action, picked)
            }
        )
    }

    docForWatermark?.let { doc ->
        WatermarkDialog(
            onDismiss = { docForWatermark = null },
            onApply = { wm ->
                docForWatermark = null
                scope.launch {
                    isBusy = true
                    val res = repository.saveWatermarkedDocument(doc, wm)
                    documents = repository.loadDocuments()
                    isBusy = false
                    if (res != null) activeDocument = res
                }
            }
        )
    }

    docForSignature?.let { doc ->
        SignatureDialog(
            onDismiss = { docForSignature = null },
            onSignatureConfirmed = { bmp ->
                docForSignature = null
                scope.launch {
                    isBusy = true
                    val res = repository.saveSignedDocument(doc, bmp, (doc.pageCount - 1).coerceAtLeast(0))
                    bmp.recycle()
                    documents = repository.loadDocuments()
                    isBusy = false
                    if (res != null) activeDocument = res
                }
            }
        )
    }

    docForPageEditor?.let { doc ->
        PageEditorDialog(
            pageCount = doc.pageCount.coerceAtLeast(1),
            onDismiss = { docForPageEditor = null },
            onSaveOrder = { order ->
                docForPageEditor = null
                scope.launch {
                    isBusy = true
                    val res = repository.saveEditedPagesDocument(doc, order, asNewCopy = false)
                    documents = repository.loadDocuments()
                    isBusy = false
                    if (res != null) activeDocument = res
                }
            },
            onExtractPages = { picked ->
                docForPageEditor = null
                scope.launch {
                    isBusy = true
                    val res = repository.saveEditedPagesDocument(doc, picked, asNewCopy = true)
                    documents = repository.loadDocuments()
                    isBusy = false
                    if (res != null) activeDocument = res
                }
            }
        )
    }

    docForPinSetup?.let { doc ->
        PinDialog(
            docId = doc.id,
            isSettingNewPin = true,
            storedPinHash = doc.pinHash,
            documentName = doc.name,
            onDismiss = { docForPinSetup = null },
            onSuccess = { newPin ->
                docForPinSetup = null
                scope.launch {
                    documents = repository.updateDocumentPin(doc.id, newPin)
                    snackbarHostState.showSnackbar(if (newPin == null) s.pinRemoved else s.savedSuccess)
                }
            }
        )
    }

    quickOcrResult?.let { text ->
        AlertDialog(
            onDismissRequest = { quickOcrResult = null },
            title = { Text(s.ocrTitle) },
            text = {
                Column(modifier = Modifier.fillMaxWidth().height(260.dp).verticalScroll(rememberScrollState())) {
                    Text(text)
                }
            },
            confirmButton = {
                Button(onClick = {
                    val cb = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cb.setPrimaryClip(ClipData.newPlainText("BestScan OCR", text))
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
                        activity.startActivity(Intent.createChooser(send, s.share))
                    }) { Text(s.share) }
                    TextButton(onClick = { quickOcrResult = null }) { Text(s.close) }
                }
            }
        )
    }

    qrResultValue?.let { value ->
        QrResultDialog(rawValue = value, onDismiss = { qrResultValue = null })
    }
}
