@file:Suppress("SpellCheckingInspection")
package com.seninadin.herascan.ui.components

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.seninadin.herascan.MainViewModel
import com.seninadin.herascan.R
import com.seninadin.herascan.ScanUiState
import com.seninadin.herascan.utils.savePdfToDevice
import com.seninadin.herascan.utils.rememberStoragePermissionGate
import com.seninadin.herascan.utils.shareFile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// ════════════════════════════════════════════════════════════════
//  Helper components
// ════════════════════════════════════════════════════════════════

/** Small section header — e.g. "ACTIVE SCAN" */
@Composable
internal fun SectionLabel(
    text: String,
    modifier: Modifier = Modifier
) {
    Text(
        text = text.uppercase(LocalConfiguration.current.locales[0]),
        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.08.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 2.dp, bottom = 8.dp)
    )
}

/** Page thumbnail — inside the scan card */
@Composable
private fun PageThumbnail(
    uri: Uri,
    index: Int,
    isFirst: Boolean
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box {
            // Card frame
            Card(
                shape = MaterialTheme.shapes.small,
                border = BorderStroke(
                    width = if (isFirst) 2.dp else 1.dp,
                    color = if (isFirst) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.outlineVariant
                ),
                modifier = Modifier.size(72.dp, 100.dp),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                AsyncImage(
                    model = rememberScanImageRequest(uri, 180, 250),
                    contentDescription = stringResource(R.string.scanned_page, index + 1),
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
            // Page number badge
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(4.dp)
                    .clip(MaterialTheme.shapes.extraSmall)
                    .background(
                        if (isFirst) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.surface.copy(alpha = 0.85f)
                    )
                    .padding(horizontal = 4.dp, vertical = 2.dp)
            ) {
                Text(
                    text = "${index + 1}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (isFirst) MaterialTheme.colorScheme.onPrimary
                            else MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = stringResource(R.string.page_number, index + 1),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** Green banner showing the PDF file */
@Composable
private fun PdfBanner(
    documentName: String,
    pageCount: Int,
    onView: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary.copy(alpha = 0.4f)),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // PDF ikonu
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.secondary),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.PictureAsPdf,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSecondary,
                    modifier = Modifier.size(16.dp)
                )
            }
            // Name and details
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "$documentName.pdf",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (pageCount > 0) {
                    Text(
                        text = stringResource(R.string.page_count_format, pageCount),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }
            // View button
            FilledTonalButton(
                onClick = onView,
                shape = MaterialTheme.shapes.small,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                modifier = Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.secondary,
                    contentColor = MaterialTheme.colorScheme.onSecondary
                )
            ) {
                Text(
                    text = stringResource(R.string.view_pdf),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

/** Style type for the action card */
private enum class ActionStyle { Primary, Secondary, Outlined }

/** Action card in the 2x2 grid */
@Composable
private fun ActionCard(
    icon: ImageVector,
    label: String,
    subtitle: String,
    style: ActionStyle,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val containerColor = when (style) {
        ActionStyle.Primary   -> MaterialTheme.colorScheme.primary
        ActionStyle.Secondary -> MaterialTheme.colorScheme.secondaryContainer
        ActionStyle.Outlined  -> MaterialTheme.colorScheme.surface
    }
    val labelColor = when (style) {
        ActionStyle.Primary   -> MaterialTheme.colorScheme.onPrimary
        ActionStyle.Secondary -> MaterialTheme.colorScheme.onSecondaryContainer
        ActionStyle.Outlined  -> MaterialTheme.colorScheme.onSurface
    }
    val iconTint = when (style) {
        ActionStyle.Primary   -> MaterialTheme.colorScheme.onPrimary
        ActionStyle.Secondary -> MaterialTheme.colorScheme.secondary
        ActionStyle.Outlined  -> MaterialTheme.colorScheme.primary
    }
    val iconBg = when (style) {
        ActionStyle.Primary   -> MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.18f)
        ActionStyle.Secondary -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.15f)
        ActionStyle.Outlined  -> MaterialTheme.colorScheme.primaryContainer
    }
    val borderColor = when (style) {
        ActionStyle.Primary   -> MaterialTheme.colorScheme.primary
        ActionStyle.Secondary -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.5f)
        ActionStyle.Outlined  -> MaterialTheme.colorScheme.outlineVariant
    }
    val subtitleColor = when (style) {
        ActionStyle.Primary   -> MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.65f)
        else                  -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Surface(
        onClick = onClick,
        shape = MaterialTheme.shapes.large,
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
        enabled = enabled,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(iconBg),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(14.dp)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = labelColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = subtitleColor,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** Amber full-width OCR button */
@Composable
private fun OcrActionRow(
    uiState: ScanUiState,
    viewModel: MainViewModel
) {
    Surface(
        onClick = {
            viewModel.extractTextFromAllImages()
        },
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.6f)),
        enabled = !uiState.isOcrLoading,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Amber ikon kutusu
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(MaterialTheme.shapes.medium)
                    .background(MaterialTheme.colorScheme.tertiaryContainer),
                contentAlignment = Alignment.Center
            ) {
                if (uiState.isOcrLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                } else {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.MenuBook,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            // Metin
            Column(modifier = Modifier.weight(1f)) {
                val count = uiState.pageCount ?: uiState.imageUris.size
                val title = if (count > 1)
                    stringResource(R.string.read_all_pages, count)
                else
                    stringResource(R.string.read_text)
                val subtitle = if (uiState.isOcrLoading && uiState.ocrTotal > 1)
                    "${stringResource(R.string.extracting_all)} (${uiState.ocrProgress}/${uiState.ocrTotal})"
                else
                    stringResource(R.string.ocr_description)

                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp)
                )
            }
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

// ════════════════════════════════════════════════════════════════
//  Main component
// ════════════════════════════════════════════════════════════════

@Composable
fun ActiveScanSection(
    uiState: ScanUiState,
    viewModel: MainViewModel,
    context: Context,
    scope: CoroutineScope,
    onExport: () -> Unit,
    onAppendPages: () -> Unit
) {
    val pages = uiState.pageCount ?: uiState.imageUris.size
    val thumbnails = uiState.imageUris.ifEmpty { listOfNotNull(uiState.thumbnailUri) }
    // ── Section header ─────────────────────────────────────────────
    SectionLabel(stringResource(R.string.current_scan))

    // ── Scan card ──────────────────────────────────────────────
    OutlinedCard(
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        colors = CardDefaults.outlinedCardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            // Card title
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 14.dp, top = 12.dp, bottom = 0.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = uiState.documentName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (pages > 0) {
                    Spacer(Modifier.width(8.dp))
                    Surface(
                        shape = MaterialTheme.shapes.extraLarge,
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            text = stringResource(R.string.page_count_badge, pages),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }
                }
                Spacer(Modifier.width(6.dp))
                Surface(
                    onClick = onAppendPages,
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = stringResource(R.string.add_pages),
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = stringResource(R.string.add_pages_short),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            // Page thumbnails
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                itemsIndexed(
                    items = thumbnails,
                    key = { index, uri -> "${index}_$uri" }
                ) { index, uri ->
                    PageThumbnail(
                        uri = uri,
                        index = index,
                        isFirst = index == 0
                    )
                }
            }

            // PDF Banner
            if (uiState.pdfUri != null) {
                PdfBanner(
                    documentName = uiState.documentName,
                    pageCount = pages,
                    onView = { viewModel.showPdfViewer() },
                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp)
                )
            }
        }
    }

    Spacer(Modifier.height(16.dp))

    // ── Actions section ────────────────────────────────────────────
    SectionLabel(stringResource(R.string.actions))

    val pdfSaveDeniedMsg = stringResource(R.string.save_permission_denied)
    val runSaveWithPermission = rememberStoragePermissionGate(
        onGranted = {
            val pdf = uiState.pdfUri
            if (pdf != null) {
                scope.launch {
                    val result = savePdfToDevice(context, pdf, uiState.documentName)
                    val savedName = result.getOrNull()
                    val message = if (savedName != null) {
                        context.getString(R.string.save_success, savedName)
                    } else {
                        context.getString(R.string.save_failed)
                    }
                    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                }
            }
        },
        onDenied = { Toast.makeText(context, pdfSaveDeniedMsg, Toast.LENGTH_SHORT).show() }
    )

    // Row 1: Share PDF · Save to device
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ActionCard(
            icon = Icons.Default.Share,
            label = stringResource(R.string.share_pdf),
            subtitle = stringResource(R.string.app_chooser),
            style = ActionStyle.Primary,
            enabled = uiState.pdfUri != null,
            modifier = Modifier.weight(1f),
            onClick = {
                uiState.pdfUri?.let { uri ->
                    scope.launch {
                        context.launchShareResult(
                            shareFile(context, uri, "application/pdf", uiState.documentName)
                        )
                    }
                }
            }
        )
        ActionCard(
            icon = Icons.Default.CheckCircle,
            label = stringResource(R.string.save_pdf),
            subtitle = stringResource(R.string.save_destination),
            style = ActionStyle.Secondary,
            enabled = uiState.pdfUri != null,
            modifier = Modifier.weight(1f),
            onClick = runSaveWithPermission
        )
    }

    Spacer(Modifier.height(8.dp))

    // Row 2: Share image · Preview PDF
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ActionCard(
            icon = Icons.Default.Image,
            label = stringResource(R.string.share_image),
            subtitle = stringResource(R.string.first_page),
            style = ActionStyle.Outlined,
            enabled = uiState.imageUris.isNotEmpty(),
            modifier = Modifier.weight(1f),
            onClick = {
                if (uiState.imageUris.isNotEmpty()) {
                    scope.launch {
                        context.launchShareResult(
                            shareFile(context, uiState.imageUris.first(), "image/jpeg", uiState.documentName)
                        )
                    }
                }
            }
        )
        ActionCard(
            icon = Icons.Default.PictureAsPdf,
            label = stringResource(R.string.view_pdf),
            subtitle = stringResource(R.string.in_app),
            style = ActionStyle.Outlined,
            enabled = uiState.pdfUri != null,
            modifier = Modifier.weight(1f),
            onClick = { viewModel.showPdfViewer() }
        )
    }

    if (uiState.pdfUri != null) {
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onExport, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.pdf_export_options))
        }
    }
    if (uiState.imageUris.isNotEmpty() || uiState.pdfUri != null || uiState.thumbnailUri != null) {
        Spacer(Modifier.height(8.dp))
        OcrActionRow(uiState = uiState, viewModel = viewModel)
        if (uiState.isOcrLoading) {
            TextButton(onClick = viewModel::cancelOcr) { Text(stringResource(R.string.cancel)) }
        }
    }
}
