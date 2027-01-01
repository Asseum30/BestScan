package com.bestscan.app.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.TableChart
import androidx.compose.material.icons.filled.ViewDay
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bestscan.app.i18n.LocalAppStrings
import com.bestscan.app.model.ScannedDocument
import com.bestscan.app.util.PdfTools

/**
 * Smart Share Bottom Sheet: Share as PDF, JPG Images (Messenger/Social), Long Image,
 * Word (.docx), Excel (.csv), or Save directly to Downloads!
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartShareBottomSheet(
    document: ScannedDocument,
    onDismiss: () -> Unit,
    onSharePdf: () -> Unit,
    onShareImages: () -> Unit,
    onShareLongImage: () -> Unit,
    onShareWord: () -> Unit,
    onShareExcel: () -> Unit,
    onSaveDownloads: () -> Unit
) {
    val s = LocalAppStrings.current

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
        ) {
            Text(
                text = s.shareTitle,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "${document.name} • ${s.shareSubtitle}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(14.dp))

            ShareOptionRow(Icons.Default.PictureAsPdf, Color(0xFFEF4444), s.shareAsPdf) {
                onDismiss(); onSharePdf()
            }
            ShareOptionRow(Icons.Default.Image, Color(0xFF10B981), s.shareAsImages) {
                onDismiss(); onShareImages()
            }
            ShareOptionRow(Icons.Default.ViewDay, Color(0xFF0EA5E9), s.shareAsLongImage) {
                onDismiss(); onShareLongImage()
            }
            ShareOptionRow(Icons.Default.Description, Color(0xFF2563EB), s.shareAsWord) {
                onDismiss(); onShareWord()
            }
            ShareOptionRow(Icons.Default.TableChart, Color(0xFF16A34A), s.shareAsExcel) {
                onDismiss(); onShareExcel()
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
            ShareOptionRow(Icons.Default.Download, Color(0xFFF59E0B), s.saveToDownloads) {
                onDismiss(); onSaveDownloads()
            }
        }
    }
}

@Composable
private fun ShareOptionRow(
    icon: ImageVector,
    tint: Color,
    title: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(26.dp))
        Spacer(modifier = Modifier.width(14.dp))
        Text(text = title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun WatermarkDialog(
    onDismiss: () -> Unit,
    onApply: (String) -> Unit
) {
    val s = LocalAppStrings.current
    var text by remember { mutableStateOf(s.watermarkDefault) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.watermarkTitle) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text(s.watermarkHint) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = { if (text.isNotBlank()) onApply(text.trim()) },
                enabled = text.isNotBlank()
            ) {
                Text(s.save)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(s.cancel) }
        }
    )
}

@Composable
fun PinDialog(
    isSettingNewPin: Boolean,
    isCurrentlyLocked: Boolean = false,
    expectedPin: String? = null,
    onDismiss: () -> Unit,
    onSuccess: (String?) -> Unit
) {
    val s = LocalAppStrings.current
    var pinInput by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Default.Lock, contentDescription = null) },
        title = { Text(if (isSettingNewPin) s.pinSetTitle else s.pinEnterTitle) },
        text = {
            Column {
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = {
                        if (it.length <= 8 && it.all { ch -> ch.isDigit() }) {
                            pinInput = it
                            errorMsg = null
                        }
                    },
                    label = { Text(s.pinHint) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    modifier = Modifier.fillMaxWidth()
                )
                errorMsg?.let {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (isSettingNewPin && isCurrentlyLocked) {
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = { onSuccess(null) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(s.unlockDoc)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (isSettingNewPin) {
                        if (pinInput.length >= 4) onSuccess(pinInput)
                        else errorMsg = s.pinHint
                    } else {
                        if (pinInput == expectedPin) onSuccess(pinInput)
                        else errorMsg = s.pinWrong
                    }
                },
                enabled = pinInput.length >= 4
            ) {
                Text(s.ok)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(s.cancel) }
        }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TagsDialog(
    currentTags: List<String>,
    onDismiss: () -> Unit,
    onSaveTags: (List<String>) -> Unit
) {
    val s = LocalAppStrings.current
    val tags = remember { mutableStateListOf<String>().apply { addAll(currentTags) } }
    var newTag by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.tagsLabel) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = newTag,
                        onValueChange = { newTag = it },
                        placeholder = { Text(s.addTag) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = {
                            val clean = newTag.trim()
                            if (clean.isNotEmpty() && !tags.contains(clean)) {
                                tags.add(clean)
                                newTag = ""
                            }
                        },
                        enabled = newTag.isNotBlank()
                    ) {
                        Text("+")
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    tags.forEach { tag ->
                        InputChip(
                            selected = true,
                            onClick = { tags.remove(tag) },
                            label = { Text(tag) },
                            trailingIcon = {
                                Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(16.dp))
                            }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSaveTags(tags.toList()) }) { Text(s.save) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(s.cancel) }
        }
    )
}

/**
 * Reorder, delete, or extract selected pages of a PDF!
 */
