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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Badge
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bestscan.app.i18n.AppLanguage
import com.bestscan.app.i18n.AppLanguagePreference
import com.bestscan.app.i18n.LocalAppStrings
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.PdfTools

@Composable
fun HomeTab(
    documents: List<ScannedDocument>,
    unavailableDocIds: Set<String> = emptySet(),
    currentLanguage: AppLanguage,
    languagePreference: AppLanguagePreference = AppLanguagePreference.System,
    onSelectLanguagePreference: (AppLanguagePreference) -> Unit,
    onSmartScan: () -> Unit,
    onOpenToolsTab: () -> Unit,
    onOpenFilesTab: () -> Unit,
    onImportImages: () -> Unit,
    onImportFiles: () -> Unit,
    onScanIdCard: () -> Unit,
    onQuickOcr: () -> Unit,
    onScanQr: () -> Unit,
    onOpenDocument: (ScannedDocument) -> Unit,
    onShareDocument: (ScannedDocument) -> Unit,
    onExportWord: (ScannedDocument) -> Unit
) {
    val s = LocalAppStrings.current
    var searchQuery by remember { mutableStateOf("") }
    var showLanguageMenu by remember { mutableStateOf(false) }

    val filtered = remember(documents, searchQuery) {
        if (searchQuery.isBlank()) documents
        else documents.filter { doc ->
            doc.name.contains(searchQuery.trim(), ignoreCase = true) ||
                doc.tags.any { it.contains(searchQuery.trim(), ignoreCase = true) }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(bottom = 96.dp)
    ) {
        // Top Search Bar + Language Picker Dropdown
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text(s.searchHint, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Default.Close, contentDescription = null)
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.weight(1f)
                )

                Box {
                    Surface(
                        onClick = { showLanguageMenu = true },
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Language,
                                contentDescription = s.languageSetting,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = currentLanguage.code.uppercase(),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold
                            )
                            Icon(
                                Icons.Default.ArrowDropDown,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    DropdownMenu(
                        expanded = showLanguageMenu,
                        onDismissRequest = { showLanguageMenu = false }
                    ) {
                        val isAutoSelected = languagePreference == AppLanguagePreference.System
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(
                                        text = s.languageAuto,
                                        fontWeight = if (isAutoSelected) FontWeight.Bold else FontWeight.Normal
                                    )
                                    if (isAutoSelected) {
                                        Text(
                                            text = currentLanguage.nativeName,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                            },
                            trailingIcon = if (isAutoSelected) {
                                {
                                    Icon(
                                        Icons.Default.Check,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                }
                            } else {
                                null
                            },
                            onClick = {
                                showLanguageMenu = false
                                onSelectLanguagePreference(AppLanguagePreference.System)
                            }
                        )
                        HorizontalDivider()
                        AppLanguage.entries.forEach { lang ->
                            val isSelected = languagePreference == AppLanguagePreference.Manual(lang)
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = lang.nativeName,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                    )
                                },
                                trailingIcon = if (isSelected) {
                                    {
                                        Icon(
                                            Icons.Default.Check,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                } else {
                                    null
                                },
                                onClick = {
                                    showLanguageMenu = false
                                    onSelectLanguagePreference(AppLanguagePreference.Manual(lang))
                                }
                            )
                        }
                    }
                }
            }
        }

        // 8 Circular Quick-Action Shortcuts (CamScanner Home layout)
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(modifier = Modifier.fillMaxWidth()) {
                    HomeShortcutItem(
                        icon = Icons.Default.DocumentScanner,
                        iconTint = Color(0xFF10B981),
                        label = s.smartScan,
                        modifier = Modifier.weight(1f),
                        onClick = onSmartScan
                    )
                    HomeShortcutItem(
                        icon = Icons.Default.PictureAsPdf,
                        iconTint = Color(0xFFEF4444),
                        label = s.pdfTools,
                        modifier = Modifier.weight(1f),
                        onClick = onOpenToolsTab
                    )
                    HomeShortcutItem(
                        icon = Icons.Default.Image,
                        iconTint = Color(0xFF3B82F6),
                        label = s.importImages,
                        modifier = Modifier.weight(1f),
                        onClick = onImportImages
                    )
                    HomeShortcutItem(
                        icon = Icons.Default.FolderOpen,
                        iconTint = Color(0xFF6366F1),
                        label = s.importFiles,
                        modifier = Modifier.weight(1f),
                        onClick = onImportFiles
                    )
                }

                Row(modifier = Modifier.fillMaxWidth()) {
                    HomeShortcutItem(
                        icon = Icons.Default.Badge,
                        iconTint = Color(0xFF14B8A6),
                        label = s.idCards,
                        modifier = Modifier.weight(1f),
                        onClick = onScanIdCard
                    )
                    HomeShortcutItem(
                        icon = Icons.Default.TextFields,
                        iconTint = Color(0xFF06B6D4),
                        label = s.extractText,
                        modifier = Modifier.weight(1f),
                        onClick = onQuickOcr
                    )
                    HomeShortcutItem(
                        icon = Icons.Default.QrCodeScanner,
                        iconTint = Color(0xFF22C55E),
                        label = s.qrScanner,
                        modifier = Modifier.weight(1f),
                        onClick = onScanQr
                    )
                    HomeShortcutItem(
                        icon = Icons.Default.Apps,
                        iconTint = Color(0xFF38BDF8),
                        label = s.allTools,
                        modifier = Modifier.weight(1f),
                        onClick = onOpenToolsTab
                    )
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
        }

        // Recents Section Header
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = s.recents,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                TextButton(onClick = onOpenFilesTab) {
                    Text(s.viewAll)
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        if (filtered.isEmpty()) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        Icons.Default.DocumentScanner,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.75f),
                        modifier = Modifier.size(64.dp)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = if (searchQuery.isNotBlank()) s.noSearchResults else s.emptyTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = s.emptySubtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )
                    if (searchQuery.isBlank()) {
                        Spacer(modifier = Modifier.height(16.dp))
                        Button(onClick = onSmartScan) {
                            Text(s.scanFirstDoc)
                        }
                    }
                }
            }
        } else {
            itemsIndexed(filtered.take(15), key = { _, doc -> doc.id }) { index, doc ->
                RecentDocCard(
                    document = doc,
                    isUnavailable = unavailableDocIds.contains(doc.id),
                    showQuickActions = index == 0,
                    onClick = { onOpenDocument(doc) },
                    onShare = { onShareDocument(doc) },
                    onToWord = { onExportWord(doc) }
                )
            }
        }
    }
}

