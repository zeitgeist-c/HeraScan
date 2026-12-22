package com.seninadin.herascan.ui.components

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import coil.size.Scale
import com.seninadin.herascan.R
import com.seninadin.herascan.utils.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

private const val PDF_THUMB_MAX_DIMENSION = 480f
private const val PDF_THUMB_JPEG_QUALITY = 82
internal const val PDF_THUMBS_DIR = "pdf_thumbs"

@OptIn(ExperimentalCoroutinesApi::class)
private val pdfThumbDispatcher = Dispatchers.IO.limitedParallelism(2)

/** Returns the cached JPEG path for a document's rendered PDF first page. */
internal fun pdfThumbCacheFile(context: Context, scanId: Long): File =
    File(File(context.cacheDir, PDF_THUMBS_DIR), "thumb_${scanId}.jpg")

/**
 * Renders page 0 of [pdfUriString] into [target] using a throttled IO dispatcher
 * so scrolling through many documents without thumbnails does not spike CPU/RAM.
 */
suspend fun renderPdfFirstPageThumb(
    context: Context,
    pdfUriString: String,
    target: File
): File? = withContext(pdfThumbDispatcher) {
    if (target.isFile && target.length() > 0L) return@withContext target
    val parent = target.parentFile ?: return@withContext null
    if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) return@withContext null

    val uri = runCatching { Uri.parse(pdfUriString) }.getOrNull() ?: return@withContext null
    var tempFile: File? = null
    try {
        val fd = context.contentResolver.openFileDescriptor(uri, "r") ?: return@withContext null
        val renderer = try {
            PdfRenderer(fd)
        } catch (error: Exception) {
            runCatching { fd.close() }
            throw error
        }
        renderer.use { pdf ->
            if (pdf.pageCount <= 0) return@withContext null
            pdf.openPage(0).use { page ->
                val maxSide = maxOf(page.width, page.height).coerceAtLeast(1)
                val scale = PDF_THUMB_MAX_DIMENSION / maxSide
                val width = (page.width * scale).roundToInt().coerceAtLeast(1)
                val height = (page.height * scale).roundToInt().coerceAtLeast(1)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(android.graphics.Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    val staged = File.createTempFile("thumb-", ".tmp", parent)
                    tempFile = staged
                    staged.outputStream().use { out ->
                        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, PDF_THUMB_JPEG_QUALITY, out)) {
                            return@withContext null
                        }
                    }
                    if (!staged.renameTo(target)) {
                        staged.copyTo(target, overwrite = true)
                        staged.delete()
                    }
                    tempFile = null
                    target
                } finally {
                    bitmap.recycle()
                }
            }
        }
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        Logger.e("ScanImages", "Unable to render PDF thumbnail", error)
        null
    } finally {
        tempFile?.delete()
    }
}

/**
 * Coil image requests from one place (DUP-04): fast RGB_565 decode, inexact fill sizing,
 * and brief crossfade to keep list scrolling smooth.
 */
@Composable
fun rememberScanImageRequest(data: Any?, width: Int, height: Int): ImageRequest {
    val context = LocalContext.current
    return remember(context, data, width, height) {
        ImageRequest.Builder(context)
            .data(data)
            .size(width, height)
            .precision(Precision.INEXACT)
            .scale(Scale.FILL)
            .bitmapConfig(Bitmap.Config.RGB_565)
            .crossfade(120)
            .build()
    }
}

/**
 * Renders a document's first-page preview. Falls back to rendering page 1 of [pdfUri]
 * into cache when [thumbnailUri] is missing or fails to decode, and shows a styled icon
 * placeholder instead of a blank box while loading or on permanent failure.
 */
@Composable
fun DocumentPreviewImage(
    scanId: Long,
    thumbnailUri: String?,
    pdfUri: String?,
    contentDescription: String,
    widthPx: Int,
    heightPx: Int,
    modifier: Modifier = Modifier,
    placeholderIconSize: Dp = 28.dp
) {
    val context = LocalContext.current
    var thumbFailed by remember(scanId, thumbnailUri) { mutableStateOf(false) }
    var pdfThumbFile by remember(scanId, pdfUri) { mutableStateOf<File?>(null) }
    val needsPdfFallback = thumbnailUri.isNullOrBlank() || thumbFailed

    if (needsPdfFallback && !pdfUri.isNullOrBlank()) {
        LaunchedEffect(scanId, pdfUri) {
            pdfThumbFile = renderPdfFirstPageThumb(
                context = context,
                pdfUriString = pdfUri,
                target = pdfThumbCacheFile(context, scanId)
            )
        }
    }

    Box(
        modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        when {
            !thumbnailUri.isNullOrBlank() && !thumbFailed -> {
                AsyncImage(
                    model = rememberScanImageRequest(thumbnailUri, widthPx, heightPx),
                    contentDescription = contentDescription,
                    contentScale = ContentScale.Crop,
                    onError = { thumbFailed = true },
                    modifier = Modifier.fillMaxSize()
                )
            }
            pdfThumbFile != null -> {
                AsyncImage(
                    model = rememberScanImageRequest(pdfThumbFile, widthPx, heightPx),
                    contentDescription = contentDescription,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
            else -> {
                Icon(
                    imageVector = if (pdfUri != null) Icons.Default.PictureAsPdf else Icons.Default.Description,
                    contentDescription = contentDescription,
                    tint = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                    modifier = Modifier.size(placeholderIconSize)
                )
            }
        }
    }
}

/**
 * Share result from one place (DUP-03): opens the chooser on success,
 * shows a fixed user message on failure (no internals leak).
 */
fun Context.launchShareResult(result: Result<Intent>) {
    val share = result.mapCatching { startActivity(it) }
    share.exceptionOrNull()?.let { error ->
        Logger.e("HeraScanShare", "Unable to open share chooser", error)
        Toast.makeText(
            this,
            getString(R.string.share_error, getString(R.string.operation_failed)),
            Toast.LENGTH_SHORT
        ).show()
    }
}
