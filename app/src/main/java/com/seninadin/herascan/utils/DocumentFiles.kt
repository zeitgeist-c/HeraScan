package com.seninadin.herascan.utils

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

private const val MAX_PDF_BYTES = 1024L * 1024 * 1024
private const val WORKING_FOLDER = "document_work"

internal suspend fun cleanStaleDocumentWork(context: Context) = withContext(Dispatchers.IO) {
    val expiredBefore = System.currentTimeMillis() - 2 * 24 * 60 * 60 * 1000L
    File(context.cacheDir, WORKING_FOLDER).listFiles().orEmpty().forEach {
        if (it.isFile && it.name.startsWith("document-") && it.lastModified() < expiredBefore) it.delete()
    }
}

internal fun createDocumentTempFile(context: Context, suffix: String): File {
    val folder = File(context.cacheDir, WORKING_FOLDER)
    if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) {
        throw IOException("Cannot create a document workspace")
    }
    return File.createTempFile("document-", suffix, folder)
}

internal suspend fun copyPdfToFile(context: Context, source: Uri, target: File) =
    withContext(Dispatchers.IO) {
        val input = context.contentResolver.openInputStream(source)
            ?: throw IOException("PDF source unavailable")
        input.use {
            target.outputStream().buffered().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var size = 0L
                while (true) {
                    ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    size += count
                    if (size > MAX_PDF_BYTES) throw IOException("PDF exceeds the import limit")
                    output.write(buffer, 0, count)
                }
                if (size == 0L) throw IOException("PDF source is empty")
            }
        }
    }

/** The destination is a newly created document from the system picker. */
internal suspend fun writeNewDocument(context: Context, destination: Uri, source: File) {
    val resolver = context.contentResolver
    try {
        withContext(Dispatchers.IO) {
            val stream = resolver.openOutputStream(destination, "wt")
                ?: throw IOException("Document destination unavailable")
            stream.buffered().use { output ->
                source.inputStream().buffered().use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                    ensureActive()
                }
            }
        }
    } catch (error: Exception) {
        // Never delete an arbitrary provider URI. Only a newly created SAF document is eligible.
        withContext(Dispatchers.IO + NonCancellable) {
            if (DocumentsContract.isDocumentUri(context, destination)) {
                runCatching { DocumentsContract.deleteDocument(resolver, destination) }
                    .onFailure { Logger.e("DocumentFiles", "Could not remove incomplete output", it) }
            }
        }
        throw error
    }
}

internal suspend fun createPdfCover(source: File, target: File) = withContext(Dispatchers.IO) {
    val descriptor = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
    val renderer = try {
        PdfRenderer(descriptor)
    } catch (failure: Exception) {
        descriptor.close()
        throw failure
    }
    renderer.use {
        it.openPage(0).use { page ->
            val scale = 480f / maxOf(page.width, page.height)
            val bitmap = Bitmap.createBitmap(
                (page.width * scale).roundToInt().coerceAtLeast(1),
                (page.height * scale).roundToInt().coerceAtLeast(1),
                Bitmap.Config.ARGB_8888
            )
            try {
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                target.outputStream().use { output ->
                    if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output)) {
                        throw IOException("Cannot encode the PDF cover")
                    }
                }
            } finally {
                bitmap.recycle()
            }
        }
    }
}
