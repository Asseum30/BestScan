package com.bestscan.app.ui.screens

import android.graphics.BitmapFactory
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MergeType
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.automirrored.filled.ViewList
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.GridView
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bestscan.app.i18n.LocalAppStrings
import com.bestscan.app.model.DocumentFolder
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.PdfTools
import java.io.File

private enum class SortOption { DATE, NAME, SIZE }

@Composable
fun FilesTab(
    documents: List<ScannedDocument>,
    folders: List<DocumentFolder>,
    onImportFiles: () -> Unit,
    onImportImages: () -> Unit,
    onCreateFolder: (String) -> Unit,
    onOpenDocument: (ScannedDocument) -> Unit,
    onShareDocument: (ScannedDocument) -> Unit,
    onRenameDocument: (ScannedDocument, String) -> Unit,
    onDeleteDocuments: (Set<String>) -> Unit,
    onMoveToFolder: (Set<String>, String?) -> Unit,
    onMergeDocuments: (List<ScannedDocument>, String) -> Unit
) {
    val s = LocalAppStrings.current
    var searchQuery by remember { mutableStateOf("") }
    var selectedFolderId by remember { mutableStateOf<String?>(null) }
    var isGridView by remember { mutableStateOf(false) }
    var sortOption by remember { mutableStateOf(SortOption.DATE) }
    var showSortMenu by remember { mutableStateOf(false) }

    var isMultiSelect by remember { mutableStateOf(false) }
    val selectedIds = remember { mutableStateListOf<String>() }

    var showCreateFolderDialog by remember { mutableStateOf(false) }
    var folderNameInput by remember { mutableStateOf("") }
    var docToRename by remember { mutableStateOf<ScannedDocument?>(null) }
    var renameInput by remember { mutableStateOf("") }
    var showMoveFolderDialog by remember { mutableStateOf(false) }
    var moveTargetIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showMergeDialog by remember { mutableStateOf(false) }
    var mergeNameInput by remember(s.defaultMergedName) { mutableStateOf(s.defaultMergedName) }

    val visibleDocs = remember(documents, searchQuery, selectedFolderId, sortOption) {
        documents
            .filter { doc ->
                (selectedFolderId == null || doc.folderId == selectedFolderId) &&
                    (searchQuery.isBlank() || doc.name.contains(searchQuery.trim(), ignoreCase = true))
            }
            .let { list ->
                when (sortOption) {
                    SortOption.DATE -> list.sortedByDescending { it.createdAt }
                    SortOption.NAME -> list.sortedBy { it.name.lowercase() }
                    SortOption.SIZE -> list.sortedByDescending { it.fileSizeBytes }
                }
            }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        // Search bar
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            placeholder = { Text(s.searchHint) },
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
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp)
        )

        // Top 3 CamScanner Files cards: Import Files, Import Images, Create Folder
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FilesQuickCard(Icons.Default.FolderOpen, Color(0xFF3B82F6), s.importFiles, Modifier.weight(1f), onImportFiles)
            FilesQuickCard(Icons.Default.Image, Color(0xFF10B981), s.importImages, Modifier.weight(1f), onImportImages)
            FilesQuickCard(Icons.Default.CreateNewFolder, Color(0xFF6366F1), s.createFolder, Modifier.weight(1f)) {
                folderNameInput = ""
                showCreateFolderDialog = true
            }
        }

        // Folder Filter Pills
        if (folders.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item {
                    FilterChip(
                        selected = selectedFolderId == null,
                        onClick = { selectedFolderId = null },
                        label = { Text("${s.allDocs} (${documents.size})") }
                    )
                }
                items(folders, key = { it.id }) { folder ->
                    val count = documents.count { it.folderId == folder.id }
                    FilterChip(
                        selected = selectedFolderId == folder.id,
                        onClick = { selectedFolderId = folder.id },
                        leadingIcon = { Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        label = { Text("${folder.name} ($count)") }
                    )
                }
            }
        }

        // Action Bar: Count + Sort + Grid/List + Multi-select
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (isMultiSelect) "${selectedIds.size} / ${visibleDocs.size}" else "${s.allDocs} (${visibleDocs.size})",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )

            if (isMultiSelect) {
                if (selectedIds.size >= 2) {
                    IconButton(onClick = { showMergeDialog = true }) {
                        Icon(Icons.AutoMirrored.Filled.MergeType, contentDescription = s.mergeFiles, tint = MaterialTheme.colorScheme.primary)
                    }
                }
                if (selectedIds.isNotEmpty()) {
                    IconButton(onClick = {
                        moveTargetIds = selectedIds.toSet()
                        showMoveFolderDialog = true
                    }) {
                        Icon(Icons.AutoMirrored.Filled.DriveFileMove, contentDescription = s.moveToFolder)
                    }
                    IconButton(onClick = {
                        onDeleteDocuments(selectedIds.toSet())
                        selectedIds.clear()
                        isMultiSelect = false
                    }) {
                        Icon(Icons.Default.Delete, contentDescription = s.delete, tint = MaterialTheme.colorScheme.error)
                    }
                }
                IconButton(onClick = {
                    selectedIds.clear()
                    isMultiSelect = false
                }) {
                    Icon(Icons.Default.Close, contentDescription = s.cancel)
                }
            } else {
                Box {
                    IconButton(onClick = { showSortMenu = true }) {
                        Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = null)
                    }
                    DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }) {
                        DropdownMenuItem(text = { Text(s.sortByDate) }, onClick = { sortOption = SortOption.DATE; showSortMenu = false })
                        DropdownMenuItem(text = { Text(s.sortByName) }, onClick = { sortOption = SortOption.NAME; showSortMenu = false })
                        DropdownMenuItem(text = { Text(s.sortBySize) }, onClick = { sortOption = SortOption.SIZE; showSortMenu = false })
                    }
                }
                IconButton(onClick = { isGridView = !isGridView }) {
                    Icon(
                        if (isGridView) Icons.AutoMirrored.Filled.ViewList else Icons.Default.GridView,
                        contentDescription = null
                    )
                }
                IconButton(onClick = { isMultiSelect = true; selectedIds.clear() }) {
                    Icon(Icons.Default.CheckBox, contentDescription = null)
                }
            }
        }

        if (isGridView) {
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(visibleDocs, key = { it.id }) { doc ->
                    val selected = selectedIds.contains(doc.id)
                    FileGridCard(
                        doc = doc,
                        isSelected = selected,
                        onClick = {
                            if (isMultiSelect) {
                                if (selected) selectedIds.remove(doc.id) else selectedIds.add(doc.id)
                            } else {
                                onOpenDocument(doc)
                            }
                        }
                    )
                }
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(visibleDocs, key = { it.id }) { doc ->
                    val selected = selectedIds.contains(doc.id)
                    FileListCard(
                        doc = doc,
                        isMultiSelect = isMultiSelect,
                        isSelected = selected,
                        onClick = {
                            if (isMultiSelect) {
                                if (selected) selectedIds.remove(doc.id) else selectedIds.add(doc.id)
                            } else {
                                onOpenDocument(doc)
                            }
                        },
                        onShare = { onShareDocument(doc) },
                        onRename = { renameInput = doc.name; docToRename = doc },
                        onMoveFolder = { moveTargetIds = setOf(doc.id); showMoveFolderDialog = true },
                        onDelete = { onDeleteDocuments(setOf(doc.id)) }
                    )
                }
            }
        }
    }

    if (showCreateFolderDialog) {
        AlertDialog(
            onDismissRequest = { showCreateFolderDialog = false },
            title = { Text(s.createFolder) },
            text = {
                OutlinedTextField(
                    value = folderNameInput,
                    onValueChange = { folderNameInput = it },
                    label = { Text(s.folderNameLabel) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (folderNameInput.isNotBlank()) {
                            onCreateFolder(folderNameInput.trim())
                            showCreateFolderDialog = false
                        }
                    },
                    enabled = folderNameInput.isNotBlank()
                ) { Text(s.save) }
            },
            dismissButton = {
                TextButton(onClick = { showCreateFolderDialog = false }) { Text(s.cancel) }
            }
        )
    }

    docToRename?.let { target ->
        AlertDialog(
            onDismissRequest = { docToRename = null },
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
                Button(
                    onClick = {
                        if (renameInput.isNotBlank()) onRenameDocument(target, renameInput)
                        docToRename = null
                    }
                ) { Text(s.save) }
            },
            dismissButton = { TextButton(onClick = { docToRename = null }) { Text(s.cancel) } }
        )
    }

    if (showMoveFolderDialog) {
        AlertDialog(
            onDismissRequest = { showMoveFolderDialog = false },
            title = { Text(s.moveToFolder) },
            text = {
                Column {
                    TextButton(
                        onClick = {
                            onMoveToFolder(moveTargetIds, null)
                            showMoveFolderDialog = false
                            isMultiSelect = false
                            selectedIds.clear()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(s.noFolder) }
                    folders.forEach { folder ->
                        TextButton(
                            onClick = {
                                onMoveToFolder(moveTargetIds, folder.id)
                                showMoveFolderDialog = false
                                isMultiSelect = false
                                selectedIds.clear()
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(folder.name) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { showMoveFolderDialog = false }) { Text(s.cancel) } }
        )
    }

    if (showMergeDialog) {
        AlertDialog(
            onDismissRequest = { showMergeDialog = false },
            title = { Text(s.mergeDialogTitle) },
            text = {
                OutlinedTextField(
                    value = mergeNameInput,
                    onValueChange = { mergeNameInput = it },
                    label = { Text(s.mergedNameLabel) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val chosen = selectedIds.mapNotNull { id -> documents.find { it.id == id } }
                        showMergeDialog = false
                        isMultiSelect = false
                        selectedIds.clear()
                        onMergeDocuments(chosen, mergeNameInput)
                    }
                ) { Text(s.mergeNow) }
            },
            dismissButton = { TextButton(onClick = { showMergeDialog = false }) { Text(s.cancel) } }
        )
    }
}

@Composable
private fun FilesQuickCard(
    icon: ImageVector,
    tint: Color,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface
    ) {
        Column(
            modifier = Modifier.padding(vertical = 14.dp, horizontal = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(28.dp))
            Spacer(modifier = Modifier.height(6.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun FileListCard(
    doc: ScannedDocument,
    isMultiSelect: Boolean,
    isSelected: Boolean,
    onClick: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onMoveFolder: () -> Unit,
    onDelete: () -> Unit
) {
    val s = LocalAppStrings.current
    var menuOpen by remember { mutableStateOf(false) }
    val thumb = remember(doc.thumbnailPath, doc.isLocked) {
        if (doc.isLocked) null
        else doc.thumbnailPath?.let { if (File(it).exists()) BitmapFactory.decodeFile(it) else null }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isSelected) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(12.dp)) else Modifier)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (isMultiSelect) {
                Checkbox(checked = isSelected, onCheckedChange = { onClick() })
            }
            Box(
                modifier = Modifier
                    .size(52.dp, 66.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                when {
                    doc.isLocked -> Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    thumb != null -> Image(thumb.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    else -> Icon(Icons.Default.Description, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(doc.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    "${PdfTools.formatDate(doc.createdAt)} • ${doc.pageCount} ${s.pagesLabel} • ${PdfTools.formatFileSize(doc.fileSizeBytes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (!isMultiSelect) {
                IconButton(onClick = onShare) {
                    Icon(Icons.Default.Share, contentDescription = s.share, tint = MaterialTheme.colorScheme.primary)
                }
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = null)
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(text = { Text(s.rename) }, leadingIcon = { Icon(Icons.Default.Edit, null) }, onClick = { menuOpen = false; onRename() })
                        DropdownMenuItem(text = { Text(s.moveToFolder) }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.DriveFileMove, null) }, onClick = { menuOpen = false; onMoveFolder() })
                        DropdownMenuItem(text = { Text(s.delete) }, leadingIcon = { Icon(Icons.Default.Delete, null) }, onClick = { menuOpen = false; onDelete() })
                    }
                }
            }
        }
    }
}

@Composable
private fun FileGridCard(
    doc: ScannedDocument,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    val s = LocalAppStrings.current
    val thumb = remember(doc.thumbnailPath, doc.isLocked) {
        if (doc.isLocked) null
        else doc.thumbnailPath?.let { if (File(it).exists()) BitmapFactory.decodeFile(it) else null }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (isSelected) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(14.dp)) else Modifier)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(140.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                when {
                    doc.isLocked -> Icon(Icons.Default.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(36.dp))
                    thumb != null -> Image(thumb.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    else -> Icon(Icons.Default.Description, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(36.dp))
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(doc.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${doc.pageCount} ${s.pagesLabel}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
