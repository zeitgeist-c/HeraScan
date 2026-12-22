package com.seninadin.herascan

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.seninadin.herascan.data.ScanRepository
import com.seninadin.herascan.data.DocumentBackup
import com.seninadin.herascan.data.DocumentBackup.PreparedRestore
import com.seninadin.herascan.db.ScanHistory
import com.seninadin.herascan.db.ScanOcrPage
import com.seninadin.herascan.db.ScanSearchResult
import com.seninadin.herascan.pdf.PdfEngine
import com.seninadin.herascan.pdf.PdfExportOptions
import com.seninadin.herascan.pdf.PdfExportResult
import com.seninadin.herascan.pdf.PdfTextLine
import com.seninadin.herascan.utils.Logger
import com.seninadin.herascan.utils.copyPdfToFile
import com.seninadin.herascan.utils.cleanStaleDocumentWork
import com.seninadin.herascan.utils.copyUriToPrivateStorage
import com.seninadin.herascan.utils.createDocumentTempFile
import com.seninadin.herascan.utils.createPdfCover
import com.seninadin.herascan.utils.deletePrivateCopies
import com.seninadin.herascan.utils.resolveDocumentName
import com.seninadin.herascan.utils.shareFile
import com.seninadin.herascan.utils.toSafeFileName
import com.seninadin.herascan.utils.writeNewDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class ScanUiState(
    val imageUris: List<Uri> = emptyList(),
    val pdfUri: Uri? = null,
    val thumbnailUri: Uri? = null,
    val pageCount: Int? = null,
    val source: String = ScanHistory.SOURCE_SCAN,
    val viewerPage: Int = 0,
    val extractedText: String = "",
    val isOcrLoading: Boolean = false,
    val ocrProgress: Int = 0,
    val ocrTotal: Int = 0,
    val showBottomSheet: Boolean = false,
    val showRenameDialog: Boolean = false,
    val showPdfViewer: Boolean = false,
    val isSaving: Boolean = false,
    val documentName: String = ""
)

data class DocumentWork(
    val running: Boolean = false,
    val current: Int = 0,
    val total: Int = 0
)

data class RestorePreview(val total: Int, val added: Int, val duplicates: Int)

data class ExportPreview(
    val fileName: String,
    val uri: Uri,
    val bytes: Long,
    val originalBytes: Long,
    val result: PdfExportResult
)

sealed class ScanUiEvent {
    data class ShowToastRes(val resId: Int, val count: Int? = null) : ScanUiEvent()
    data class Share(val intent: Intent) : ScanUiEvent()
}

private const val TAG = "MainViewModel"

/** Page count threshold after which the user sees a heat/storage notice. */
const val LONG_SCAN_WARNING_THRESHOLD = 100

/** Separator joining multi-page OCR texts (also written to TXT output). */
private const val PAGE_SEPARATOR = "\n\n---\n\n"

