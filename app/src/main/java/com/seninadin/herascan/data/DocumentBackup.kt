package com.seninadin.herascan.data

import android.content.Context
import android.net.Uri
import com.seninadin.herascan.db.ArchivedScan
import com.seninadin.herascan.db.ScanHistory
import com.seninadin.herascan.db.ScanOcrPage
import com.seninadin.herascan.utils.copyUriToPrivateStorage
import com.seninadin.herascan.utils.deletePrivateCopies
import com.seninadin.herascan.utils.writeNewDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

private const val FORMAT = "HeraScan"
private const val VERSION = 1
private const val MANIFEST = "manifest.json"
private const val MAX_DOCUMENTS = 10_000
private const val MAX_PAGES = 10_000
private const val MAX_ASSETS = 100_000
private const val MAX_ASSET_BYTES = 512L * 1024 * 1024
private const val MAX_ARCHIVE_BYTES = 16L * 1024 * 1024 * 1024
private const val MAX_MANIFEST_BYTES = 32L * 1024 * 1024
private val ASSET_NAME = Regex("files/[0-9]{1,6}")
private val SHA256 = Regex("[0-9a-f]{64}")

/**
 * Portable local backups contain immutable assets and a transactional metadata snapshot.
 * A verified restore is staged before user confirmation and imported additively.
 */
class DocumentBackup(context: Context, private val repository: ScanRepository) {
    private val app = context.applicationContext
    private val mutex = Mutex()

    suspend fun exportTo(destination: Uri): Int = mutex.withLock {
        withContext(Dispatchers.IO) {
            val staging = stagingDirectory()
            try {
                val snapshot = repository.getArchiveSnapshot()
                checkArchive(snapshot.size <= MAX_DOCUMENTS)
                val archive = File(staging, "backup.zip")
                writeArchive(snapshot, archive)
                checkArchive(readArchive(archive, null).size == snapshot.size)
                writeNewDocument(app, destination, archive)
                snapshot.size
            } finally {
                staging.deleteRecursively()
            }
        }
    }

