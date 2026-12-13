package com.seninadin.herascan.utils

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.media.MediaScannerConnection
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import com.seninadin.herascan.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val TEMP_FILE_MAX_AGE_HOURS = 24L
private const val TAG = "FileUtils"

/** Upper bound for a copied share source (100 MB). */
private const val SHARE_SOURCE_MAX_BYTES = 100L * 1024 * 1024

/**
 * Resolves the empty document name in one place (DB title ↔ file name contract).
 * Saf fonksiyon — birim testli.
 */
fun resolveDocumentName(raw: String, fallback: String): String {
    val trimmed = raw.trim()
    return trimmed.ifBlank { fallback }
}

/**
 * Cleans old temp files. Runs in the caller's scope
 * (no orphaned CoroutineScope).
 */
suspend fun cleanupTempFiles(context: Context) {
    withContext(Dispatchers.IO) {
        val folders = listOf(
            File(context.cacheDir, "pdfs"),
            File(context.cacheDir, "images")
        ).filter { it.exists() }
        val maxAgeMillis = TimeUnit.HOURS.toMillis(TEMP_FILE_MAX_AGE_HOURS)
        val now = System.currentTimeMillis()

        folders.forEach { folder ->
            folder.listFiles()?.forEach { file ->
                runCatching {
                    if (file.isFile && now - file.lastModified() > maxAgeMillis) file.delete()
                }.onFailure { e ->
                    Logger.e(TAG, "Temporary file cleanup failed", e)
                }
            }
        }
    }
}

/**
 * Copies the source URI into app-private permanent storage (filesDir); history records
 * open both after device restarts and after [cleanupTempFiles].
 * cacheDir is not used: cache eviction deleted records older than 24 hours.
 * File names are uniquified per record: two same-named documents must not overwrite
 * each other's copy (wrong PDF shown / data loss on delete).
 * Returns: the copy's content URI, or null when copying fails.
 */
suspend fun copyUriToPrivateStorage(
    context: Context,
    sourceUri: Uri,
    folderName: String,
    fileName: String
): Uri? {
    return withContext(Dispatchers.IO) {
        var dest: File? = null
        try {
            val file = createUniqueFile(File(context.filesDir, folderName), fileName)
            dest = file
            val copied = context.contentResolver.openInputStream(sourceUri)?.use { input ->
                FileOutputStream(file).use { output -> input.copyTo(output) }
            } ?: 0L
            if (copied == 0L) throw IOException("Scan input is empty or unavailable")
            FileProvider.getUriForFile(
                context,
                "${context.applicationContext.packageName}.fileprovider",
                file
            )
        } catch (e: Exception) {
            dest?.let(::removeIncompleteFile)
            if (e is CancellationException) throw e
            Logger.e(TAG, "Private copy failed", e)
            null
        }
    }
}

/**
 * Deletes a history record's app-private copies (filesDir/images, filesDir/pdfs).
 * Touches only our own copies: external (scanner/MediaStore) URIs and
 * files the user saved on the device are preserved.
 */
fun deletePrivateCopies(context: Context, vararg uriStrings: String?) {
    val authority = "${context.applicationContext.packageName}.fileprovider"
    uriStrings.distinct().forEach uriLoop@{ raw ->
        if (raw.isNullOrBlank()) return@uriLoop
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return@uriLoop
        if (uri.scheme != "content" || uri.authority != authority) return@uriLoop
        val paths = uri.pathSegments
        if (paths.size != 2) return@uriLoop
        val folder = when (paths[0]) {
            "private_images" -> "images"
            "private_pdfs" -> "pdfs"
            else -> return@uriLoop
        }
        runCatching {
            val parent = File(context.filesDir, folder).canonicalFile
            val target = File(parent, paths[1]).canonicalFile
            if (target.parentFile == parent && target.isFile &&
                FileProvider.getUriForFile(context, authority, target) == uri) {
                removeIncompleteFile(target)
            }
        }.onFailure { e -> Logger.e(TAG, "Private copy cleanup failed", e) }
    }
}

/**
 * Creates a temporary URI for file sharing and returns the share Intent.
 */
suspend fun shareFile(
    context: Context,
    uri: Uri,
    mimeType: String,
    documentName: String
): Result<Intent> {
    return withContext(Dispatchers.IO) {
        var copiedFile: File? = null
        try {
            val mime = context.contentResolver.getType(uri) ?: mimeType
            val extension = if (mime == "application/pdf") ".pdf" else ".jpg"
            val folderName = if (mime == "application/pdf") "pdfs" else "images"

            val tempFolder = File(context.cacheDir, folderName)
            val baseName = resolveDocumentName(documentName, "HeraScan")
            val tempFile = createUniqueFile(tempFolder, baseName.toSafeFileName(extension))
            copiedFile = tempFile

            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > SHARE_SOURCE_MAX_BYTES) throw IOException("Sharing size limit exceeded")
                        output.write(buffer, 0, read)
                    }
                    if (total == 0L) throw IOException("Share input is empty")
                }
            } ?: throw IOException("Share input unavailable")

            val providerUri = FileProvider.getUriForFile(
                context,
                "${context.applicationContext.packageName}.fileprovider",
                tempFile
            )

            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, providerUri)
                clipData = ClipData.newRawUri("HeraScan", providerUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            
            Result.success(Intent.createChooser(shareIntent, context.getString(R.string.share_file_chooser)))
        } catch (e: Exception) {
            copiedFile?.let(::removeIncompleteFile)
            if (e is CancellationException) throw e
            Logger.e(TAG, "Share preparation failed", e)
            Result.failure(Exception(context.getString(R.string.save_failed)))
        }
    }
}

