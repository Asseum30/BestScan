package com.bestscan.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.automirrored.filled.BrandingWatermark
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.ViewDay
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.LocalAppLanguage
import com.bestscan.app.i18n.LocalAppStrings
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.OcrHelper
import com.bestscan.app.util.PdfTools
import kotlinx.coroutines.launch
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfViewerScreen(
    document: ScannedDocument,
    sessionEpoch: Long = 1L,
    onBack: () -> Unit,
    onAddPagesFromCamera: (ScannedDocument) -> Unit,
    onAddPagesFromGallery: (ScannedDocument) -> Unit,
    onRenameDocument: (ScannedDocument, String) -> Unit,
    onUpdateTags: (ScannedDocument, List<String>) -> Unit,
    onSignDocument: (ScannedDocument, Bitmap, Int) -> Unit,
    onApplyWatermark: (ScannedDocument, String) -> Unit,
    onSavePageOrder: (ScannedDocument, List<Int>, Boolean) -> Unit,
    onUpdatePin: (ScannedDocument, String?) -> Unit,
    onOpenShareSheet: (ScannedDocument) -> Unit,
    onExportWord: (ScannedDocument) -> Unit,
    onExportExcel: (ScannedDocument) -> Unit,
    onSaveToGallery: (ScannedDocument) -> Unit,
    onSaveLongImageToGallery: (ScannedDocument) -> Unit,
    onShareLongImage: (ScannedDocument) -> Unit,
    onSaveToDownloads: (ScannedDocument) -> Unit,
    onDeleteDocument: (ScannedDocument) -> Unit,
    onOpenStudioEditor: (ScannedDocument) -> Unit = {}
) {
    val s = LocalAppStrings.current
    val currentAppLanguage = LocalAppLanguage.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val pageLoader = remember(document.id, document.pdfPath, document.pageCount, document.isLocked) {
        com.bestscan.app.util.PdfPageLoader(context, File(document.pdfPath))
    }
    var loadState by remember(pageLoader) {
        mutableStateOf<com.bestscan.app.util.PdfLoadState>(com.bestscan.app.util.PdfLoadState.Loading)
    }
    val totalPages = (loadState as? com.bestscan.app.util.PdfLoadState.Ready)?.pageCount ?: 0

    LaunchedEffect(pageLoader) {
        loadState = pageLoader.open()
    }

    var showMoreSheet by remember { mutableStateOf(false) }
    var showSignatureDialog by remember { mutableStateOf(false) }
    var showWatermarkDialog by remember { mutableStateOf(false) }
    var showPageEditorDialog by remember { mutableStateOf(false) }
    var showEditChoiceDialog by remember { mutableStateOf(false) }
    var showPinDialog by remember { mutableStateOf(false) }
    var showTagsDialog by remember { mutableStateOf(false) }
    var showRenameDialog by remember { mutableStateOf(false) }
    var renameInput by remember(document.name) { mutableStateOf(document.name) }

    var isExtractingText by remember { mutableStateOf(false) }
    var extractedText by remember { mutableStateOf<String?>(null) }

    DisposableEffect(pageLoader) {
        onDispose {
            pageLoader.close()
        }
    }

    BackHandler(onBack = onBack)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = document.name,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .clickable { renameInput = document.name; showRenameDialog = true }
                        )
                        IconButton(onClick = { renameInput = document.name; showRenameDialog = true }) {
                            Icon(Icons.Default.Edit, contentDescription = s.rename, modifier = Modifier.size(18.dp))
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Surface(
                            onClick = { showTagsDialog = true },
                            shape = RoundedCornerShape(8.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant
                        ) {
                            Text(
                                text = if (document.tags.isEmpty()) "${s.tagsLabel} +" else "#${document.tags.first()} +",
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = s.close)
                    }
                },
                actions = {
                    IconButton(onClick = { showMoreSheet = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = s.allTools)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        },
        bottomBar = {
            // CamScanner 5-button viewer bottom bar: Add, Edit, Share, To Word, Sign
            BottomAppBar(
                containerColor = MaterialTheme.colorScheme.surface,
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    ViewerBottomAction(Icons.Default.AddAPhoto, s.add) { onAddPagesFromCamera(document) }
                    ViewerBottomAction(Icons.Default.Edit, s.edit) { showEditChoiceDialog = true }
                    ViewerBottomAction(Icons.Default.Share, s.share, tint = MaterialTheme.colorScheme.primary) { onOpenShareSheet(document) }
                    ViewerBottomAction(Icons.Default.Description, s.toWord) { onExportWord(document) }
                    ViewerBottomAction(Icons.Default.Draw, s.sign) { showSignatureDialog = true }
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .background(MaterialTheme.colorScheme.background)
        ) {
            when (loadState) {
                is com.bestscan.app.util.PdfLoadState.Loading -> {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }
                is com.bestscan.app.util.PdfLoadState.Error -> {
                    Text(s.errorCorruptPdf, modifier = Modifier.align(Alignment.Center).padding(24.dp))
                }
                is com.bestscan.app.util.PdfLoadState.Ready -> {
                    if (totalPages == 0) {
                        Text(s.errorGeneric, modifier = Modifier.align(Alignment.Center))
                    } else {
                        LazyColumn(
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            items(count = totalPages, key = { idx -> "${document.pdfPath}_$idx" }) { index ->
                                LazyPdfPageCard(
                                    loader = pageLoader,
                                    pageIndex = index,
                                    totalPages = totalPages
                                )
                            }

                            // "+ Add" dashed card below the last page
                            item {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(74.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .border(1.5.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                                        .clickable { onAddPagesFromCamera(document) },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Default.AddAPhoto, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(s.add, color = MaterialTheme.colorScheme.onSurfaceVariant, fontWeight = FontWeight.Medium)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // CamScanner-style More Bottom Sheet
    if (showMoreSheet) {
        ModalBottomSheet(onDismissRequest = { showMoreSheet = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp)
            ) {
                Text(document.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(modifier = Modifier.height(16.dp))

                // Top 2x3 quick action grid
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    SheetGridAction(Icons.Default.Image, Color(0xFF06B6D4), s.importImages, Modifier.weight(1f)) {
                        showMoreSheet = false; onAddPagesFromGallery(document)
                    }
                    SheetGridAction(Icons.Default.PictureAsPdf, Color(0xFFEF4444), s.editPdf, Modifier.weight(1f)) {
                        showMoreSheet = false; showPageEditorDialog = true
                    }
                    SheetGridAction(Icons.Default.Description, Color(0xFF2563EB), s.toWord, Modifier.weight(1f)) {
                        showMoreSheet = false; onExportWord(document)
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    SheetGridAction(Icons.Default.Print, Color(0xFF14B8A6), s.print, Modifier.weight(1f)) {
                        showMoreSheet = false
                        scope.launch {
                            val ok = PdfTools.printPdfAsync(context, File(document.pdfPath), document.name)
                            if (!ok) Toast.makeText(context, s.errorNoApp, Toast.LENGTH_SHORT).show()
                        }
                    }
                    SheetGridAction(Icons.Default.PhotoLibrary, Color(0xFF10B981), s.saveToGallery, Modifier.weight(1f)) {
                        showMoreSheet = false; onSaveToGallery(document)
                    }
                    SheetGridAction(Icons.Default.ViewDay, Color(0xFF0EA5E9), s.pdfToLongImage, Modifier.weight(1f)) {
                        showMoreSheet = false; onShareLongImage(document)
                    }
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 14.dp))

                SheetListRow(Icons.Default.TextFields, s.extractText) {
                    showMoreSheet = false
                    scope.launch {
                        isExtractingText = true
                        try {
                            val preferArabic = currentAppLanguage == AppLanguage.AR
                            val text = OcrHelper.extractTextFromPdf(
                                context = context,
                                pdfFile = File(document.pdfPath),
                                preferArabic = preferArabic
                            )
                            extractedText = text.ifBlank { s.ocrEmpty }
                        } catch (ce: kotlinx.coroutines.CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            extractedText = s.errorGeneric
                        } finally {
                            isExtractingText = false
                        }
                    }
                }
                SheetListRow(Icons.Default.TableChart, s.toExcel) {
                    showMoreSheet = false; onExportExcel(document)
                }
                SheetListRow(Icons.Default.ViewDay, s.saveLongImageToGallery) {
                    showMoreSheet = false; onSaveLongImageToGallery(document)
                }
                SheetListRow(Icons.AutoMirrored.Filled.BrandingWatermark, s.addWatermark) {
                    showMoreSheet = false; showWatermarkDialog = true
                }
                SheetListRow(Icons.Default.Lock, if (document.isLocked) s.unlockDoc else s.lockDoc) {
                    showMoreSheet = false; showPinDialog = true
                }
                SheetListRow(Icons.Default.Download, s.saveToDownloads) {
                    showMoreSheet = false; onSaveToDownloads(document)
                }
                SheetListRow(Icons.Default.Edit, s.rename) {
                    showMoreSheet = false; renameInput = document.name; showRenameDialog = true
                }
                SheetListRow(Icons.Default.Delete, s.delete, tint = MaterialTheme.colorScheme.error) {
                    showMoreSheet = false; onDeleteDocument(document)
                }
            }
        }
    }

    if (isExtractingText) {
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

    extractedText?.let { text ->
        AlertDialog(
            onDismissRequest = { extractedText = null },
            title = { Text(s.ocrTitle) },
            text = {
                Column(modifier = Modifier.fillMaxWidth().height(260.dp).verticalScroll(rememberScrollState())) {
                    Text(text, style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {
                Button(onClick = {
                    com.bestscan.app.util.ClipboardHelper.copyText(
                        context = context,
                        label = "BestScan OCR",
                        text = text,
                        isSensitive = true
                    )
                    Toast.makeText(context, s.copiedSuccess, Toast.LENGTH_SHORT).show()
                }) {
                    Icon(Icons.Default.ContentCopy, null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(6.dp))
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
                        if (!PdfTools.safeStartActivity(context, Intent.createChooser(send, s.share))) {
                            Toast.makeText(context, s.errorNoApp, Toast.LENGTH_SHORT).show()
                        }
                    }) { Text(s.share) }
                    TextButton(onClick = { extractedText = null }) { Text(s.close) }
                }
            }
        )
    }

    if (showSignatureDialog) {
        SignatureDialog(
            onDismiss = { showSignatureDialog = false },
            onSignatureConfirmed = { bmp ->
                showSignatureDialog = false
                onSignDocument(document, bmp, (totalPages - 1).coerceAtLeast(0))
            }
        )
    }

    if (showWatermarkDialog) {
        WatermarkDialog(
            onDismiss = { showWatermarkDialog = false },
            onApply = { wm ->
                showWatermarkDialog = false
                onApplyWatermark(document, wm)
            }
        )
    }

    if (showEditChoiceDialog) {
        AlertDialog(
            onDismissRequest = { showEditChoiceDialog = false },
            title = { Text(s.studioEditChoiceTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SheetListRow(Icons.Default.Edit, s.studioEditChoiceStudio) {
                        showEditChoiceDialog = false
                        onOpenStudioEditor(document)
                    }
                    HorizontalDivider()
                    SheetListRow(Icons.Default.PictureAsPdf, s.studioEditChoicePages) {
                        showEditChoiceDialog = false
                        showPageEditorDialog = true
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showEditChoiceDialog = false }) { Text(s.cancel) }
            }
        )
    }

    if (showPageEditorDialog) {
        PageEditorDialog(
            pageCount = totalPages.coerceAtLeast(1),
            onDismiss = { showPageEditorDialog = false },
            onSaveOrder = { newOrder ->
                showPageEditorDialog = false
                onSavePageOrder(document, newOrder, false)
            },
            onExtractPages = { picked ->
                showPageEditorDialog = false
                onSavePageOrder(document, picked, true)
            }
        )
    }

    if (showPinDialog) {
        PinDialog(
            docId = document.id,
            isSettingNewPin = true,
            storedPinHash = document.pinHash,
            documentName = document.name,
            sessionEpoch = sessionEpoch,
            onDismiss = { showPinDialog = false },
            onSuccess = { newPin ->
                showPinDialog = false
                onUpdatePin(document, newPin)
            }
        )
    }

    if (showTagsDialog) {
        TagsDialog(
            currentTags = document.tags,
            onDismiss = { showTagsDialog = false },
            onSaveTags = { tags ->
                showTagsDialog = false
                onUpdateTags(document, tags)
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
                    if (renameInput.isNotBlank()) onRenameDocument(document, renameInput)
                    showRenameDialog = false
                }) { Text(s.save) }
            },
            dismissButton = { TextButton(onClick = { showRenameDialog = false }) { Text(s.cancel) } }
        )
    }
}

@Composable
private fun LazyPdfPageCard(
    loader: com.bestscan.app.util.PdfPageLoader,
    pageIndex: Int,
    totalPages: Int
) {
    var bitmap by remember(loader, pageIndex) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(loader, pageIndex) {
        bitmap = loader.loadPage(pageIndex, maxWidth = 1100)
    }

    Card(
        shape = RoundedCornerShape(12.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 3.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        modifier = Modifier.fillMaxWidth()
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            val rendered = bitmap
            if (rendered != null) {
                Image(
                    bitmap = rendered.asImageBitmap(),
                    contentDescription = "${pageIndex + 1}/$totalPages",
                    contentScale = ContentScale.FillWidth,
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(420.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator()
                }
            }
            Surface(
                color = Color.Black.copy(alpha = 0.6f),
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
            ) {
                Text(
                    text = "${pageIndex + 1}/$totalPages",
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }
    }
}

@Composable
private fun ViewerBottomAction(
    icon: ImageVector,
    label: String,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(22.dp))
        Spacer(modifier = Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, maxLines = 1, color = tint)
    }
}

@Composable
private fun SheetGridAction(
    icon: ImageVector,
    tint: Color,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(30.dp))
        Spacer(modifier = Modifier.height(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SheetListRow(
    icon: ImageVector,
    label: String,
    tint: Color = MaterialTheme.colorScheme.onSurface,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(22.dp))
        Spacer(modifier = Modifier.width(14.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge, color = tint)
    }
}