    suspend fun prepareRestore(source: Uri): PreparedRestore = mutex.withLock {
        var staging: File? = null
        try {
            withContext(Dispatchers.IO) {
                val work = stagingDirectory().also { staging = it }
                val archive = File(work, "incoming.zip")
                val input = app.contentResolver.openInputStream(source) ?: throw IOException("Backup unavailable")
                input.use { archive.outputStream().use { output -> copyBounded(input, output, MAX_ARCHIVE_BYTES) } }
                val records = readArchive(archive, work)
                archive.delete()
                val missing = identifyNewRecords(records, repository.getArchiveSnapshot())
                PreparedRestore(work, records, missing.size)
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { staging?.deleteRecursively() }
            throw failure
        }
    }

    suspend fun restore(prepared: PreparedRestore): Int = mutex.withLock {
        withContext(Dispatchers.IO) {
            checkArchive(prepared.directory.isDirectory)
            val newRecords = identifyNewRecords(prepared.records, repository.getArchiveSnapshot())
            val copiedUris = mutableListOf<String>()
            var committed = false
            val session = UUID.randomUUID().toString()
            val journal = restoreJournal(session)
            try {
                suspend fun copy(asset: BackupAsset, folder: String, extension: String): String {
                    coroutineContext.ensureActive()
                    val source = Uri.fromFile(stagedAsset(prepared.directory, asset.path))
                    return withContext(NonCancellable) {
                        val copied = copyUriToPrivateStorage(app, source, folder, "restored-$session.$extension")
                            ?: throw IOException("Could not copy backup asset")
                        copied.toString().also(copiedUris::add)
                    }
                }
                val restored = newRecords.map { record ->
                    val pages = record.images.map { copy(it, "images", "jpg") }
                    val cover = record.thumbnail?.let { asset ->
                        val index = record.images.indexOf(asset)
                        if (index >= 0) pages[index] else copy(asset, "images", "jpg")
                    } ?: pages.firstOrNull()
                    ArchivedScan(
                        ScanHistory(
                            title = record.title,
                            dateMillis = record.date,
                            pdfUri = record.pdf?.let { copy(it, "pdfs", "pdf") },
                            thumbnailUri = cover,
                            pageUrisJson = JSONArray(pages).toString(),
                            pageCount = record.pageCount,
                            source = record.source,
                            documentKey = record.key
                        ),
                        record.ocr
                    )
                }
                coroutineContext.ensureActive()
                withContext(NonCancellable) {
                    val count = repository.restoreBatch(restored).size
                    committed = true
                    count
                }
            } finally {
                if (!committed) deletePrivateCopies(app, *copiedUris.toTypedArray())
                if (committed || restoreFiles(session).isEmpty()) journal.delete()
                prepared.close()
            }
        }
    }

    /** Reclaims files copied by a restore interrupted before its database transaction. */
    suspend fun recoverInterruptedRestores() = mutex.withLock {
        withContext(Dispatchers.IO) {
            val journals = File(app.noBackupFilesDir, "archive-restores").listFiles().orEmpty()
                .filter { it.isFile && runCatching { UUID.fromString(it.name).toString() == it.name }.getOrDefault(false) }
            if (journals.isEmpty()) return@withContext
            val referenced = repository.getStorageReferences().flatMap { scan ->
                listOfNotNull(scan.pdfUri, scan.thumbnailUri) + pageUris(scan)
            }.mapNotNull { Uri.parse(it).lastPathSegment }.toSet()
            journals.forEach { journal ->
                val stale = restoreFiles(journal.name).filter { it.name !in referenced }
                stale.forEach { it.delete() }
                if (stale.none { it.exists() }) journal.delete()
            }
        }
    }

    private fun restoreJournal(session: String): File {
        val directory = File(app.noBackupFilesDir, "archive-restores")
        checkArchive(directory.isDirectory || directory.mkdirs())
        return File(directory, session).also { checkArchive(it.createNewFile()) }
    }

    private fun restoreFiles(session: String): List<File> {
        val pattern = Regex("restored-${Regex.escape(session)}_[0-9a-f]{8}\\.(?:pdf|jpg)")
        return listOf("pdfs", "images").flatMap { folder ->
            File(app.filesDir, folder).listFiles().orEmpty().filter { it.isFile && pattern.matches(it.name) }
        }
    }

    private suspend fun writeArchive(snapshot: List<ArchivedScan>, archive: File) {
        ZipOutputStream(archive.outputStream().buffered()).use { zip ->
            val knownAssets = mutableMapOf<String, BackupAsset>()
            var assetBytes = 0L
            suspend fun writeAsset(rawUri: String): BackupAsset {
                knownAssets[rawUri]?.let { return it }
                checkArchive(knownAssets.size < MAX_ASSETS)
                val path = "files/${knownAssets.size}"
                zip.putNextEntry(ZipEntry(path))
                val input = app.contentResolver.openInputStream(Uri.parse(rawUri))
                    ?: throw IOException("A document asset is unavailable")
                val asset = input.use {
                    copyBounded(it, zip, minOf(MAX_ASSET_BYTES, MAX_ARCHIVE_BYTES - assetBytes), path)
                }
                checkArchive(asset.bytes > 0)
                assetBytes += asset.bytes
                zip.closeEntry()
                knownAssets[rawUri] = asset
                return asset
            }
            val records = snapshot.map { (scan, pages) ->
                val images = pageUris(scan).map { writeAsset(it) }
                val count = scan.pageCount ?: maxOf(images.size, (pages.maxOfOrNull { it.pageIndex } ?: -1) + 1)
                BackupRecord(
                    scan.documentKey, scan.title, scan.dateMillis, scan.source, count,
                    scan.pdfUri?.let { writeAsset(it) }, scan.thumbnailUri?.let { writeAsset(it) },
                    images, pages
                )
            }
            val manifest = JSONObject()
                .put("format", FORMAT)
                .put("version", VERSION)
                .put("documents", JSONArray(records.map { it.toJson() }))
                .toString().toByteArray(Charsets.UTF_8)
            checkArchive(manifest.size.toLong() <= MAX_MANIFEST_BYTES && assetBytes <= MAX_ARCHIVE_BYTES - manifest.size)
            zip.putNextEntry(ZipEntry(MANIFEST))
            zip.write(manifest)
            zip.closeEntry()
        }
        checkArchive(archive.length() <= MAX_ARCHIVE_BYTES)
    }

    private suspend fun readArchive(archive: File, staging: File?): List<BackupRecord> {
        ZipFile(archive).use { zip ->
            val entries = zip.entries()
            val names = mutableSetOf<String>()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val max = if (entry.name == MANIFEST) MAX_MANIFEST_BYTES else MAX_ASSET_BYTES
                checkArchive(!entry.isDirectory && (entry.name == MANIFEST || ASSET_NAME.matches(entry.name)))
                checkArchive(names.size <= MAX_ASSETS && names.add(entry.name) && entry.size in 1..max)
            }
            val manifestEntry = zip.getEntry(MANIFEST) ?: throw IOException("Backup manifest is missing")
            val manifestBytes = java.io.ByteArrayOutputStream()
            zip.getInputStream(manifestEntry).use { copyBounded(it, manifestBytes, MAX_MANIFEST_BYTES) }
            val manifest = JSONObject(manifestBytes.toString(Charsets.UTF_8.name()))
            checkArchive(manifest.getString("format") == FORMAT && manifest.getInt("version") == VERSION)
            val records = manifest.getJSONArray("documents").readList(MAX_DOCUMENTS, BackupRecord::fromJson)
            checkArchive(records.map { it.key }.distinct().size == records.size)
            val expected = mutableMapOf<String, BackupAsset>()
            records.forEach { record ->
                for (asset in listOfNotNull(record.pdf, record.thumbnail) + record.images) {
                    val previous = expected.putIfAbsent(asset.path, asset)
                    checkArchive(previous == null || previous == asset)
                    checkArchive(expected.size <= MAX_ASSETS)
                }
            }
            names.remove(MANIFEST)
            checkArchive(names == expected.keys)
            checkArchive(expected.values.sumOf { it.bytes } <= MAX_ARCHIVE_BYTES - manifestBytes.size())
            for ((path, asset) in expected) {
                val entry = zip.getEntry(path)
                checkArchive(entry.size == asset.bytes)
                val extracted = zip.getInputStream(entry).use { input ->
                    if (staging == null) copyBounded(input, DISCARD, asset.bytes, path)
                    else stagedAsset(staging, path).outputStream().use { output ->
                        copyBounded(input, output, asset.bytes, path)
                    }
                }
                checkArchive(extracted == asset)
            }
            return records
        }
    }