@Composable
private fun HomeShortcutItem(
    icon: ImageVector,
    iconTint: Color,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .size(52.dp)
                .clip(CircleShape)
                .background(iconTint.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(icon, contentDescription = label, tint = iconTint, modifier = Modifier.size(26.dp))
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun RecentDocCard(
    document: ScannedDocument,
    isUnavailable: Boolean,
    showQuickActions: Boolean,
    onClick: () -> Unit,
    onShare: () -> Unit,
    onToWord: () -> Unit
) {
    val s = LocalAppStrings.current

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 5.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(width = 58.dp, height = 74.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    com.bestscan.app.ui.components.AsyncDocumentThumbnail(
                        thumbnailPath = document.thumbnailPath,
                        isLocked = document.isLocked || isUnavailable,
                        contentDescription = document.name
                    )
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = document.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (isUnavailable) {
                            s.recoveryRequiredBadge
                        } else {
                            "${PdfTools.formatDate(document.createdAt)}  •  ${document.pageCount} ${s.pagesLabel}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (isUnavailable) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!isUnavailable && document.tags.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = document.tags.joinToString("  ") { "#$it" },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Quick Share / To Word / View row right below top recent document (just like CamScanner!)
            if (showQuickActions) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = onShare,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(vertical = 8.dp)
                    ) {
                        Text(s.share, maxLines = 1)
                    }
                    FilledTonalButton(
                        onClick = onToWord,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(vertical = 8.dp)
                    ) {
                        Text(s.toWord, maxLines = 1)
                    }
                    FilledTonalButton(
                        onClick = onClick,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(vertical = 8.dp)
                    ) {
                        Text(s.view, maxLines = 1)
                    }
                }
            }
        }
    }
}
