@file:Suppress("SpellCheckingInspection")
package com.seninadin.herascan.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.itemKey
import com.seninadin.herascan.R
import com.seninadin.herascan.db.ScanHistory
import com.seninadin.herascan.utils.DateFormats
import org.json.JSONArray
import java.util.Locale

// ════════════════════════════════════════════════════════════════
//  History section (3-column vertical grid — Maket 1)
// ════════════════════════════════════════════════════════════════

fun LazyGridScope.historyGridItems(
    pagingItems: LazyPagingItems<ScanHistory>,
    locale: Locale,
    onScanClick: (ScanHistory) -> Unit,
    onAppendClick: (ScanHistory) -> Unit,
    onDeleteClick: (ScanHistory) -> Unit,
    onRenameClick: (ScanHistory) -> Unit
) {
    item(
        key = "history_header",
        span = { GridItemSpan(maxLineSpan) },
        contentType = "section_header"
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            SectionLabel(
                text = stringResource(R.string.history_scans),
                modifier = Modifier.weight(1f)
            )
            if (pagingItems.itemCount > 0) {
                Text(
                    text = "${pagingItems.itemCount}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 2.dp, bottom = 8.dp)
                )
            }
        }
    }

    items(
        count = pagingItems.itemCount,
        key = pagingItems.itemKey { it.id },
        contentType = { "history_card" }
    ) { index ->
        val scan = pagingItems[index] ?: return@items
        val dateText = remember(scan.dateMillis, locale) {
            DateFormats.formatHistoryDate(scan.dateMillis, locale)
        }
        val pageCount = remember(scan.pageCount, scan.pageUrisJson) {
            scan.pageCount ?: countPagesFromJson(scan.pageUrisJson)
        }
        HistoryCard(
            scan = scan,
            dateText = dateText,
            pageCount = pageCount,
            onClick = { onScanClick(scan) },
            onAppendClick = { onAppendClick(scan) },
            onDeleteClick = { onDeleteClick(scan) },
            onRenameClick = { onRenameClick(scan) }
        )
    }

    val loadState = pagingItems.loadState
    if (loadState.refresh is LoadState.Error || loadState.append is LoadState.Error) {
        item(
            key = "history_load_state",
            span = { GridItemSpan(maxLineSpan) },
            contentType = "load_state"
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = stringResource(R.string.operation_failed),
                    modifier = Modifier.weight(1f),
                    color = MaterialTheme.colorScheme.error
                )
                TextButton(onClick = pagingItems::retry) {
                    Text(stringResource(R.string.retry))
                }
            }
        }
    } else if (loadState.refresh is LoadState.Loading || loadState.append is LoadState.Loading) {
        item(
            key = "history_load_state",
            span = { GridItemSpan(maxLineSpan) },
            contentType = "load_state"
        ) {
            LinearProgressIndicator(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp)
            )
        }
    }
}

@Composable
fun HistoryDialogs(
    scanToDelete: ScanHistory?,
    scanToRename: ScanHistory?,
    onDismissDelete: () -> Unit,
    onConfirmDelete: (ScanHistory) -> Unit,
    onDismissRename: () -> Unit,
    onConfirmRename: (ScanHistory, String) -> Unit
) {
    scanToDelete?.let { scan ->
        DeleteConfirmDialog(
            title = scan.title,
            onConfirm = { onConfirmDelete(scan) },
            onDismiss = onDismissDelete
        )
    }

    scanToRename?.let { scan ->
        RenameHistoryDialog(
            currentTitle = scan.title,
            onConfirm = { title -> onConfirmRename(scan, title) },
            onDismiss = onDismissRename
        )
    }
}

private fun countPagesFromJson(raw: String?): Int? {
    if (raw.isNullOrBlank()) return null
    return runCatching { JSONArray(raw).length().takeIf { it > 0 } }.getOrNull()
}

// ─── Rename history record ──────────────────────────────────────

@Composable
private fun RenameHistoryDialog(
    currentTitle: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var title by remember(currentTitle) { mutableStateOf(currentTitle) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(text = stringResource(R.string.rename_document)) },
        text = {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text(text = stringResource(R.string.document_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(title) }, enabled = title.isNotBlank()) {
                Text(text = stringResource(R.string.save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(R.string.cancel))
            }
        }
    )
}

// ─── History card (Maket 1: Clean preview + overflow menu + page badge) ──

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HistoryCard(
    scan: ScanHistory,
    dateText: String,
    pageCount: Int?,
    onClick: () -> Unit,
    onAppendClick: () -> Unit,
    onDeleteClick: () -> Unit,
    onRenameClick: () -> Unit
) {
    var menuExpanded by remember(scan.id) { mutableStateOf(false) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Card(
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.72f)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .combinedClickable(
                        onClick = onClick,
                        onLongClick = { menuExpanded = true }
                    )
            ) {
                DocumentPreviewImage(
                    scanId = scan.id,
                    thumbnailUri = scan.thumbnailUri,
                    pdfUri = scan.pdfUri,
                    contentDescription = scan.title,
                    widthPx = 360,
                    heightPx = 480,
                    modifier = Modifier.fillMaxSize()
                )

                // Top-right overflow menu (⋮)
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(4.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.55f))
                            .clickable { menuExpanded = true },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = stringResource(R.string.document_tools),
                            tint = Color.White,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.add_pages)) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.AddPhotoAlternate,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onAppendClick()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.rename)) },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Filled.Edit,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onRenameClick()
                            }
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.delete),
                                    color = MaterialTheme.colorScheme.error
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onDeleteClick()
                            }
                        )
                    }
                }

                // Bottom-right page count / PDF badge
                if (pageCount != null && pageCount > 0) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(5.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.Black.copy(alpha = 0.68f))
                            .padding(horizontal = 5.dp, vertical = 2.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Description,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(10.dp)
                            )
                            Text(
                                text = "$pageCount",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                } else if (scan.pdfUri != null) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(5.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.Black.copy(alpha = 0.68f))
                            .padding(horizontal = 5.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "PDF",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        Text(
            text = scan.title,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            lineHeight = 16.sp,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp)
        )

        if (dateText.isNotEmpty()) {
            Text(
                text = dateText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp, vertical = 1.dp)
            )
        }
    }
}

// ─── Silme Onay Dialogu ────────────────────────────────────────

@Composable
private fun DeleteConfirmDialog(
    title: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        shape = MaterialTheme.shapes.large,
        containerColor = MaterialTheme.colorScheme.surface,
        title = {
            Text(
                text = stringResource(R.string.delete_document),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.delete_document_confirm, title),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = stringResource(R.string.delete_keeps_files),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error
                )
            ) {
                Text(
                    text = stringResource(R.string.delete),
                    fontWeight = FontWeight.SemiBold
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(
                    text = stringResource(R.string.cancel),
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    )
}