    private suspend fun identifyNewRecords(
        records: List<BackupRecord>,
        existing: List<ArchivedScan>
    ): List<BackupRecord> {
        val installed = existing.associateBy { it.scan.documentKey }
        val selected = mutableListOf<BackupRecord>()
        val reserved = installed.keys.toMutableSet()
        for (record in records) {
            val current = installed[record.key]?.scan
            if (current == null && reserved.add(record.key)) {
                selected += record
                continue
            }
            if (current != null && hasSameAssets(current, record)) continue
            val fingerprint = record.assetFingerprint()
            var attempt = 0
            while (true) {
                val candidate = UUID.nameUUIDFromBytes(
                    "${record.key}:$fingerprint:${attempt++}".toByteArray(Charsets.UTF_8)
                ).toString()
                if (reserved.add(candidate)) {
                    selected += record.copy(key = candidate)
                    break
                }
                if (installed[candidate]?.scan?.let { hasSameAssets(it, record) } == true) break
            }
        }
        return selected
    }

    private suspend fun hasSameAssets(installed: ScanHistory, archive: BackupRecord): Boolean {
        suspend fun matches(uri: String?, asset: BackupAsset?): Boolean {
            if (uri == null || asset == null) return uri == null && asset == null
            return try {
                app.contentResolver.openInputStream(Uri.parse(uri))?.use {
                    copyBounded(it, DISCARD, MAX_ASSET_BYTES, asset.path) == asset
                } ?: false
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            }
        }
        val images = pageUris(installed)
        return images.size == archive.images.size && matches(installed.pdfUri, archive.pdf) &&
            images.indices.all { matches(images[it], archive.images[it]) } &&
            (images.isNotEmpty() || matches(installed.thumbnailUri, archive.thumbnail))
    }

    private fun stagingDirectory(): File {
        val root = File(app.cacheDir, "archive")
        checkArchive(root.isDirectory || root.mkdirs())
        root.listFiles()?.filter { entry ->
            entry.name.startsWith("backup-") && System.currentTimeMillis() - entry.lastModified() > 86_400_000L
        }?.forEach { it.deleteRecursively() }
        return File(root, "backup-${UUID.randomUUID()}").also { checkArchive(it.mkdir()) }
    }

    class PreparedRestore internal constructor(
        internal val directory: File,
        internal val records: List<BackupRecord>,
        val newCount: Int
    ) : Closeable {
        val documentCount: Int get() = records.size
        val duplicateCount: Int get() = documentCount - newCount
        override fun close() { directory.deleteRecursively() }
    }
}