private fun createUniqueFile(folder: File, fileName: String): File {
    if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) {
        throw IOException("Unable to create document directory")
    }
    while (true) {
        val file = File(folder, uniqueFileName(fileName))
        if (file.createNewFile()) return file
    }
}

private fun removeIncompleteFile(file: File) {
    runCatching {
        if (file.exists() && !file.delete()) throw IOException("Unable to delete file")
    }.onFailure { Logger.e(TAG, "File cleanup failed", it) }
}

/**
 * MediaStore write pattern: insert → write → rollback.
 * Shared by `saveTextToFile` and `savePdfToDevice` (DUP-02).
 */
private suspend fun insertMediaFile(
    context: Context,
    displayName: String,
    mimeType: String,
    write: (OutputStream) -> Unit
): Result<String> {
    return withContext(Dispatchers.IO) {
        try {
            val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                writeScopedDocument(context, displayName, mimeType, write)
            } else {
                writeLegacyDocument(context, displayName, mimeType, write)
            }
            Result.success(name)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.e(TAG, "Document export failed", e)
            Result.failure(Exception(context.getString(R.string.save_failed)))
        }
    }
}

@androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
private fun writeScopedDocument(
    context: Context,
    displayName: String,
    mimeType: String,
    write: (OutputStream) -> Unit
): String {
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
        put(MediaStore.MediaColumns.IS_PENDING, 1)
        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/HeraScan/")
    }
    val uri = resolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        ?: throw IOException("Unable to allocate export")
    try {
        val output = resolver.openOutputStream(uri) ?: throw IOException("Export output unavailable")
        output.use(write)
        val published = resolver.update(uri, ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }, null, null)
        if (published != 1) throw IOException("Unable to publish export")
    } catch (e: Exception) {
        runCatching { resolver.delete(uri, null, null) }.onFailure {
            Logger.e(TAG, "Export rollback failed", it)
        }
        throw e
    }
    return runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull() ?: displayName
}

@Suppress("DEPRECATION")
private fun writeLegacyDocument(
    context: Context,
    displayName: String,
    mimeType: String,
    write: (OutputStream) -> Unit
): String {
    val documents = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
    val folder = File(documents, "HeraScan")
    if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) {
        throw IOException("Unable to create export directory")
    }
    val preferred = File(folder, displayName)
    val file = if (preferred.createNewFile()) preferred else createUniqueFile(folder, displayName)
    try {
        FileOutputStream(file).use(write)
    } catch (e: Exception) {
        removeIncompleteFile(file)
        throw e
    }
    MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(mimeType), null)
    return file.name
}

/**
 * Saves the OCR text to the device as a TXT file.
 * The name is made filesystem-safe before being written to MediaStore DISPLAY_NAME
 * (`:` `/` characters used to break the entry); same contract as PDF saving.
 */
suspend fun saveTextToFile(context: Context, text: String, fileName: String): Result<String> {
    val actualFileName = fileName.toSafeFileName(".txt")
    return insertMediaFile(context, actualFileName, "text/plain") { output ->
        output.write(text.toByteArray(Charsets.UTF_8))
    }
}

/**
 * Saves the PDF at the given URI into the device Documents folder.
 */
suspend fun savePdfToDevice(
    context: Context,
    sourceUri: Uri?,
    documentName: String
): Result<String> {
    if (sourceUri == null) {
        return Result.failure(Exception(context.getString(R.string.save_pdf_not_found)))
    }

    val fileName = resolveDocumentName(documentName, "HeraScan").toSafeFileName(".pdf")
    return insertMediaFile(context, fileName, "application/pdf") { output ->
        val copied = context.contentResolver.openInputStream(sourceUri)?.use { input ->
            input.copyTo(output)
        } ?: 0L
        if (copied == 0L) throw IOException("PDF input is empty or unavailable")
    }
}

/**
 * Uniquifies the file name against the folder: `name.pdf` →
 * `name_ab12cd34.pdf`. Two same-named scans must not overwrite each other's private copy.
 */
internal fun uniqueFileName(fileName: String, suffix: String = UUID.randomUUID().toString().take(8)): String {
    val dot = fileName.lastIndexOf('.')
    return if (dot > 0) {
        "${fileName.substring(0, dot)}_$suffix${fileName.substring(dot)}"
    } else {
        "${fileName}_$suffix"
    }
}

internal fun String.toSafeFileName(extension: String): String {
    val normalizedExtension = if (extension.isEmpty() || extension.startsWith(".")) extension else ".$extension"
    val cleanTitle = trim()
    val nameWithoutExtension = if (cleanTitle.endsWith(normalizedExtension, ignoreCase = true)) {
        cleanTitle.dropLast(normalizedExtension.length)
    } else {
        cleanTitle
    }
    val safeName = nameWithoutExtension
        .replace(Regex("[\\\\/:*?\"<>|\\p{Cc}]"), "_")
        .trimStart('.', ' ')
        .limitFileNameBytes(200)
        .trimEnd('.', ' ')
        .ifBlank { "HeraScan" }

    return "$safeName$normalizedExtension"
}

private fun String.limitFileNameBytes(maxBytes: Int): String {
    var end = 0
    var remaining = maxBytes
    while (end < length) {
        val point = codePointAt(end)
        val bytes = when {
            point <= 0x7F -> 1
            point <= 0x7FF -> 2
            point <= 0xFFFF -> 3
            else -> 4
        }
        if (remaining < bytes) break
        remaining -= bytes
        end += Character.charCount(point)
    }
    return substring(0, end)
}