@Composable
fun PageEditorDialog(
    pageCount: Int,
    onDismiss: () -> Unit,
    onSaveOrder: (List<Int>) -> Unit,
    onExtractPages: (List<Int>) -> Unit
) {
    val s = LocalAppStrings.current
    val order = remember(pageCount) {
        mutableStateListOf<Int>().apply { addAll(0 until pageCount) }
    }
    val selected = remember { mutableStateListOf<Int>() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.pageEditorTitle) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = s.pageEditorHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(10.dp))
                LazyColumn(modifier = Modifier.heightIn(max = 280.dp)) {
                    itemsIndexed(order, key = { _, origIdx -> origIdx }) { pos, origIdx ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = selected.contains(origIdx),
                                onCheckedChange = { checked ->
                                    if (checked) selected.add(origIdx) else selected.remove(origIdx)
                                }
                            )
                            Text(
                                text = "${s.pagesLabel} ${origIdx + 1}",
                                modifier = Modifier.weight(1f),
                                fontWeight = FontWeight.Medium
                            )
                            IconButton(
                                onClick = {
                                    if (pos > 0) {
                                        val tmp = order[pos - 1]
                                        order[pos - 1] = order[pos]
                                        order[pos] = tmp
                                    }
                                },
                                enabled = pos > 0
                            ) {
                                Icon(Icons.Default.ArrowUpward, contentDescription = null)
                            }
                            IconButton(
                                onClick = {
                                    if (pos < order.lastIndex) {
                                        val tmp = order[pos + 1]
                                        order[pos + 1] = order[pos]
                                        order[pos] = tmp
                                    }
                                },
                                enabled = pos < order.lastIndex
                            ) {
                                Icon(Icons.Default.ArrowDownward, contentDescription = null)
                            }
                            IconButton(
                                onClick = {
                                    if (order.size > 1) {
                                        order.removeAt(pos)
                                        selected.remove(origIdx)
                                    }
                                },
                                enabled = order.size > 1
                            ) {
                                Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (selected.isNotEmpty()) {
                    OutlinedButton(onClick = { onExtractPages(selected.toList()) }) {
                        Text(s.extractSelected)
                    }
                }
                Button(onClick = { onSaveOrder(order.toList()) }) {
                    Text(s.saveOrder)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(s.cancel) }
        }
    )
}

@Composable
fun DocumentPickerDialog(
    title: String,
    documents: List<ScannedDocument>,
    onDismiss: () -> Unit,
    onPicked: (ScannedDocument) -> Unit
) {
    val s = LocalAppStrings.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            if (documents.isEmpty()) {
                Text(s.emptySubtitle)
            } else {
                LazyColumn(modifier = Modifier.heightIn(max = 320.dp)) {
                    items(documents, key = { it.id }) { doc ->
                        ListItem(
                            headlineContent = {
                                Text(doc.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            },
                            supportingContent = {
                                Text("${doc.pageCount} ${s.pagesLabel} • ${PdfTools.formatFileSize(doc.fileSizeBytes)}")
                            },
                            leadingContent = {
                                Icon(
                                    imageVector = if (doc.isLocked) Icons.Default.Lock else Icons.Default.PictureAsPdf,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            },
                            modifier = Modifier.clickable { onPicked(doc) }
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(s.cancel) }
        }
    )
}

@Composable
fun QrResultDialog(
    rawValue: String,
    onDismiss: () -> Unit
) {
    val s = LocalAppStrings.current
    val context = LocalContext.current
    val isUrl = rawValue.startsWith("http://", ignoreCase = true) ||
        rawValue.startsWith("https://", ignoreCase = true)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(s.qrResultTitle) },
        text = {
            Text(text = rawValue, style = MaterialTheme.typography.bodyLarge)
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isUrl) {
                    OutlinedButton(
                        onClick = {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(rawValue)))
                        }
                    ) {
                        Icon(Icons.Default.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(s.openLink)
                    }
                }
                Button(
                    onClick = {
                        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cb.setPrimaryClip(ClipData.newPlainText("BestScan QR", rawValue))
                        Toast.makeText(context, s.copiedSuccess, Toast.LENGTH_SHORT).show()
                        onDismiss()
                    }
                ) {
                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(s.copy)
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(s.close) }
        }
    )
}
