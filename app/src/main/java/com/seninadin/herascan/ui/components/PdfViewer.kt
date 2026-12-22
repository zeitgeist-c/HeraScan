@file:Suppress("SpellCheckingInspection")
package com.seninadin.herascan.ui.components

import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import com.seninadin.herascan.R
import com.seninadin.herascan.utils.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

private const val MAX_PDF_DIMENSION = 2048

private class PdfSession(private val renderer: PdfRenderer) : AutoCloseable {
    val pageCount = renderer.pageCount
    private var closed = false

    @Synchronized
    fun render(index: Int): Bitmap {
        check(!closed)
        return renderer.openPage(index).use { page ->
            val factor = min(2f, MAX_PDF_DIMENSION.toFloat() / maxOf(page.width, page.height))
            val bitmap = Bitmap.createBitmap(
                (page.width * factor).roundToInt().coerceAtLeast(1),
                (page.height * factor).roundToInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888
            )
            try {
                bitmap.eraseColor(android.graphics.Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                bitmap
            } catch (e: Exception) {
                bitmap.recycle()
                throw e
            }
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        renderer.close()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfViewerScreen(
    pdfUri: Uri?,
    startPage: Int = 0,
    onClose: () -> Unit
) {
    if (pdfUri == null) return

    val context = LocalContext.current
    var loadError by remember(pdfUri) { mutableStateOf(false) }
    var session by remember(pdfUri) { mutableStateOf<PdfSession?>(null) }
    val pageCount = session?.pageCount ?: 0

    LaunchedEffect(pdfUri) {
        var opened: PdfSession? = null
        try {
            withContext(Dispatchers.IO) {
                val fd = context.contentResolver.openFileDescriptor(pdfUri, "r")
                    ?: throw java.io.IOException("PDF descriptor unavailable")
                val renderer = try {
                    PdfRenderer(fd)
                } catch (e: Exception) {
                    runCatching { fd.close() }
                    throw e
                }
                opened = PdfSession(renderer)
                check(opened.pageCount > 0)
            }
            session = opened
            awaitCancellation()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.e("PdfViewer", "Unable to open PDF", e)
            loadError = true
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                runCatching { opened?.close() }.onFailure {
                    Logger.e("PdfViewer", "Unable to close PDF", it)
                }
            }
        }
    }

    BackHandler(onBack = onClose)

    Scaffold(
        topBar = {
            PdfViewerTopBar(
                pageCount = pageCount,
                onClose = onClose
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when {
                session == null && !loadError -> {
                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(
                            color = MaterialTheme.colorScheme.primary,
                            strokeWidth = 3.dp
                        )
                        Text(
                            text = stringResource(R.string.loading_pdf),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                loadError -> {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.errorContainer
                        ) {
                            Text(
                                text = stringResource(R.string.pdf_open_error),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                        TextButton(onClick = onClose) {
                            Text(
                                text = stringResource(R.string.back),
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }

                else -> {
                    LazyColumn(
                        state = rememberLazyListState(startPage.coerceIn(0, pageCount - 1)),
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(
                            count = pageCount,
                            key = { it }
                        ) { index ->
                            val opened = session ?: return@items
                            PdfPageCard(
                                session = opened,
                                pageIndex = index,
                                totalPages = pageCount,
                                contentDescription = stringResource(R.string.page_number, index + 1)
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PdfViewerTopBar(
    pageCount: Int,
    onClose: () -> Unit
) {
    CenterAlignedTopAppBar(
        title = {
            Text(
                text = stringResource(R.string.pdf_viewer),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        navigationIcon = {
            IconButton(onClick = onClose) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.back),
                    tint = MaterialTheme.colorScheme.onSurface
                )
            }
        },
        actions = {
            if (pageCount > 0) {
                Surface(
                    shape = MaterialTheme.shapes.extraLarge,
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.padding(end = 12.dp)
                ) {
                    Text(
                        text = "$pageCount ${stringResource(R.string.pages)}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
        },
        colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
            navigationIconContentColor = MaterialTheme.colorScheme.onSurface
        )
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PdfPageCard(
    session: PdfSession,
    pageIndex: Int,
    totalPages: Int,
    contentDescription: String
) {
    var bitmap by remember(session, pageIndex) { mutableStateOf<Bitmap?>(null) }
    var loadError by remember(session, pageIndex) { mutableStateOf(false) }

    LaunchedEffect(session, pageIndex) {
        try {
            val rendered = withContext(Dispatchers.IO) { session.render(pageIndex) }
            bitmap = rendered
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.e("PdfViewer", "Unable to render page $pageIndex", e)
            loadError = true
        }
    }

    DisposableEffect(session, pageIndex) {
        onDispose {
            bitmap?.recycle()
            bitmap = null
        }
    }

    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var imageSize by remember { mutableStateOf(IntSize.Zero) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 5f)
        val maxX = imageSize.width * (scale - 1) / 2
        val maxY = imageSize.height * (scale - 1) / 2
        offset = Offset(
            x = (offset.x + pan.x).coerceIn(-maxX, maxX),
            y = (offset.y + pan.y).coerceIn(-maxY, maxY)
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = 4.dp)
        ) {
            Surface(
                shape = MaterialTheme.shapes.extraSmall,
                color = MaterialTheme.colorScheme.surfaceVariant
            ) {
                Text(
                    text = stringResource(R.string.page_x_of_y, pageIndex + 1, totalPages),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
            if (scale > 1f) {
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.tertiaryContainer
                ) {
                    Text(
                        text = "${(scale * 100).toInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }
        }

        val currentBitmap = bitmap
        val imageBitmap = remember(currentBitmap) { currentBitmap?.asImageBitmap() }
        if (currentBitmap != null && imageBitmap != null && !loadError) {
            val doubleTap = Modifier.pointerInput(session, pageIndex) {
                detectTapGestures(
                    onDoubleTap = {
                        if (scale > 1f) {
                            scale = 1f
                            offset = Offset.Zero
                        } else {
                            scale = 2.5f
                        }
                    }
                )
            }
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .transformable(transform, canPan = { scale > 1f }, lockRotationOnZoomPan = true)
                    .then(doubleTap),
                shape = RoundedCornerShape(12.dp),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
            ) {
                Image(
                    bitmap = imageBitmap,
                    contentDescription = contentDescription,
                    modifier = Modifier
                        .fillMaxWidth()
                        .onSizeChanged { imageSize = it }
                        .graphicsLayer(
                            scaleX = scale,
                            scaleY = scale,
                            translationX = offset.x,
                            translationY = offset.y
                        )
                )
            }
        } else if (loadError) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 100.dp)
            ) {
                Box(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stringResource(R.string.page_load_error),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier.fillMaxWidth().aspectRatio(0.75f),
                contentAlignment = Alignment.Center
            ) { CircularProgressIndicator() }
        }

        if (scale > 1f) {
            TextButton(
                onClick = {
                    scale = 1f
                    offset = Offset.Zero
                },
                modifier = Modifier.align(Alignment.End)
            ) {
                Text(
                    text = stringResource(R.string.reset_zoom),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}