internal data class BackupAsset(val path: String, val bytes: Long, val sha256: String) {
    fun toJson() = JSONObject().put("path", path).put("size", bytes).put("sha256", sha256)

    companion object {
        fun fromJson(json: JSONObject): BackupAsset = BackupAsset(
            json.getString("path"), json.getLong("size"), json.getString("sha256")
        ).also { checkArchive(ASSET_NAME.matches(it.path) && it.bytes in 1..MAX_ASSET_BYTES && SHA256.matches(it.sha256)) }
    }
}

internal data class BackupRecord(
    val key: String,
    val title: String,
    val date: Long,
    val source: String,
    val pageCount: Int,
    val pdf: BackupAsset?,
    val thumbnail: BackupAsset?,
    val images: List<BackupAsset>,
    val ocr: List<ScanOcrPage>
) {
    fun assetFingerprint(): String = JSONArray(
        listOf(pdf?.sha256, thumbnail?.takeIf { images.isEmpty() }?.sha256) + images.map { it.sha256 }
    ).toString()

    fun toJson() = JSONObject()
        .put("key", key).put("title", title).put("date", date).put("source", source).put("pageCount", pageCount)
        .put("pdf", pdf?.toJson() ?: JSONObject.NULL)
        .put("thumbnail", thumbnail?.toJson() ?: JSONObject.NULL)
        .put("images", JSONArray(images.map { it.toJson() }))
        .put("ocr", JSONArray(ocr.map { page ->
            JSONObject().put("page", page.pageIndex)
                .put("text", page.text ?: JSONObject.NULL)
                .put("geometry", page.geometryJson ?: JSONObject.NULL)
        }))

    companion object {
        fun fromJson(json: JSONObject): BackupRecord {
            val result = BackupRecord(
                json.getString("key"), json.getString("title"), json.getLong("date"),
                json.getString("source"), json.getInt("pageCount"),
                json.optJSONObject("pdf")?.let(BackupAsset::fromJson),
                json.optJSONObject("thumbnail")?.let(BackupAsset::fromJson),
                json.getJSONArray("images").readList(MAX_PAGES, BackupAsset::fromJson),
                json.getJSONArray("ocr").readList(MAX_PAGES) {
                    ScanOcrPage(0, it.getInt("page"), it.optionalString("text"), it.optionalString("geometry"))
                }
            )
            checkArchive(result.key.length in 1..128 && result.title.isNotBlank())
            checkArchive(result.source == "scan" || result.source == "pdf")
            checkArchive(result.pageCount in result.images.size..MAX_PAGES)
            checkArchive(result.pdf != null || result.thumbnail != null || result.images.isNotEmpty())
            checkArchive(result.ocr.all { it.pageIndex in 0 until result.pageCount })
            checkArchive(result.ocr.map { it.pageIndex }.distinct().size == result.ocr.size)
            return result
        }
    }
}

private fun pageUris(scan: ScanHistory): List<String> =
    scan.pageUrisJson?.let { raw ->
        val pages = JSONArray(raw)
        checkArchive(pages.length() <= MAX_PAGES)
        (0 until pages.length()).map { pages.getString(it) }
    }.orEmpty()

private fun JSONObject.optionalString(key: String): String? = if (isNull(key)) null else getString(key)

private fun <T> JSONArray.readList(limit: Int, decode: (JSONObject) -> T): List<T> {
    checkArchive(length() <= limit)
    return (0 until length()).map { decode(getJSONObject(it)) }
}

private fun stagedAsset(staging: File, path: String): File = File(staging, "asset-${path.substringAfter('/')}")

private fun checkArchive(valid: Boolean) {
    if (!valid) throw IOException("Invalid or unsupported HeraScan backup")
}

private suspend fun copyBounded(input: InputStream, output: OutputStream, limit: Long, path: String = ""): BackupAsset {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var bytes = 0L
    while (true) {
        coroutineContext.ensureActive()
        val read = input.read(buffer)
        if (read < 0) break
        bytes += read
        checkArchive(bytes <= limit)
        output.write(buffer, 0, read)
        digest.update(buffer, 0, read)
    }
    return BackupAsset(path, bytes, digest.digest().joinToString("") { "%02x".format(it) })
}

private val DISCARD = object : OutputStream() {
    override fun write(b: Int) = Unit
    override fun write(b: ByteArray, off: Int, len: Int) = Unit
}
