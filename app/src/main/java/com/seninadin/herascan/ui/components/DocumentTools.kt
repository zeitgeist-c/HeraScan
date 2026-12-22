package com.seninadin.herascan.ui.components

import android.text.format.Formatter
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.paging.LoadState
import androidx.paging.compose.LazyPagingItems
import androidx.paging.compose.itemKey
import com.seninadin.herascan.DocumentWork
import com.seninadin.herascan.ExportPreview
import com.seninadin.herascan.R
import com.seninadin.herascan.RestorePreview
import com.seninadin.herascan.db.ScanSearchResult
import com.seninadin.herascan.pdf.PdfExportOptions
import com.seninadin.herascan.pdf.PdfQuality

@Composable
fun DocumentSearchField(query: String, onQuery: (String) -> Unit) {
    OutlinedTextField(
        value = query,
        onValueChange = onQuery,
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
        shape = MaterialTheme.shapes.medium,
        label = { Text(stringResource(R.string.document_search)) },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) IconButton(onClick = { onQuery("") }) {
                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.clear_search))
            }
        }
    )
}

fun LazyGridScope.documentSearchResultItems(
    items: LazyPagingItems<ScanSearchResult>,
    onOpen: (ScanSearchResult) -> Unit
) {
    items(
        count = items.itemCount,
        key = items.itemKey { "search_${it.scan.id}" },
        span = { GridItemSpan(maxLineSpan) },
        contentType = { "search_result" }
    ) { index ->
        val match = items[index] ?: return@items
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.medium,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onOpen(match) }
        ) {
            Row(
                modifier = Modifier.padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                DocumentPreviewImage(
                    scanId = match.scan.id,
                    thumbnailUri = match.scan.thumbnailUri,
                    pdfUri = match.scan.pdfUri,
                    contentDescription = match.scan.title,
                    widthPx = 132,
                    heightPx = 180,
                    placeholderIconSize = 20.dp,
                    modifier = Modifier
                        .size(width = 44.dp, height = 60.dp)
                        .clip(RoundedCornerShape(6.dp))
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = match.scan.title,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    match.pageIndex?.let {
                        Text(
                            text = stringResource(R.string.page_number, it + 1),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    match.excerpt?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }
    item(
        key = "search_state",
        span = { GridItemSpan(maxLineSpan) },
        contentType = "search_state"
    ) {
        val state = items.loadState
        when {
            state.refresh is LoadState.Error || state.append is LoadState.Error ->
                TextButton(onClick = items::retry) { Text(stringResource(R.string.retry)) }
            state.refresh is LoadState.Loading || state.append is LoadState.Loading ->
                LinearProgressIndicator(Modifier.fillMaxWidth())
            items.itemCount == 0 -> Text(
                text = stringResource(R.string.no_document_matches),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp)
            )
        }
    }
}

@Composable
fun DocumentWorkDialog(work: DocumentWork, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = {},
        title = { Text(stringResource(R.string.document_working)) },
        text = {
            if (work.total > 0) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LinearProgressIndicator(
                        progress = { (work.current.toFloat() / work.total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text("${work.current} / ${work.total}")
                }
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable
fun BackupDisclosureDialog(onChooseDestination: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_create)) },
        text = { Text(stringResource(R.string.backup_disclosure)) },
        confirmButton = { TextButton(onClick = onChooseDestination) { Text(stringResource(R.string.continue_button)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable
fun BackupRestoreDialog(preview: RestorePreview, onRestore: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.backup_restore)) },
        text = { Text(stringResource(R.string.backup_preview, preview.total, preview.added, preview.duplicates)) },
        confirmButton = {
            TextButton(onClick = onRestore, enabled = preview.added > 0) {
                Text(stringResource(R.string.backup_restore))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable
fun PdfOptionsDialog(
    onPrepare: (PdfExportOptions) -> Unit,
    onDismiss: () -> Unit,
    initial: PdfExportOptions = PdfExportOptions()
) {
    var searchable by rememberSaveable { mutableStateOf(initial.searchable) }
    var quality by rememberSaveable { mutableStateOf(initial.quality) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.pdf_export_options)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Row(
                    Modifier.fillMaxWidth().selectable(
                        selected = searchable, role = Role.Checkbox, onClick = { searchable = !searchable }
                    ).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = searchable, onCheckedChange = null)
                    Text(stringResource(R.string.pdf_searchable), Modifier.padding(start = 12.dp))
                }
                PdfQuality.entries.forEach { choice ->
                    val label = when (choice) {
                        PdfQuality.ORIGINAL -> R.string.pdf_quality_original
                        PdfQuality.SMALL -> R.string.pdf_quality_small
                        PdfQuality.BALANCED -> R.string.pdf_quality_balanced
                        PdfQuality.HIGH -> R.string.pdf_quality_high
                    }
                    Row(
                        Modifier.fillMaxWidth().selectable(
                            selected = quality == choice, role = Role.RadioButton, onClick = { quality = choice }
                        ).heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = quality == choice, onClick = null)
                        Text(stringResource(label), Modifier.padding(start = 12.dp))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onPrepare(PdfExportOptions(searchable, quality)) }) {
                Text(stringResource(R.string.pdf_prepare))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable
fun PdfExportPreviewDialog(
    preview: ExportPreview,
    onSave: () -> Unit,
    onShare: () -> Unit,
    onView: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val result = preview.result
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.pdf_export_options)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(preview.fileName)
                Text(stringResource(
                    R.string.pdf_export_size,
                    Formatter.formatFileSize(context, preview.bytes),
                    Formatter.formatFileSize(context, preview.originalBytes)
                ))
                if (result.protectedDocument) Text(stringResource(R.string.pdf_protected_original))
                if (result.failedPages.isNotEmpty()) {
                    Text(stringResource(R.string.pdf_ocr_partial, result.failedPages.joinToString(", ") { (it + 1).toString() }))
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.retry)) }
                }
                TextButton(onClick = onView) { Text(stringResource(R.string.view_pdf)) }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onShare) { Text(stringResource(R.string.share)) }
                TextButton(onClick = onSave) { Text(stringResource(R.string.save)) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable
fun LongScanWarningDialog(
    pageCount: Int,
    maxPages: Int,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Default.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary
            )
        },
        title = { Text(stringResource(R.string.long_scan_warning_title)) },
        text = { Text(stringResource(R.string.long_scan_warning_body, pageCount, maxPages)) },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.understood))
            }
        }
    )
}
