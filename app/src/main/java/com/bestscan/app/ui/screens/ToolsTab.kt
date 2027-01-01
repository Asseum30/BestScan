package com.bestscan.app.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MergeType
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.Badge
import androidx.compose.material.icons.automirrored.filled.BrandingWatermark
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.Draw
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material.icons.filled.ViewDay
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bestscan.app.i18n.LocalAppStrings

enum class ToolAction {
    SMART_SCAN,
    ID_CARDS,
    EXTRACT_TEXT,
    TIMESTAMP_SCAN,
    COLLAGE,
    IMPORT_IMAGES,
    IMPORT_FILES,
    TO_WORD,
    TO_EXCEL,
    PDF_TO_IMAGES,
    PDF_TO_LONG_IMAGE,
    SIGN,
    ADD_WATERMARK,
    MERGE_FILES,
    EXTRACT_PAGES,
    REORDER_PAGES,
    LOCK_DOC,
    PRINT,
    SCAN_QR
}

private data class ToolGridItem(
    val action: ToolAction,
    val label: String,
    val icon: ImageVector,
    val tint: Color
)

@Composable
fun ToolsTab(
    onToolClick: (ToolAction) -> Unit
) {
    val s = LocalAppStrings.current

    val scanTools = listOf(
        ToolGridItem(ToolAction.SMART_SCAN, s.smartScan, Icons.Default.DocumentScanner, Color(0xFF10B981)),
        ToolGridItem(ToolAction.ID_CARDS, s.idCards, Icons.Default.Badge, Color(0xFF14B8A6)),
        ToolGridItem(ToolAction.EXTRACT_TEXT, s.extractText, Icons.Default.TextFields, Color(0xFF06B6D4)),
        ToolGridItem(ToolAction.TIMESTAMP_SCAN, s.timestampScan, Icons.Default.AccessTime, Color(0xFF3B82F6)),
        ToolGridItem(ToolAction.COLLAGE, s.collage, Icons.Default.Dashboard, Color(0xFF8B5CF6))
    )

    val importTools = listOf(
        ToolGridItem(ToolAction.IMPORT_IMAGES, s.importImages, Icons.Default.Image, Color(0xFF10B981)),
        ToolGridItem(ToolAction.IMPORT_FILES, s.importFiles, Icons.Default.FolderOpen, Color(0xFF3B82F6))
    )

    val convertTools = listOf(
        ToolGridItem(ToolAction.TO_WORD, s.toWord, Icons.Default.Description, Color(0xFF2563EB)),
        ToolGridItem(ToolAction.TO_EXCEL, s.toExcel, Icons.Default.TableChart, Color(0xFF16A34A)),
        ToolGridItem(ToolAction.PDF_TO_IMAGES, s.pdfToImages, Icons.Default.PhotoLibrary, Color(0xFF14B8A6)),
        ToolGridItem(ToolAction.PDF_TO_LONG_IMAGE, s.pdfToLongImage, Icons.Default.ViewDay, Color(0xFF0EA5E9))
    )

    val editTools = listOf(
        ToolGridItem(ToolAction.SIGN, s.sign, Icons.Default.Draw, Color(0xFF10B981)),
        ToolGridItem(ToolAction.ADD_WATERMARK, s.addWatermark, Icons.AutoMirrored.Filled.BrandingWatermark, Color(0xFF6366F1)),
        ToolGridItem(ToolAction.MERGE_FILES, s.mergeFiles, Icons.AutoMirrored.Filled.MergeType, Color(0xFF06B6D4)),
        ToolGridItem(ToolAction.EXTRACT_PAGES, s.extractPages, Icons.Default.ContentCut, Color(0xFF3B82F6)),
        ToolGridItem(ToolAction.REORDER_PAGES, s.reorderPages, Icons.Default.SwapVert, Color(0xFF8B5CF6)),
        ToolGridItem(ToolAction.LOCK_DOC, s.lockDoc, Icons.Default.Lock, Color(0xFF22C55E))
    )

    val utilityTools = listOf(
        ToolGridItem(ToolAction.PRINT, s.print, Icons.Default.Print, Color(0xFF14B8A6)),
        ToolGridItem(ToolAction.SCAN_QR, s.qrScanner, Icons.Default.QrCodeScanner, Color(0xFF10B981))
    )

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 96.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp)
    ) {
        item { ToolSection(s.sectionScan, scanTools, onToolClick) }
        item { ToolSection(s.sectionImport, importTools, onToolClick) }
        item { ToolSection(s.sectionConvert, convertTools, onToolClick) }
        item { ToolSection(s.sectionEdit, editTools, onToolClick) }
        item { ToolSection(s.sectionUtilities, utilityTools, onToolClick) }
    }
}

@Composable
private fun ToolSection(
    title: String,
    items: List<ToolGridItem>,
    onToolClick: (ToolAction) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = 12.dp)
        )
        val rows = items.chunked(4)
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            rows.forEach { rowItems ->
                Row(modifier = Modifier.fillMaxWidth()) {
                    rowItems.forEach { item ->
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { onToolClick(item.action) }
                                .padding(vertical = 6.dp, horizontal = 2.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(54.dp)
                                    .clip(CircleShape)
                                    .background(item.tint.copy(alpha = 0.16f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(item.icon, contentDescription = item.label, tint = item.tint, modifier = Modifier.size(26.dp))
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = item.label,
                                style = MaterialTheme.typography.labelSmall,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    repeat(4 - rowItems.size) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}