class MainViewModel(
    application: Application,
    private val repository: ScanRepository
) : AndroidViewModel(application) {

    private val recognizer = lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }
    private val pdfEngine by lazy { PdfEngine(application) }
    private val backup by lazy { DocumentBackup(application, repository) }

    private val _uiState = MutableStateFlow(ScanUiState())
    val uiState: StateFlow<ScanUiState> = _uiState.asStateFlow()
    private val _documentWork = MutableStateFlow(DocumentWork())
    val documentWork = _documentWork.asStateFlow()
    private val _restorePreview = MutableStateFlow<RestorePreview?>(null)
    val restorePreview = _restorePreview.asStateFlow()
    private val _exportPreview = MutableStateFlow<ExportPreview?>(null)
    val exportPreview = _exportPreview.asStateFlow()
    private val _longScanWarningPages = MutableStateFlow<Int?>(null)
    val longScanWarningPages = _longScanWarningPages.asStateFlow()
    private val warnedDocIds = mutableSetOf<Long>()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery = _searchQuery.asStateFlow()

    private val _uiEvents = MutableSharedFlow<ScanUiEvent>(extraBufferCapacity = 1)
    val uiEvents = _uiEvents.asSharedFlow()

    /** Running OCR job — a new scan/OCR cancels the old one (stale-response guard). */
    private var ocrJob: Job? = null

    private var activeHistoryId: Long? = null
    private var documentJob: Job? = null
    private var importedFiles: List<File> = emptyList()
    private var pendingRestore: PreparedRestore? = null
    private var exportedPdf: File? = null

    val pagedScans: Flow<PagingData<ScanHistory>> = repository.getScansPaged()
        .cachedIn(viewModelScope)

    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    val searchResults: Flow<PagingData<ScanSearchResult>> = searchQuery
        .debounce { if (it.isBlank()) 0L else 200L }
        .distinctUntilChanged()
        .flatMapLatest { value ->
            if (value.isBlank()) kotlinx.coroutines.flow.flowOf(PagingData.empty())
            else repository.searchScansPaged(value)
        }
        .cachedIn(viewModelScope)

    init {
        viewModelScope.launch {
            try {
                cleanStaleDocumentWork(application)
                backup.recoverInterruptedRestores()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Logger.e(TAG, "Backup recovery failed", error)
            }
        }
    }

    fun searchDocuments(query: String) {
        _searchQuery.value = query.take(200)
    }

    fun updateScanResults(images: List<Uri>, pdf: Uri?, defaultName: String) {
        // Empty scanner results cannot be saved and must never open the naming dialog.
        if (_uiState.value.isSaving || (images.isEmpty() && pdf == null)) return
        ocrJob?.cancel()
        releaseImportedFiles()
        activeHistoryId = null
        warnedDocIds.remove(-1L)
        _uiState.value = ScanUiState(
            imageUris = images,
            pdfUri = pdf,
            pageCount = images.size.takeIf { it > 0 },
            documentName = defaultName,
            showRenameDialog = true
        )
        maybeWarnLongScan(null, images.size)
    }

    fun dismissLongScanWarning() {
        _longScanWarningPages.value = null
    }

    private fun maybeWarnLongScan(docId: Long?, pageCount: Int) {
        val key = docId ?: -1L
        if (pageCount >= LONG_SCAN_WARNING_THRESHOLD && warnedDocIds.add(key)) {
            _longScanWarningPages.value = pageCount
        }
    }

    /**
     * Loads a history document into active state (without opening the PDF viewer)
     * so the scanner can append pages to it. Returns its current page count.
     */
    fun prepareAppendForHistory(scan: ScanHistory): Int {
        if (_uiState.value.isSaving || _documentWork.value.running) return 0
        val images = historyPageUris(scan).mapNotNull(::parseStoredUri)
        val thumbnail = parseStoredUri(scan.thumbnailUri)
        val pdf = parseStoredUri(scan.pdfUri)
        if (images.isEmpty() && thumbnail == null && pdf == null) {
            _uiEvents.tryEmit(ScanUiEvent.ShowToastRes(R.string.operation_failed))
            return 0
        }
        ocrJob?.cancel()
        releaseImportedFiles()
        activeHistoryId = scan.id
        val currentCount = scan.pageCount ?: images.size
        _uiState.value = ScanUiState(
            imageUris = images,
            pdfUri = pdf,
            thumbnailUri = thumbnail,
            pageCount = currentCount.takeIf { it > 0 },
            source = scan.source,
            documentName = scan.title,
            showPdfViewer = false
        )
        return currentCount
    }

    /**
     * Appends newly scanned pages (and merges PDFs when present) to the active document.
     * For saved history documents, copies new files to private storage, verifies the merge
     * before committing the Room update, and cleans up temporary/old files safely.
     */
    fun appendPagesToActiveScan(newImages: List<Uri>, newPdf: Uri?) {
        if (newImages.isEmpty() && newPdf == null) return
        val current = _uiState.value
        val historyId = activeHistoryId
        val app = getApplication<Application>()
        ocrJob?.cancel()

        runDocumentWork(R.string.append_pages_failed) {
            val currentCount = current.pageCount ?: current.imageUris.size
            if (historyId == null) {
                var existingPdfTemp: File? = null
                var addedPdfTemp: File? = null
                var mergedPdfTemp: File? = null
                var keepMerged = false
                try {
                    val finalPdfUri: Uri?
                    val mergedCount: Int?
                    if (current.pdfUri != null && newPdf != null) {
                        val first = createDocumentTempFile(app, ".pdf").also { existingPdfTemp = it }
                        val second = createDocumentTempFile(app, ".pdf").also { addedPdfTemp = it }
                        val merged = createDocumentTempFile(app, ".pdf").also { mergedPdfTemp = it }
                        copyPdfToFile(app, current.pdfUri, first)
                        copyPdfToFile(app, newPdf, second)
                        mergedCount = pdfEngine.mergePdfs(first, second, merged)
                        ensureActive()
                        importedFiles = importedFiles + merged
                        keepMerged = true
                        finalPdfUri = Uri.fromFile(merged)
                    } else if (current.pdfUri == null && newPdf != null) {
                        val staged = createDocumentTempFile(app, ".pdf").also { addedPdfTemp = it }
                        copyPdfToFile(app, newPdf, staged)
                        mergedCount = pdfEngine.inspect(staged)
                        ensureActive()
                        importedFiles = importedFiles + staged
                        keepMerged = true
                        finalPdfUri = Uri.fromFile(staged)
                    } else {
                        finalPdfUri = current.pdfUri
                        mergedCount = null
                    }
                    val combinedImages = current.imageUris + newImages
                    val combinedCount = mergedCount ?: combinedImages.size.takeIf { it > 0 }
                    val addedCount = ((combinedCount ?: 0) - currentCount).coerceAtLeast(newImages.size)
                    _uiState.update {
                        it.copy(
                            imageUris = combinedImages,
                            pdfUri = finalPdfUri,
                            thumbnailUri = current.thumbnailUri ?: combinedImages.firstOrNull(),
                            pageCount = combinedCount
                        )
                    }
                    _uiEvents.emit(ScanUiEvent.ShowToastRes(R.string.pages_added_success, addedCount))
                    maybeWarnLongScan(null, combinedCount ?: 0)
                } finally {
                    existingPdfTemp?.delete()
                    if (!keepMerged) {
                        addedPdfTemp?.delete()
                        mergedPdfTemp?.delete()
                    } else if (mergedPdfTemp != null) {
                        addedPdfTemp?.delete()
                    }
                }
            } else {
                val copiedUris = mutableListOf<String>()
                var committed = false
                var existingPdfTemp: File? = null
                var addedPdfTemp: File? = null
                var mergedPdfTemp: File? = null
                try {
                    val result = withContext(Dispatchers.IO) {
                        suspend fun copyPrivate(uri: Uri, folder: String, name: String): String {
                            ensureActive()
                            return withContext(NonCancellable) {
                                val copied = copyUriToPrivateStorage(app, uri, folder, name)
                                    ?: throw IOException("Unable to copy appended scan into private storage")
                                copied.toString().also(copiedUris::add)
                            }
                        }

                        val safeBase = current.documentName.toSafeFileName("")
                        val existingImageCount = current.imageUris.size
                        val copiedNewImages = newImages.mapIndexed { idx, uri ->
                            copyPrivate(uri, "images", "${safeBase}_p${existingImageCount + idx + 1}.jpg")
                        }

                        val replacedOldPdf = current.pdfUri?.toString()
                        var shouldDeleteOldPdf = false
                        val finalPdfString: String?
                        val mergedCount: Int?

                        if (current.pdfUri != null && newPdf != null) {
                            val first = createDocumentTempFile(app, ".pdf").also { existingPdfTemp = it }
                            val second = createDocumentTempFile(app, ".pdf").also { addedPdfTemp = it }
                            val merged = createDocumentTempFile(app, ".pdf").also { mergedPdfTemp = it }
                            copyPdfToFile(app, current.pdfUri, first)
                            copyPdfToFile(app, newPdf, second)
                            mergedCount = pdfEngine.mergePdfs(first, second, merged)
                            finalPdfString = copyPrivate(Uri.fromFile(merged), "pdfs", "$safeBase.pdf")
                            shouldDeleteOldPdf = true
                        } else if (current.pdfUri == null && newPdf != null) {
                            val staged = createDocumentTempFile(app, ".pdf").also { addedPdfTemp = it }
                            copyPdfToFile(app, newPdf, staged)
                            mergedCount = pdfEngine.inspect(staged)
                            finalPdfString = copyPrivate(Uri.fromFile(staged), "pdfs", "$safeBase.pdf")
                        } else {
                            finalPdfString = replacedOldPdf
                            mergedCount = null
                        }

                        val allPageStrings = current.imageUris.map(Uri::toString) + copiedNewImages
                        val finalPageCount = mergedCount ?: (currentCount + newImages.size)
                        val finalThumbnail = current.thumbnailUri?.toString() ?: allPageStrings.firstOrNull()

                        ensureActive()
                        withContext(NonCancellable) {
                            val updated = repository.updateScanFiles(
                                id = historyId,
                                pdfUri = finalPdfString,
                                thumbnailUri = finalThumbnail,
                                pageUrisJson = JSONArray(allPageStrings).toString(),
                                pageCount = finalPageCount,
                                dateMillis = System.currentTimeMillis()
                            )
                            if (updated <= 0) throw IOException("History record no longer exists")
                            committed = true
                            if (shouldDeleteOldPdf && replacedOldPdf != null) {
                                deletePrivateCopies(app, replacedOldPdf)
                            }
                        }
                        Triple(allPageStrings, finalPdfString, Pair(finalThumbnail, finalPageCount))
                    }

                    val (allPages, pdfStr, thumbAndCount) = result
                    val (thumbStr, finalCount) = thumbAndCount
                    val addedCount = (finalCount - currentCount).coerceAtLeast(newImages.size)
                    _uiState.update {
                        it.copy(
                            imageUris = allPages.mapNotNull(::parseStoredUri),
                            pdfUri = parseStoredUri(pdfStr),
                            thumbnailUri = parseStoredUri(thumbStr),
                            pageCount = finalCount
                        )
                    }
                    _uiEvents.emit(ScanUiEvent.ShowToastRes(R.string.pages_added_success, addedCount))
                    maybeWarnLongScan(historyId, finalCount)
                } finally {
                    existingPdfTemp?.delete()
                    addedPdfTemp?.delete()
                    mergedPdfTemp?.delete()
                    if (!committed) {
                        deletePrivateCopies(app, *copiedUris.toTypedArray())
                    }
                }
            }
        }
    }

    fun updateDocumentName(name: String) {
        _uiState.update { if (it.isSaving) it else it.copy(documentName = name) }
    }

    fun dismissRenameDialog() {
        if (_uiState.value.isSaving) return
        if (importedFiles.isNotEmpty()) {
            releaseImportedFiles()
            _uiState.value = ScanUiState()
        } else {
            _uiState.update { it.copy(showRenameDialog = false) }
        }
    }

    fun dismissBottomSheet() {
        _uiState.update { it.copy(showBottomSheet = false, extractedText = "") }
    }

    fun showPdfViewer() {
        _uiState.update { if (it.pdfUri == null) it else it.copy(showPdfViewer = true) }
    }

    fun openScanFromHistory(scan: ScanHistory, pageIndex: Int = 0) {
        if (_uiState.value.isSaving) return
        val images = historyPageUris(scan).mapNotNull(::parseStoredUri)
        val thumbnail = parseStoredUri(scan.thumbnailUri)
        val pdf = parseStoredUri(scan.pdfUri)
        if (images.isEmpty() && thumbnail == null && pdf == null) {
            _uiEvents.tryEmit(ScanUiEvent.ShowToastRes(R.string.operation_failed))
            return
        }
        ocrJob?.cancel()
        releaseImportedFiles()
        activeHistoryId = scan.id
        _uiState.value = ScanUiState(
            imageUris = images,
            pdfUri = pdf,
            thumbnailUri = thumbnail,
            pageCount = scan.pageCount ?: images.size.takeIf { it > 0 },
            source = scan.source,
            viewerPage = pageIndex,
            documentName = scan.title,
            showPdfViewer = pdf != null
        )
    }

    fun dismissPdfViewer() {
        _uiState.update { it.copy(showPdfViewer = false) }
    }

    /** Turns one image into text with ML Kit (shared core of both OCR flows — DUP-01). */
    private suspend fun recognizeImage(imageUri: Uri): Text {
        val context = getApplication<Application>()
        val image = withContext(Dispatchers.IO) {
            InputImage.fromFilePath(context, imageUri)
        }
        return recognize(image)
    }

    private suspend fun recognize(image: InputImage): Text = suspendCancellableCoroutine { continuation ->
        recognizer.value.process(image)
            .addOnSuccessListener(continuation::resume)
            .addOnFailureListener(continuation::resumeWithException)
            .addOnCanceledListener {
                continuation.resumeWithException(IOException("Text recognition was cancelled"))
            }
    }

    // The PDF engine owns and recycles the bitmap after the caller returns.
    private suspend fun recognizeBitmap(bitmap: Bitmap): Text = withContext(NonCancellable) {
        recognize(InputImage.fromBitmap(bitmap, 0))
    }

    private fun showOcrError() {
        _uiState.update {
            it.copy(
                extractedText = "",
                isOcrLoading = false,
                showBottomSheet = false
            )
        }
        _uiEvents.tryEmit(ScanUiEvent.ShowToastRes(R.string.ocr_failed))
    }

    fun extractTextFromImage(imageUri: Uri) {
        val index = _uiState.value.imageUris.indexOf(imageUri).coerceAtLeast(0)
        startOcr(listOf(index to imageUri), null)
    }

    fun extractTextFromAllImages() {
        val scan = _uiState.value
        val pages = scan.imageUris.ifEmpty {
            if (scan.pdfUri == null) listOfNotNull(scan.thumbnailUri) else emptyList()
        }
        val pdf = scan.pdfUri.takeIf { pages.isEmpty() }
        if (pages.isNotEmpty() || pdf != null) {
            startOcr(pages.mapIndexed { index, uri -> index to uri }, pdf)
        }
    }

    fun cancelOcr() {
        ocrJob?.cancel()
        _uiState.update { it.copy(isOcrLoading = false) }
    }

    private fun startOcr(imagePages: List<Pair<Int, Uri>>, pdf: Uri?) {
        if (_uiState.value.isOcrLoading) return
        ocrJob?.cancel()
        val scanId = activeHistoryId
        val app = getApplication<Application>()
        _uiState.update {
            it.copy(isOcrLoading = true, showBottomSheet = false, extractedText = "", ocrProgress = 0, ocrTotal = imagePages.size)
        }
        ocrJob = viewModelScope.launch {
            var stagedPdf: File? = null
            try {
                val saved = scanId?.let { repository.getOcrPages(it) }.orEmpty()
                val completed = saved.filter { it.text != null }.associateBy { it.pageIndex }
                val results = sortedMapOf<Int, String>()
                var failed = 0
                var processed = 0
                val total: Int

                suspend fun record(index: Int, result: Result<String>) = withContext(Dispatchers.Main.immediate) {
                    val error = result.exceptionOrNull()
                    if (error is CancellationException) throw error
                    val value = result.getOrNull()
                    if (error != null) {
                        Logger.e(TAG, "OCR page failed (index=$index)", error)
                        failed++
                    }
                    if (scanId != null && activeHistoryId == scanId && completed[index] == null) {
                        repository.saveOcrPage(ScanOcrPage(scanId, index, value))
                    }
                    if (value != null) results[index] = value
                    processed++
                    _uiState.update { it.copy(ocrProgress = processed) }
                }

                if (pdf != null) {
                    val file = createDocumentTempFile(app, ".pdf")
                    stagedPdf = file
                    copyPdfToFile(app, pdf, file)
                    total = pdfEngine.inspect(file)
                    _uiState.update { it.copy(ocrTotal = total) }
                    val pending = (0 until total).filterNot(completed::containsKey)
                    val existing = completed.filterKeys { it in 0 until total }
                    existing.forEach { (index, page) -> record(index, Result.success(page.text.orEmpty())) }
                    pdfEngine.visitPages(file, pending) { index, pageResult ->
                        val result = runCatching {
                            val page = pageResult.getOrThrow()
                            page.bitmap?.let { recognizeBitmap(it).text } ?: page.text
                        }
                        record(index, result)
                    }
                } else {
                    total = imagePages.size
                    imagePages.forEach { (index, uri) ->
                        ensureActive()
                        val result = completed[index]?.text?.let { Result.success(it) }
                            ?: runCatching { recognizeImage(uri).text }
                        record(index, result)
                    }
                }

                ensureActive()
                val text = results.values.filter { it.isNotBlank() }.joinToString(PAGE_SEPARATOR)
                _uiState.update { it.copy(extractedText = text, isOcrLoading = false, showBottomSheet = text.isNotBlank()) }
                when {
                    total > 1 && failed == total -> _uiEvents.emit(ScanUiEvent.ShowToastRes(R.string.ocr_all_pages_failed))
                    failed == 1 && total == 1 -> _uiEvents.emit(ScanUiEvent.ShowToastRes(R.string.ocr_failed))
                    failed > 0 -> _uiEvents.emit(ScanUiEvent.ShowToastRes(R.string.ocr_pages_failed, failed))
                    text.isBlank() -> _uiEvents.emit(ScanUiEvent.ShowToastRes(R.string.text_not_found))
                }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Logger.e(TAG, "OCR failed", error)
                showOcrError()
            } finally {
                stagedPdf?.delete()
            }
        }
    }

    fun importPdf(uri: Uri, fallbackName: String) = runDocumentWork(R.string.pdf_import_failed) {
        val app = getApplication<Application>()
        val pdf = createDocumentTempFile(app, ".pdf")
        var cover: File? = null
        var keep = false
        try {
            copyPdfToFile(app, uri, pdf)
            val count = pdfEngine.inspect(pdf)
            cover = createDocumentTempFile(app, ".jpg")
            createPdfCover(pdf, cover)
            val name = withContext(Dispatchers.IO) {
                runCatching {
                    app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null }
                }.getOrNull()
            }
            ensureActive()
            ocrJob?.cancel()
            releaseImportedFiles()
            importedFiles = listOf(pdf, cover)
            keep = true
            activeHistoryId = null
            warnedDocIds.remove(-1L)
            val title = name?.let { if (it.endsWith(".pdf", true)) it.dropLast(4) else it }
            _uiState.value = ScanUiState(
                pdfUri = Uri.fromFile(pdf),
                thumbnailUri = Uri.fromFile(cover),
                pageCount = count,
                source = ScanHistory.SOURCE_PDF,
                documentName = resolveDocumentName(title.orEmpty(), fallbackName),
                showRenameDialog = true
            )
            maybeWarnLongScan(null, count)
        } finally {
            if (!keep) {
                pdf.delete()
                cover?.delete()
            }
        }
    }

    fun createBackup(destination: Uri) = runDocumentWork(R.string.backup_failed) {
        val count = backup.exportTo(destination)
        _uiEvents.emit(ScanUiEvent.ShowToastRes(R.string.backup_created, count))
    }

    fun inspectBackup(source: Uri) = runDocumentWork(R.string.restore_failed) {
        discardRestore()
        val prepared = backup.prepareRestore(source)
        pendingRestore = prepared
        _restorePreview.value = RestorePreview(prepared.documentCount, prepared.newCount, prepared.duplicateCount)
    }

    fun restoreBackup() {
        val prepared = pendingRestore ?: return
        runDocumentWork(R.string.restore_failed) {
            try {
                val added = backup.restore(prepared)
                _uiEvents.emit(ScanUiEvent.ShowToastRes(R.string.restore_completed, added))
            } finally {
                withContext(Dispatchers.IO + NonCancellable) { prepared.close() }
                pendingRestore = null
                _restorePreview.value = null
            }
        }
    }

    fun discardRestore() {
        val prepared = pendingRestore
        pendingRestore = null
        _restorePreview.value = null
        if (prepared != null) viewModelScope.launch(Dispatchers.IO) { prepared.close() }
    }

    fun preparePdfExport(options: PdfExportOptions) {
        val scan = _uiState.value
        val pdf = scan.pdfUri ?: return
        runDocumentWork(R.string.save_failed) {
            discardExport()
            val app = getApplication<Application>()
            val source = createDocumentTempFile(app, ".pdf")
            var output: File? = null
            var keep = false
            try {
                val destination = createDocumentTempFile(app, ".pdf")
                output = destination
                copyPdfToFile(app, pdf, source)
                val result = pdfEngine.export(source, destination, options, ::recognizePdfLines) { current, total ->
                    _documentWork.update { it.copy(current = current, total = total) }
                }
                ensureActive()
                exportedPdf = destination
                keep = true
                _exportPreview.value = ExportPreview(
                    scan.documentName.toSafeFileName(".pdf"), Uri.fromFile(destination),
                    destination.length(), source.length(), result
                )
            } finally {
                source.delete()
                if (!keep) output?.delete()
            }
        }
    }

    fun savePdfExport(destination: Uri) {
        val file = exportedPdf ?: return
        runDocumentWork(R.string.save_failed) {
            writeNewDocument(getApplication(), destination, file)
            _uiEvents.emit(ScanUiEvent.ShowToastRes(R.string.pdf_export_saved))
            discardExport()
        }
    }

    fun sharePdfExport() {
        val file = exportedPdf ?: return
        val name = _exportPreview.value?.fileName ?: return
        runDocumentWork(R.string.save_failed) {
            val intent = shareFile(getApplication(), Uri.fromFile(file), "application/pdf", name).getOrThrow()
            _uiEvents.emit(ScanUiEvent.Share(intent))
            discardExport()
        }
    }

    fun discardExport() {
        exportedPdf?.delete()
        exportedPdf = null
        _exportPreview.value = null
    }

    fun cancelDocumentWork() {
        documentJob?.cancel()
    }

    private suspend fun recognizePdfLines(bitmap: Bitmap): List<PdfTextLine> =
        recognizeBitmap(bitmap).textBlocks.flatMap { block ->
            block.lines.mapNotNull { line ->
                line.boundingBox?.let { bounds ->
                    PdfTextLine(line.text, bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat())
                }
            }
        }

    private fun runDocumentWork(errorMessage: Int, action: suspend CoroutineScope.() -> Unit) {
        if (_documentWork.value.running || _uiState.value.isSaving) return
        _documentWork.value = DocumentWork(running = true)
        documentJob = viewModelScope.launch {
            try {
                action()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                Logger.e(TAG, "Document operation failed", error)
                _uiEvents.emit(ScanUiEvent.ShowToastRes(errorMessage))
            } finally {
                _documentWork.value = DocumentWork()
            }
        }
    }

    private fun releaseImportedFiles() {
        importedFiles.forEach { it.delete() }
        importedFiles = emptyList()
    }

    fun saveCurrentScanToHistory() {
        val currentState = _uiState.value
        if (!currentState.showRenameDialog || currentState.isSaving) return
        val context = getApplication<Application>()
        val fallbackName = context.getString(R.string.default_doc_name)
        val resolvedName = resolveDocumentName(currentState.documentName, fallbackName)
        if (currentState.documentName.isBlank()) {
            _uiEvents.tryEmit(ScanUiEvent.ShowToastRes(R.string.doc_name_required))
            return
        }

        _uiState.update { it.copy(isSaving = true) }
        viewModelScope.launch {
            try {
                val savedScan = persistScan(context, currentState, resolvedName)
                releaseImportedFiles()
                activeHistoryId = savedScan.id
                _uiState.update {
                    it.copy(
                        documentName = savedScan.title,
                        imageUris = historyPageUris(savedScan).map(Uri::parse),
                        pdfUri = savedScan.pdfUri?.let(Uri::parse),
                        thumbnailUri = savedScan.thumbnailUri?.let(Uri::parse),
                        showRenameDialog = false
                    )
                }
                _uiEvents.tryEmit(ScanUiEvent.ShowToastRes(R.string.saved_to_history))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Logger.e(TAG, "History save failed", e)
                _uiEvents.tryEmit(ScanUiEvent.ShowToastRes(R.string.save_history_failed))
            } finally {
                _uiState.update { it.copy(isSaving = false) }
            }
        }
    }

    private suspend fun persistScan(
        context: Application,
        scan: ScanUiState,
        title: String
    ): ScanHistory = withContext(Dispatchers.IO) {
        val copiedUris = mutableListOf<String>()
        var committed = false
        suspend fun copy(uri: Uri, folder: String, name: String): String {
            ensureActive()
            return withContext(NonCancellable) {
                val copied = copyUriToPrivateStorage(context, uri, folder, name)
                    ?: throw IOException("Unable to copy scan into private storage")
                copied.toString().also(copiedUris::add)
            }
        }

        try {
            val safeBase = title.toSafeFileName("")
            val pdf = scan.pdfUri?.let { copy(it, "pdfs", "$safeBase.pdf") }
            val pages = scan.imageUris.mapIndexed { index, uri ->
                copy(uri, "images", "${safeBase}_${index + 1}.jpg")
            }
            val thumbnail = pages.firstOrNull() ?: scan.thumbnailUri?.let {
                copy(it, "images", "${safeBase}_cover.jpg")
            }
            val history = ScanHistory(
                title = title,
                dateMillis = System.currentTimeMillis(),
                pdfUri = pdf,
                thumbnailUri = thumbnail,
                pageUrisJson = JSONArray(pages).toString(),
                source = scan.source,
                pageCount = scan.pageCount
            )
            ensureActive()
            // Finish the insertion and record its outcome together before deciding whether to clean up.
            withContext(NonCancellable) {
                val id = repository.insert(history)
                committed = true
                history.copy(id = id)
            }
        } finally {
            if (!committed) deletePrivateCopies(context, *copiedUris.toTypedArray())
        }
    }

    fun renameScan(scan: ScanHistory, newTitle: String) {
        val context = getApplication<Application>()
        val fallbackName = context.getString(R.string.default_doc_name)
        val resolved = resolveDocumentName(newTitle, fallbackName)
        if (newTitle.isBlank()) {
            _uiEvents.tryEmit(ScanUiEvent.ShowToastRes(R.string.doc_name_required))
            return
        }
        viewModelScope.launch {
            try {
                val count = repository.rename(scan.id, resolved)
                if (count > 0 && activeHistoryId == scan.id) {
                    _uiState.update { it.copy(documentName = resolved) }
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Logger.e(TAG, "Record rename failed (id=${scan.id})", e)
                _uiEvents.tryEmit(ScanUiEvent.ShowToastRes(R.string.operation_failed))
            }
        }
    }

    fun deleteScan(scan: ScanHistory) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO + NonCancellable) {
                    repository.delete(scan)
                    deletePrivateCopies(
                        getApplication<Application>(),
                        scan.pdfUri, scan.thumbnailUri, *historyPageUris(scan).toTypedArray()
                    )
                    runCatching {
                        File(File(getApplication<Application>().cacheDir, "pdf_thumbs"), "thumb_${scan.id}.jpg").delete()
                    }
                }
                if (activeHistoryId == scan.id) {
                    ocrJob?.cancel()
                    activeHistoryId = null
                    _uiState.value = ScanUiState()
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                Logger.e(TAG, "Record delete failed (id=${scan.id})", e)
                _uiEvents.tryEmit(ScanUiEvent.ShowToastRes(R.string.operation_failed))
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        releaseImportedFiles()
        pendingRestore?.close()
        discardExport()
        if (recognizer.isInitialized()) recognizer.value.close()
    }
}

private fun historyPageUris(scan: ScanHistory): List<String> {
    val raw = scan.pageUrisJson ?: return emptyList()
    return try {
        val pages = JSONArray(raw)
        (0 until pages.length()).mapNotNull { pages.opt(it) as? String }
    } catch (e: JSONException) {
        Logger.e(TAG, "Invalid history page list (id=${scan.id})", e)
        emptyList()
    }
}

private fun parseStoredUri(raw: String?): Uri? = raw?.let(Uri::parse)?.takeIf {
    it.scheme == "content" || it.scheme == "file"
}

class MainViewModelFactory(
    private val application: Application,
    private val repository: ScanRepository
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return MainViewModel(application, repository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
