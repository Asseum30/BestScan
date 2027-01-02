package com.bestscan.app.ui.screens

import android.content.Intent
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.BrandingWatermark
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Brush
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FilterBAndW
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.Title
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.LocalAppLanguage
import com.bestscan.app.i18n.LocalAppStrings
import com.bestscan.app.util.ClipboardHelper
import com.bestscan.app.util.DrawStroke
import com.bestscan.app.util.ImageEditorUtils
import com.bestscan.app.util.NormalizedCropRect
import com.bestscan.app.util.OcrHelper
import com.bestscan.app.util.PdfTools
import com.bestscan.app.util.ScanFilter
import com.bestscan.app.util.StudioPageState
import com.bestscan.app.util.TextOverlay
import com.bestscan.app.viewmodel.StudioSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class StudioBottomTab {
    IMAGES,
    MARKUP,
    PAGE
}

private enum class ActiveSubTool {
    NONE,
    FILTER,
    CROP,
    BRUSH,
    SMART_ERASE
}

/**
 * Session-state-hoisted Post-Scan & Document Studio Editor:
 * - All draft edits (pages, order, deletions, crops, filters, rotation, strokes, overlays,
 *   signature, watermark, page titles, document title) live in [StudioSession] inside the ViewModel
 *   so edits survive rotation, backgrounding, PIN re-lock, and process death cleanly.
 * - Common exit handler for system Back, back gesture, and Close button: dismisses open dialogs
 *   or active tools first, confirms before discarding unsaved scans or modified existing documents,
 *   and closes unchanged existing documents directly.
 * - Surfaces actionable localized errors + Retry directly inside Studio without closing the draft.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PostScanEditorScreen(
    session: StudioSession,
    isSaving: Boolean = false,
    errorMessage: String? = null,
    onDismissError: () -> Unit = {},
    onRetrySave: () -> Unit = {},
    onUpdatePage: (index: Int, transform: (StudioPageState) -> StudioPageState) -> Unit,
    onApplySignature: (index: Int, bitmap: Bitmap) -> Unit,
    onSelectPage: (index: Int) -> Unit,
    onDeletePage: (index: Int) -> Unit,
    onUpdateTitle: (newTitle: String) -> Unit,
    onConfirmDiscard: () -> Unit,
    onRetake: (pageIndex: Int) -> Unit,
    onComplete: (shareAfterSave: Boolean) -> Unit
) {
    val s = LocalAppStrings.current
    val currentAppLanguage = LocalAppLanguage.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val pages = session.pages
    val safeIndex = session.safeSelectedIndex
    val currentPage = pages.getOrNull(safeIndex)
    val docTitle = session.currentTitle

    // Ephemeral UI chrome states (tool selection & open modals; never hold committed edits)
    var selectedTab by remember { mutableStateOf(StudioBottomTab.IMAGES) }
    var activeSubTool by remember { mutableStateOf(ActiveSubTool.NONE) }
    var brushColor by remember { mutableStateOf(Color(0xFFEF4444)) }
    var brushWidthFraction by remember { mutableFloatStateOf(0.018f) }
    val activeStrokePoints = remember { mutableStateListOf<Pair<Float, Float>>() }
    var draftCrop by remember(currentPage?.id) { mutableStateOf(currentPage?.cropRect ?: NormalizedCropRect()) }

    // Modal dialogs
    var showDiscardConfirmDialog by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameInput by remember(docTitle) { mutableStateOf(docTitle) }
    var showSignatureDialog by remember { mutableStateOf(false) }
    var showWatermarkDialog by remember { mutableStateOf(false) }
    var showAddTextDialog by remember { mutableStateOf(false) }
    var addTextInput by remember { mutableStateOf("") }
    var addTextColor by remember { mutableStateOf(Color(0xFF0F172A)) }
    var showPageTitleDialog by remember { mutableStateOf(false) }
    var pageTitleInput by remember { mutableStateOf("") }
    var isRunningOcr by remember { mutableStateOf(false) }
    var ocrResultText by remember { mutableStateOf<String?>(null) }

    // Preview bitmap rendered off main thread from the ViewModel-backed StudioPageState
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isRenderingPreview by remember { mutableStateOf(false) }

    LaunchedEffect(
        currentPage?.id,
        currentPage?.sourceFile?.absolutePath,
        currentPage?.filter,
        currentPage?.rotationDegrees,
        currentPage?.cropRect,
        currentPage?.strokes,
        currentPage?.textOverlays,
        currentPage?.signatureBitmap,
        currentPage?.signatureFilePath,
        currentPage?.watermarkText,
        currentPage?.pageTitle
    ) {
        val page = currentPage ?: return@LaunchedEffect
        isRenderingPreview = true
        val rendered = withContext(Dispatchers.IO) {
            ImageEditorUtils.renderPageBitmap(page, maxDimension = 1280, includeAnnotations = true)
        }
        // Never recycle the previous Compose-drawn bitmap synchronously; Android RenderThread
        // may still hold a display-list reference for the outgoing frame. Dropping the reference
        // allows ART GC to reclaim it safely once drawing finishes.
        previewBitmap = rendered
        isRenderingPreview = false
    }

    DisposableEffect(Unit) {
        onDispose {
            previewBitmap = null
        }
    }

    val latestSession by androidx.compose.runtime.rememberUpdatedState(session)
    val latestIsSaving by androidx.compose.runtime.rememberUpdatedState(isSaving)
    val latestOnConfirmDiscard by androidx.compose.runtime.rememberUpdatedState(onConfirmDiscard)

    // Unified exit handler for Close (X), system Back button, and Back gesture
    fun handleExitRequest() {
        if (latestIsSaving) return
        when {
            showDiscardConfirmDialog -> showDiscardConfirmDialog = false
            showRenameDialog -> showRenameDialog = false
            showSignatureDialog -> showSignatureDialog = false
            showWatermarkDialog -> showWatermarkDialog = false
            showAddTextDialog -> showAddTextDialog = false
            showPageTitleDialog -> showPageTitleDialog = false
            ocrResultText != null -> ocrResultText = null
            activeSubTool != ActiveSubTool.NONE -> activeSubTool = ActiveSubTool.NONE
            latestSession.needsDiscardConfirmation -> showDiscardConfirmDialog = true
            else -> latestOnConfirmDiscard()
        }
    }

    BackHandler { handleExitRequest() }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(
                        enabled = !isSaving,
                        onClick = { handleExitRequest() }
                    ) {
                        Icon(Icons.Default.Close, contentDescription = s.close)
                    }
                },
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable(enabled = !isSaving) {
                            renameInput = docTitle
                            showRenameDialog = true
                        }
                    ) {
                        Text(
                            text = docTitle.ifBlank { s.studioTitle },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(Icons.Default.Edit, contentDescription = s.rename, modifier = Modifier.size(16.dp))
                    }
                },
                actions = {
                    IconButton(
                        enabled = !isSaving && pages.isNotEmpty(),
                        onClick = { onComplete(true) }
                    ) {
                        Icon(Icons.Default.Share, contentDescription = s.share)
                    }
                    Button(
                        enabled = !isSaving && pages.isNotEmpty(),
                        onClick = { onComplete(false) },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier.padding(end = 8.dp)
                    ) {
                        if (isSaving) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                        } else {
                            Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(s.studioDone)
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        bottomBar = {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 4.dp
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // Contextual Sub-Tool Control Strip (Filter / Crop / Brush / Smart Erase)
                    when (activeSubTool) {
                        ActiveSubTool.FILTER -> {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState())
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val currentFilter = currentPage?.filter ?: ScanFilter.ORIGINAL
                                listOf(
                                    ScanFilter.ORIGINAL to s.studioFilterOriginal,
                                    ScanFilter.MAGIC to s.studioFilterMagic,
                                    ScanFilter.BLACK_WHITE to s.studioFilterBw,
                                    ScanFilter.GRAYSCALE to s.studioFilterGray,
                                    ScanFilter.ENHANCE to s.studioFilterEnhance
                                ).forEach { (filter, label) ->
                                    FilterChip(
                                        selected = currentFilter == filter,
                                        enabled = !isSaving,
                                        onClick = { onUpdatePage(safeIndex) { it.copy(filter = filter) } },
                                        label = { Text(label) }
                                    )
                                }
                            }
                            HorizontalDivider()
                        }

                        ActiveSubTool.CROP -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(s.studioCrop, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        TextButton(
                                            enabled = !isSaving,
                                            onClick = { draftCrop = NormalizedCropRect() }
                                        ) {
                                            Text(s.studioReset)
                                        }
                                        Button(
                                            enabled = !isSaving,
                                            onClick = {
                                                onUpdatePage(safeIndex) { it.copy(cropRect = draftCrop.clamped()) }
                                                activeSubTool = ActiveSubTool.NONE
                                            }
                                        ) {
                                            Text(s.studioApply)
                                        }
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text("L/R", style = MaterialTheme.typography.labelSmall)
                                    Slider(
                                        value = draftCrop.left,
                                        onValueChange = { v -> draftCrop = draftCrop.copy(left = v.coerceIn(0f, draftCrop.right - 0.15f)) },
                                        valueRange = 0f..0.45f,
                                        enabled = !isSaving,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Slider(
                                        value = 1f - draftCrop.right,
                                        onValueChange = { v -> draftCrop = draftCrop.copy(right = (1f - v).coerceIn(draftCrop.left + 0.15f, 1f)) },
                                        valueRange = 0f..0.45f,
                                        enabled = !isSaving,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text("T/B", style = MaterialTheme.typography.labelSmall)
                                    Slider(
                                        value = draftCrop.top,
                                        onValueChange = { v -> draftCrop = draftCrop.copy(top = v.coerceIn(0f, draftCrop.bottom - 0.15f)) },
                                        valueRange = 0f..0.45f,
                                        enabled = !isSaving,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Slider(
                                        value = 1f - draftCrop.bottom,
                                        onValueChange = { v -> draftCrop = draftCrop.copy(bottom = (1f - v).coerceIn(draftCrop.top + 0.15f, 1f)) },
                                        valueRange = 0f..0.45f,
                                        enabled = !isSaving,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                            HorizontalDivider()
                        }

                        ActiveSubTool.BRUSH, ActiveSubTool.SMART_ERASE -> {
                            val isErase = activeSubTool == ActiveSubTool.SMART_ERASE
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (!isErase) {
                                    val colors = listOf(
                                        Color(0xFFEF4444),
                                        Color(0xFF2563EB),
                                        Color(0xFF16A34A),
                                        Color(0xFF0F172A),
                                        Color(0xFFF59E0B)
                                    )
                                    colors.forEach { color ->
                                        Box(
                                            modifier = Modifier
                                                .size(26.dp)
                                                .clip(CircleShape)
                                                .background(color)
                                                .border(
                                                    width = if (brushColor == color) 2.5.dp else 1.dp,
                                                    color = if (brushColor == color) MaterialTheme.colorScheme.primary else Color.White,
                                                    shape = CircleShape
                                                )
                                                .clickable(enabled = !isSaving) { brushColor = color }
                                        )
                                    }
                                } else {
                                    Text(
                                        text = s.studioSmartErase,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                                Slider(
                                    value = brushWidthFraction,
                                    onValueChange = { brushWidthFraction = it },
                                    valueRange = 0.008f..0.055f,
                                    enabled = !isSaving,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    enabled = !isSaving && currentPage?.strokes?.isNotEmpty() == true,
                                    onClick = {
                                        onUpdatePage(safeIndex) { it.copy(strokes = it.strokes.dropLast(1)) }
                                    }
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = s.studioUndo)
                                }
                                TextButton(onClick = { activeSubTool = ActiveSubTool.NONE }) {
                                    Text(s.studioDone)
                                }
                            }
                            HorizontalDivider()
                        }

                        ActiveSubTool.NONE -> Unit
                    }

                    // Active Tab Tool Icons Row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        when (selectedTab) {
                            StudioBottomTab.IMAGES -> {
                                StudioToolAction(
                                    icon = Icons.Default.Crop,
                                    label = s.studioCrop,
                                    selected = activeSubTool == ActiveSubTool.CROP,
                                    enabled = !isSaving
                                ) {
                                    if (activeSubTool == ActiveSubTool.CROP) {
                                        activeSubTool = ActiveSubTool.NONE
                                    } else {
                                        draftCrop = currentPage?.cropRect ?: NormalizedCropRect()
                                        activeSubTool = ActiveSubTool.CROP
                                    }
                                }
                                StudioToolAction(
                                    icon = Icons.Default.FilterBAndW,
                                    label = s.studioFilter,
                                    selected = activeSubTool == ActiveSubTool.FILTER,
                                    enabled = !isSaving
                                ) {
                                    activeSubTool = if (activeSubTool == ActiveSubTool.FILTER) {
                                        ActiveSubTool.NONE
                                    } else {
                                        ActiveSubTool.FILTER
                                    }
                                }
                                StudioToolAction(
                                    icon = Icons.AutoMirrored.Filled.RotateRight,
                                    label = s.studioRotate,
                                    enabled = !isSaving
                                ) {
                                    onUpdatePage(safeIndex) { it.copy(rotationDegrees = (it.rotationDegrees + 90) % 360) }
                                }
                                StudioToolAction(
                                    icon = Icons.Default.TextFields,
                                    label = s.studioEditText,
                                    enabled = !isSaving
                                ) {
                                    val page = currentPage ?: return@StudioToolAction
                                    scope.launch {
                                        isRunningOcr = true
                                        try {
                                            val bmp = withContext(Dispatchers.IO) {
                                                ImageEditorUtils.renderPageBitmap(page, maxDimension = 1800, includeAnnotations = true)
                                            }
                                            if (bmp != null) {
                                                try {
                                                    val text = OcrHelper.extractTextFromBitmap(
                                                        context = context,
                                                        bitmap = bmp,
                                                        preferArabic = currentAppLanguage == AppLanguage.AR
                                                    )
                                                    ocrResultText = text.ifBlank { s.ocrEmpty }
                                                } finally {
                                                    bmp.recycle()
                                                }
                                            } else {
                                                ocrResultText = s.ocrEmpty
                                            }
                                        } catch (ce: CancellationException) {
                                            throw ce
                                        } catch (_: Exception) {
                                            ocrResultText = s.errorGeneric
                                        } finally {
                                            isRunningOcr = false
                                        }
                                    }
                                }
                                StudioToolAction(
                                    icon = Icons.Default.CleaningServices,
                                    label = s.studioSmartErase,
                                    selected = activeSubTool == ActiveSubTool.SMART_ERASE,
                                    enabled = !isSaving
                                ) {
                                    activeSubTool = if (activeSubTool == ActiveSubTool.SMART_ERASE) {
                                        ActiveSubTool.NONE
                                    } else {
                                        ActiveSubTool.SMART_ERASE
                                    }
                                }
                                if (session.canRetake) {
                                    StudioToolAction(
                                        icon = Icons.Default.CameraAlt,
                                        label = s.studioRetake,
                                        enabled = !isSaving
                                    ) {
                                        onRetake(safeIndex)
                                    }
                                }
                            }

                            StudioBottomTab.MARKUP -> {
                                StudioToolAction(
                                    icon = Icons.Default.Draw,
                                    label = s.sign,
                                    enabled = !isSaving
                                ) {
                                    showSignatureDialog = true
                                }
                                StudioToolAction(
                                    icon = Icons.Default.TextFields,
                                    label = s.studioAddText,
                                    enabled = !isSaving
                                ) {
                                    addTextInput = ""
                                    showAddTextDialog = true
                                }
                                StudioToolAction(
                                    icon = Icons.Default.Brush,
                                    label = s.studioBrush,
                                    selected = activeSubTool == ActiveSubTool.BRUSH,
                                    enabled = !isSaving
                                ) {
                                    activeSubTool = if (activeSubTool == ActiveSubTool.BRUSH) {
                                        ActiveSubTool.NONE
                                    } else {
                                        ActiveSubTool.BRUSH
                                    }
                                }
                                StudioToolAction(
                                    icon = Icons.AutoMirrored.Filled.BrandingWatermark,
                                    label = s.addWatermark,
                                    enabled = !isSaving
                                ) {
                                    showWatermarkDialog = true
                                }
                                StudioToolAction(
                                    icon = Icons.Default.Title,
                                    label = s.studioPageTitle,
                                    enabled = !isSaving
                                ) {
                                    pageTitleInput = currentPage?.pageTitle.orEmpty()
                                    showPageTitleDialog = true
                                }
                            }

                            StudioBottomTab.PAGE -> {
                                StudioToolAction(
                                    icon = Icons.Default.Title,
                                    label = s.studioPageTitle,
                                    enabled = !isSaving
                                ) {
                                    pageTitleInput = currentPage?.pageTitle.orEmpty()
                                    showPageTitleDialog = true
                                }
                                StudioToolAction(
                                    icon = Icons.AutoMirrored.Filled.RotateRight,
                                    label = s.studioRotate,
                                    enabled = !isSaving
                                ) {
                                    onUpdatePage(safeIndex) { it.copy(rotationDegrees = (it.rotationDegrees + 90) % 360) }
                                }
                                StudioToolAction(
                                    icon = Icons.Default.Edit,
                                    label = s.rename,
                                    enabled = !isSaving
                                ) {
                                    renameInput = docTitle
                                    showRenameDialog = true
                                }
                                if (pages.size > 1) {
                                    StudioToolAction(
                                        icon = Icons.Default.Delete,
                                        label = s.studioDeletePage,
                                        tint = MaterialTheme.colorScheme.error,
                                        enabled = !isSaving
                                    ) {
                                        onDeletePage(safeIndex)
                                    }
                                }
                            }
                        }
                    }

                    // Bottom 3 Tabs: Images | Markup | Page
                    TabRow(
                        selectedTabIndex = selectedTab.ordinal,
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        Tab(
                            selected = selectedTab == StudioBottomTab.IMAGES,
                            onClick = { selectedTab = StudioBottomTab.IMAGES },
                            text = { Text(s.studioTabImages, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                        Tab(
                            selected = selectedTab == StudioBottomTab.MARKUP,
                            onClick = { selectedTab = StudioBottomTab.MARKUP },
                            text = { Text(s.studioTabMarkup, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                        Tab(
                            selected = selectedTab == StudioBottomTab.PAGE,
                            onClick = { selectedTab = StudioBottomTab.PAGE },
                            text = { Text(s.studioTabPage, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(Color(0xFF0F172A)),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Actionable localized error banner rendered directly inside Studio
            if (!errorMessage.isNullOrBlank()) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer
                    )
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            enabled = !isSaving,
                            onClick = onRetrySave
                        ) {
                            Text(
                                text = s.retry,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        IconButton(
                            onClick = onDismissError,
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = s.dismiss,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(14.dp),
                contentAlignment = Alignment.Center
            ) {
                val bmp = previewBitmap
                if (bmp != null && !bmp.isRecycled) {
                    val aspect = (bmp.width.toFloat() / bmp.height.coerceAtLeast(1)).coerceIn(0.35f, 2.5f)
                    val isDrawingMode = !isSaving && (activeSubTool == ActiveSubTool.BRUSH || activeSubTool == ActiveSubTool.SMART_ERASE)

                    Box(
                        modifier = Modifier
                            .aspectRatio(aspect, matchHeightConstraintsFirst = maxWidth / maxHeight > aspect)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color.White)
                            .pointerInput(isDrawingMode, activeSubTool, brushColor, brushWidthFraction, safeIndex) {
                                if (!isDrawingMode) return@pointerInput
                                detectDragGestures(
                                    onDragStart = { offset ->
                                        activeStrokePoints.clear()
                                        val nx = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                        val ny = (offset.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                        activeStrokePoints.add(nx to ny)
                                    },
                                    onDrag = { change, _ ->
                                        change.consume()
                                        val nx = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                        val ny = (change.position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                        activeStrokePoints.add(nx to ny)
                                    },
                                    onDragEnd = {
                                        if (activeStrokePoints.isNotEmpty()) {
                                            val newStroke = DrawStroke(
                                                points = activeStrokePoints.toList(),
                                                colorArgb = brushColor.toArgb(),
                                                widthFraction = brushWidthFraction,
                                                isEraser = activeSubTool == ActiveSubTool.SMART_ERASE
                                            )
                                            onUpdatePage(safeIndex) { it.copy(strokes = it.strokes + newStroke) }
                                            activeStrokePoints.clear()
                                        }
                                    },
                                    onDragCancel = {
                                        activeStrokePoints.clear()
                                    }
                                )
                            }
                    ) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "${safeIndex + 1}/${pages.size}",
                            contentScale = ContentScale.FillBounds,
                            modifier = Modifier.fillMaxSize()
                        )

                        // Live Brush / Smart Erase stroke preview overlay
                        if (activeStrokePoints.isNotEmpty()) {
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val minDim = minOf(size.width, size.height)
                                val sw = (brushWidthFraction * minDim).coerceAtLeast(4f)
                                val col = if (activeSubTool == ActiveSubTool.SMART_ERASE) Color.White else brushColor
                                val p = Path()
                                activeStrokePoints.forEachIndexed { idx, (nx, ny) ->
                                    val px = nx * size.width
                                    val py = ny * size.height
                                    if (idx == 0) p.moveTo(px, py) else p.lineTo(px, py)
                                }
                                drawPath(
                                    path = p,
                                    color = col,
                                    style = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
                                )
                            }
                        }

                        // Crop rectangle visual guide overlay
                        if (activeSubTool == ActiveSubTool.CROP) {
                            Canvas(modifier = Modifier.fillMaxSize()) {
                                val c = draftCrop.clamped()
                                val leftPx = c.left * size.width
                                val topPx = c.top * size.height
                                val rectW = (c.right - c.left) * size.width
                                val rectH = (c.bottom - c.top) * size.height
                                val scrim = Color.Black.copy(alpha = 0.45f)
                                drawRect(scrim, Offset.Zero, Size(size.width, topPx))
                                drawRect(scrim, Offset(0f, topPx + rectH), Size(size.width, size.height - (topPx + rectH)))
                                drawRect(scrim, Offset(0f, topPx), Size(leftPx, rectH))
                                drawRect(scrim, Offset(leftPx + rectW, topPx), Size(size.width - (leftPx + rectW), rectH))
                                drawRect(
                                    color = Color(0xFF10B981),
                                    topLeft = Offset(leftPx, topPx),
                                    size = Size(rectW, rectH),
                                    style = Stroke(width = 3.dp.toPx())
                                )
                            }
                        }
                    }
                } else {
                    CircularProgressIndicator(color = Color.White)
                }

                if (isRenderingPreview && bmp != null) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .size(20.dp),
                        strokeWidth = 2.dp,
                        color = Color.White
                    )
                }
            }

            // Multi-page switcher bar
            if (pages.size > 1) {
                Row(
                    modifier = Modifier
                        .padding(bottom = 8.dp)
                        .clip(RoundedCornerShape(20.dp))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 8.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        enabled = !isSaving && safeIndex > 0,
                        onClick = { onSelectPage((safeIndex - 1).coerceAtLeast(0)) },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                            contentDescription = null,
                            tint = Color.White
                        )
                    }
                    Text(
                        text = "${safeIndex + 1} / ${pages.size}",
                        color = Color.White,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(horizontal = 8.dp)
                    )
                    IconButton(
                        enabled = !isSaving && safeIndex < pages.lastIndex,
                        onClick = { onSelectPage((safeIndex + 1).coerceAtMost(pages.lastIndex)) },
                        modifier = Modifier.size(34.dp)
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = Color.White
                        )
                    }
                }
            }
        }
    }

    if (showDiscardConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showDiscardConfirmDialog = false },
            title = { Text(s.studioDiscardTitle) },
            text = {
                Text(
                    if (session.editingExistingDocId == null) {
                        s.studioDiscardScanBody
                    } else {
                        s.studioDiscardEditBody
                    }
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    onClick = {
                        showDiscardConfirmDialog = false
                        onConfirmDiscard()
                    }
                ) {
                    Text(s.studioDiscard)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDiscardConfirmDialog = false }) {
                    Text(s.studioContinueEditing)
                }
            }
        )
    }

    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text(s.renameTitle) },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    label = { Text(s.newNameLabel) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    if (renameInput.isNotBlank()) onUpdateTitle(renameInput.trim())
                    showRenameDialog = false
                }) { Text(s.save) }
            },
            dismissButton = {
                TextButton(onClick = { showRenameDialog = false }) { Text(s.cancel) }
            }
        )
    }

    if (showSignatureDialog) {
        SignatureDialog(
            onDismiss = { showSignatureDialog = false },
            onSignatureConfirmed = { bmp ->
                showSignatureDialog = false
                onApplySignature(safeIndex, bmp)
            }
        )
    }

    if (showWatermarkDialog) {
        WatermarkDialog(
            onDismiss = { showWatermarkDialog = false },
            onApply = { wm ->
                showWatermarkDialog = false
                onUpdatePage(safeIndex) { it.copy(watermarkText = wm) }
            }
        )
    }

    if (showAddTextDialog) {
        AlertDialog(
            onDismissRequest = { showAddTextDialog = false },
            title = { Text(s.studioAddText) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = addTextInput,
                        onValueChange = { addTextInput = it },
                        placeholder = { Text(s.studioAddTextHint) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        listOf(
                            Color(0xFF0F172A),
                            Color(0xFFEF4444),
                            Color(0xFF2563EB),
                            Color(0xFF16A34A)
                        ).forEach { col ->
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(col)
                                    .border(
                                        width = if (addTextColor == col) 3.dp else 1.dp,
                                        color = if (addTextColor == col) MaterialTheme.colorScheme.primary else Color.LightGray,
                                        shape = CircleShape
                                    )
                                    .clickable { addTextColor = col }
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = addTextInput.isNotBlank(),
                    onClick = {
                        val existingCount = currentPage?.textOverlays?.size ?: 0
                        val yPos = (0.22f + existingCount * 0.12f).coerceAtMost(0.82f)
                        onUpdatePage(safeIndex) {
                            it.copy(
                                textOverlays = it.textOverlays + TextOverlay(
                                    text = addTextInput.trim(),
                                    xFraction = 0.5f,
                                    yFraction = yPos,
                                    colorArgb = addTextColor.toArgb()
                                )
                            )
                        }
                        showAddTextDialog = false
                    }
                ) { Text(s.save) }
            },
            dismissButton = {
                TextButton(onClick = { showAddTextDialog = false }) { Text(s.cancel) }
            }
        )
    }

    if (showPageTitleDialog) {
        AlertDialog(
            onDismissRequest = { showPageTitleDialog = false },
            title = { Text(s.studioPageTitle) },
            text = {
                OutlinedTextField(
                    value = pageTitleInput,
                    onValueChange = { pageTitleInput = it },
                    placeholder = { Text(s.studioPageTitleHint) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    onUpdatePage(safeIndex) { it.copy(pageTitle = pageTitleInput.trim().ifBlank { null }) }
                    showPageTitleDialog = false
                }) { Text(s.save) }
            },
            dismissButton = {
                TextButton(onClick = { showPageTitleDialog = false }) { Text(s.cancel) }
            }
        )
    }

    if (isRunningOcr) {
        AlertDialog(
            onDismissRequest = {},
            title = { Text(s.extractText) },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp))
                    Spacer(modifier = Modifier.width(16.dp))
                    Text(s.ocrLoading)
                }
            },
            confirmButton = {}
        )
    }

    ocrResultText?.let { text ->
        var editableText by remember(text) { mutableStateOf(text) }
        AlertDialog(
            onDismissRequest = { ocrResultText = null },
            title = { Text(s.ocrTitle) },
            text = {
                OutlinedTextField(
                    value = editableText,
                    onValueChange = { editableText = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(260.dp)
                )
            },
            confirmButton = {
                Button(onClick = {
                    ClipboardHelper.copyText(
                        context = context,
                        label = "BestScan OCR",
                        text = editableText,
                        isSensitive = true
                    )
                    Toast.makeText(context, s.copiedSuccess, Toast.LENGTH_SHORT).show()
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
                            putExtra(Intent.EXTRA_TEXT, editableText)
                        }
                        if (!PdfTools.safeStartActivity(context, Intent.createChooser(send, s.share))) {
                            Toast.makeText(context, s.errorNoApp, Toast.LENGTH_SHORT).show()
                        }
                    }) { Text(s.share) }
                    TextButton(onClick = { ocrResultText = null }) { Text(s.close) }
                }
            }
        )
    }
}

@Composable
private fun StudioToolAction(
    icon: ImageVector,
    label: String,
    selected: Boolean = false,
    enabled: Boolean = true,
    tint: Color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f) else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = if (enabled) tint else tint.copy(alpha = 0.4f),
            modifier = Modifier.size(22.dp)
        )
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) tint else tint.copy(alpha = 0.4f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
