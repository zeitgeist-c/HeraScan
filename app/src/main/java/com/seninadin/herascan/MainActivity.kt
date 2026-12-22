@file:Suppress("SpellCheckingInspection")
package com.seninadin.herascan

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.paging.compose.collectAsLazyPagingItems
import androidx.paging.LoadState
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.seninadin.herascan.data.ScanRepository
import com.seninadin.herascan.db.HeraScanDatabase
import com.seninadin.herascan.db.ScanHistory
import com.seninadin.herascan.pdf.PdfEngine
import com.seninadin.herascan.ui.components.*
import com.seninadin.herascan.ui.theme.HeraScanTheme
import com.seninadin.herascan.utils.AppLanguage
import com.seninadin.herascan.utils.DateFormats
import com.seninadin.herascan.utils.cleanupTempFiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.util.Date

class MainActivity : AppCompatActivity() {
    private var incomingPdf by mutableStateOf<Uri?>(null)

    override fun attachBaseContext(newBase: Context?) {
        // Set the startup locale before AppCompat wraps the Activity context.
        if (newBase != null) {
            AppLanguage.applyStoredOrDefault(newBase)
        }
        super.attachBaseContext(newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) incomingPdf = pdfFromIntent(intent)
        enableEdgeToEdge()
        setContent {
            // dynamicColor = false → Marka renkleri korunur
            HeraScanTheme(dynamicColor = false) {
                HeraScanApp(incomingPdf) { incomingPdf = null }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        incomingPdf = pdfFromIntent(intent)
    }

    private fun pdfFromIntent(intent: Intent): Uri? {
        if (intent.type != "application/pdf") return null
        @Suppress("DEPRECATION")
        val uri = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> runCatching {
                intent.getParcelableExtra<android.os.Parcelable>(Intent.EXTRA_STREAM) as? Uri
            }.getOrNull()
            else -> null
        }
        return uri?.takeIf { it.scheme == "content" }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HeraScanApp(incomingPdf: Uri? = null, onPdfConsumed: () -> Unit = {}) {
    val context = LocalContext.current
    val activity = remember { context as? Activity }

    LaunchedEffect(Unit) {
        cleanupTempFiles(context)
    }

    // ViewModel kurulumu
    val application = context.applicationContext as android.app.Application
    val dao         = remember { HeraScanDatabase.getDatabase(application).scanHistoryDao() }
    val repository  = remember { ScanRepository(dao) }
    val viewModel: MainViewModel = viewModel(
        factory = MainViewModelFactory(application, repository)
    )

    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val searchQuery by viewModel.searchQuery.collectAsStateWithLifecycle()
    val work by viewModel.documentWork.collectAsStateWithLifecycle()
    val restorePreview by viewModel.restorePreview.collectAsStateWithLifecycle()
    val exportPreview by viewModel.exportPreview.collectAsStateWithLifecycle()
    val longScanWarningPages by viewModel.longScanWarningPages.collectAsStateWithLifecycle()
    val pagingItems = viewModel.pagedScans.collectAsLazyPagingItems()
    val searchItems = viewModel.searchResults.collectAsLazyPagingItems()

    var toolsOpen by remember { mutableStateOf(false) }
    var backupDisclosure by rememberSaveable { mutableStateOf(false) }
    var pdfOptions by rememberSaveable { mutableStateOf(false) }
    var showingExport by rememberSaveable { mutableStateOf(false) }
    var scanToDelete by remember { mutableStateOf<ScanHistory?>(null) }
    var scanToRename by remember { mutableStateOf<ScanHistory?>(null) }

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope      = rememberCoroutineScope()
    val gridState  = rememberLazyGridState()

    // Language: persisted preference + first-launch step (English when unset).
    var langMenuOpen by remember { mutableStateOf(false) }
    var showLangOnboarding by remember { mutableStateOf(AppLanguage.savedTag(context) == null) }
    val locale = LocalConfiguration.current.locales[0]
    val activeLang = remember(locale) { AppLanguage.currentTag(context) }
    var pendingLang by rememberSaveable { mutableStateOf(activeLang) }

    // Toast events
    LaunchedEffect(viewModel.uiEvents) {
        viewModel.uiEvents.collect { event ->
            when (event) {
                is ScanUiEvent.ShowToastRes -> {
                    val message = event.count?.let { context.getString(event.resId, it) }
                        ?: context.getString(event.resId)
                    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                }
                is ScanUiEvent.Share -> context.launchShareResult(Result.success(event.intent))
            }
        }
    }

    // Scanner settings
    val scannerOptions = remember {
        GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(PdfEngine.MAX_PAGES)
            .setResultFormats(
                GmsDocumentScannerOptions.RESULT_FORMAT_JPEG,
                GmsDocumentScannerOptions.RESULT_FORMAT_PDF
            )
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()
    }
    val scanner   = remember { GmsDocumentScanning.getClient(scannerOptions) }

    val cancelMsg           = stringResource(R.string.scan_cancelled)
    val failMsg = stringResource(R.string.scanner_start_failed)
    var scannerOpen by rememberSaveable { mutableStateOf(false) }
    var pendingAppend by rememberSaveable { mutableStateOf(false) }
    var isLaunching by remember { mutableStateOf(false) }
    val defaultFileNamePrefix = stringResource(R.string.default_doc_name)
    val importPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.importPdf(it, defaultFileNamePrefix) }
    }
    val restorePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(viewModel::inspectBackup)
    }
    val backupPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        uri?.let(viewModel::createBackup)
    }
    val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        uri?.let(viewModel::savePdfExport)
    }

    LaunchedEffect(incomingPdf, work.running, uiState.isSaving) {
        if (incomingPdf != null && !work.running && !uiState.isSaving) {
            onPdfConsumed()
            viewModel.importPdf(incomingPdf, defaultFileNamePrefix)
        }
    }

    val scanLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val isAppend = pendingAppend
        pendingAppend = false
        scannerOpen = false
        if (result.resultCode == Activity.RESULT_OK) {
            val scanningResult = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
            val images = scanningResult?.pages?.map { it.imageUri }.orEmpty()
            val pdf = scanningResult?.pdf?.uri
            if (images.isEmpty() && pdf == null) {
                Toast.makeText(context, failMsg, Toast.LENGTH_LONG).show()
            } else if (isAppend) {
                viewModel.appendPagesToActiveScan(images, pdf)
            } else {
                val name = defaultFileNamePrefix + " " + DateFormats.formatScanTimestamp(
                    Date(), context.resources.configuration.locales[0]
                )
                viewModel.updateScanResults(images, pdf, name)
            }
        } else {
            val failed = result.resultCode != Activity.RESULT_CANCELED ||
                result.data?.hasExtra(ActivityResultContracts.StartIntentSenderForResult.EXTRA_SEND_INTENT_EXCEPTION) == true
            Toast.makeText(context, if (failed) failMsg else cancelMsg, Toast.LENGTH_SHORT).show()
        }
    }

    fun startScan(append: Boolean = false, existingPageCount: Int = 0) {
        if (activity == null || isLaunching || scannerOpen || uiState.isSaving || work.running) return
        val limit = if (append) (PdfEngine.MAX_PAGES - existingPageCount).coerceAtLeast(0) else PdfEngine.MAX_PAGES
        if (limit <= 0) {
            Toast.makeText(context, context.getString(R.string.max_pages_reached), Toast.LENGTH_LONG).show()
            return
        }
        val activeScanner = if (limit == PdfEngine.MAX_PAGES) {
            scanner
        } else {
            GmsDocumentScanning.getClient(
                GmsDocumentScannerOptions.Builder()
                    .setGalleryImportAllowed(true)
                    .setPageLimit(limit)
                    .setResultFormats(
                        GmsDocumentScannerOptions.RESULT_FORMAT_JPEG,
                        GmsDocumentScannerOptions.RESULT_FORMAT_PDF
                    )
                    .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                    .build()
            )
        }
        isLaunching = true
        pendingAppend = append
        scope.launch {
            try {
                val intentSender = activeScanner.getStartScanIntent(activity).await()
                scannerOpen = true
                scanLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                scannerOpen = false
                pendingAppend = false
                Toast.makeText(context, failMsg, Toast.LENGTH_LONG).show()
            } finally {
                isLaunching = false
            }
        }
    }

    val renderedPreview = exportPreview
    if (showingExport && renderedPreview != null && !work.running) {
        PdfViewerScreen(pdfUri = renderedPreview.uri, onClose = { showingExport = false })
        return
    }
    if (uiState.showPdfViewer && !work.running && !uiState.showRenameDialog && renderedPreview == null && restorePreview == null) {
        PdfViewerScreen(
            pdfUri = uiState.pdfUri,
            startPage = uiState.viewerPage,
            onClose = viewModel::dismissPdfViewer
        )
        return
    }

    Scaffold(
        topBar = {
            HeraScanTopBar(
                toolsEnabled = !work.running && !uiState.isSaving,
                toolsOpen = toolsOpen,
                onToolsOpenChange = { toolsOpen = it },
                onImportPdf = { importPicker.launch(arrayOf("application/pdf")) },
                onCreateBackup = { backupDisclosure = true },
                onRestoreBackup = { restorePicker.launch(arrayOf("*/*")) },
                langMenuOpen = langMenuOpen,
                onLangMenuOpenChange = { langMenuOpen = it },
                activeLang = activeLang,
                onSelectLanguage = { code -> AppLanguage.apply(context, code) }
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { startScan() },
                icon = {
                    Icon(
                        imageVector = Icons.Default.AddPhotoAlternate,
                        contentDescription = stringResource(R.string.new_scan_desc)
                    )
                },
                text = {
                    Text(
                        text = stringResource(R.string.new_scan),
                        fontWeight = FontWeight.SemiBold
                    )
                },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor   = MaterialTheme.colorScheme.onPrimary,
                shape          = MaterialTheme.shapes.large
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { paddingValues ->
        val hasActiveScan = uiState.imageUris.isNotEmpty() || uiState.pdfUri != null || uiState.thumbnailUri != null
        val showHistory = searchQuery.isBlank() &&
            (pagingItems.itemCount > 0 || pagingItems.loadState.refresh !is LoadState.NotLoading)

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            state = gridState,
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 96.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(
                key = "search_field",
                span = { GridItemSpan(maxLineSpan) },
                contentType = "search_field"
            ) {
                DocumentSearchField(searchQuery, viewModel::searchDocuments)
            }

            if (searchQuery.isNotBlank()) {
                documentSearchResultItems(searchItems) { hit ->
                    viewModel.searchDocuments("")
                    viewModel.openScanFromHistory(hit.scan, hit.pageIndex ?: 0)
                }
            } else {
                if (hasActiveScan) {
                    item(
                        key = "active_scan",
                        span = { GridItemSpan(maxLineSpan) },
                        contentType = "active_scan"
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            ActiveScanSection(
                                uiState = uiState,
                                viewModel = viewModel,
                                context = context,
                                scope = scope,
                                onExport = { pdfOptions = true },
                                onAppendPages = {
                                    startScan(
                                        append = true,
                                        existingPageCount = uiState.pageCount ?: uiState.imageUris.size
                                    )
                                }
                            )
                        }
                    }
                } else if (pagingItems.itemCount == 0 && pagingItems.loadState.refresh is LoadState.NotLoading) {
                    item(
                        key = "empty_state",
                        span = { GridItemSpan(maxLineSpan) },
                        contentType = "empty_state"
                    ) {
                        EmptyStateSection(onNewScan = { startScan() })
                    }
                }

                if (showHistory) {
                    if (hasActiveScan) {
                        item(
                            key = "history_divider",
                            span = { GridItemSpan(maxLineSpan) },
                            contentType = "divider"
                        ) {
                            HorizontalDivider(
                                color = MaterialTheme.colorScheme.outlineVariant,
                                thickness = 1.dp,
                                modifier = Modifier.padding(top = 8.dp)
                            )
                        }
                    }
                    historyGridItems(
                        pagingItems = pagingItems,
                        locale = locale,
                        onScanClick = { viewModel.openScanFromHistory(it) },
                        onAppendClick = { scan ->
                            val count = viewModel.prepareAppendForHistory(scan)
                            startScan(append = true, existingPageCount = count)
                        },
                        onDeleteClick = { scanToDelete = it },
                        onRenameClick = { scanToRename = it }
                    )
                }
            }
        }

        HistoryDialogs(
            scanToDelete = scanToDelete,
            scanToRename = scanToRename,
            onDismissDelete = { scanToDelete = null },
            onConfirmDelete = { scan ->
                viewModel.deleteScan(scan)
                scanToDelete = null
            },
            onDismissRename = { scanToRename = null },
            onConfirmRename = { scan, title ->
                viewModel.renameScan(scan, title)
                scanToRename = null
            }
        )

        // First-launch language step: ask with the English default when unset.
        if (showLangOnboarding) {
            AlertDialog(
                onDismissRequest = { /* cannot be dismissed without choosing */ },
                title = { Text(stringResource(R.string.onboarding_language_title)) },
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState())
                    ) {
                        Text(
                            text = stringResource(R.string.onboarding_language_desc),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(12.dp))
                        AppLanguage.LANGUAGES.forEach { (code, _, label) ->
                            val selected = code == pendingLang
                            TextButton(
                                onClick = { pendingLang = code },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(
                                    text = if (selected) "● $label" else label,
                                    fontWeight = if (selected) FontWeight.SemiBold else null,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        showLangOnboarding = false
                        AppLanguage.apply(context, pendingLang)
                    }) {
                        Text(stringResource(R.string.continue_button))
                    }
                }
            )
        }

        // OCR Bottom Sheet
        if (uiState.showBottomSheet) {
            ModalBottomSheet(
                onDismissRequest = { viewModel.dismissBottomSheet() },
                sheetState       = sheetState,
                shape            = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                containerColor   = MaterialTheme.colorScheme.surface,
                dragHandle = {
                    Box(
                        modifier = Modifier
                            .padding(top = 10.dp, bottom = 6.dp)
                            .size(width = 36.dp, height = 4.dp)
                    ) {
                        BottomSheetDefaults.DragHandle()
                    }
                }
            ) {
                OcrResultContent(uiState.extractedText, uiState.documentName, context)
            }
        }

        // Naming dialog
        if (uiState.showRenameDialog) {
            RenameDocumentDialog(uiState, viewModel)
        }

        when {
            work.running -> DocumentWorkDialog(work, viewModel::cancelDocumentWork)
            restorePreview != null -> BackupRestoreDialog(
                checkNotNull(restorePreview), viewModel::restoreBackup, viewModel::discardRestore
            )
            exportPreview != null -> PdfExportPreviewDialog(
                checkNotNull(exportPreview),
                onSave = { exportPreview?.fileName?.let(exportPicker::launch) },
                onShare = viewModel::sharePdfExport,
                onView = { showingExport = true },
                onRetry = { viewModel.discardExport(); pdfOptions = true },
                onDismiss = viewModel::discardExport
            )
            backupDisclosure -> BackupDisclosureDialog(
                onChooseDestination = {
                    backupDisclosure = false
                    backupPicker.launch("HeraScan-backup-${DateFormats.formatFileTimestamp(Date())}.zip")
                },
                onDismiss = { backupDisclosure = false }
            )
            pdfOptions -> PdfOptionsDialog(
                onPrepare = { options -> pdfOptions = false; viewModel.preparePdfExport(options) },
                onDismiss = { pdfOptions = false }
            )
            longScanWarningPages != null && !uiState.showRenameDialog -> LongScanWarningDialog(
                pageCount = checkNotNull(longScanWarningPages),
                maxPages = PdfEngine.MAX_PAGES,
                onDismiss = viewModel::dismissLongScanWarning
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HeraScanTopBar(
    toolsEnabled: Boolean,
    toolsOpen: Boolean,
    onToolsOpenChange: (Boolean) -> Unit,
    onImportPdf: () -> Unit,
    onCreateBackup: () -> Unit,
    onRestoreBackup: () -> Unit,
    langMenuOpen: Boolean,
    onLangMenuOpenChange: (Boolean) -> Unit,
    activeLang: String,
    onSelectLanguage: (String) -> Unit
) {
    CenterAlignedTopAppBar(
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
                        Icon(
                            imageVector = Icons.Default.DocumentScanner,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
                Column {
                    Text(
                        text = stringResource(R.string.app_name),
                        fontWeight = FontWeight.SemiBold,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "v${BuildConfig.VERSION_NAME}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        },
        colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        actions = {
            Box {
                IconButton(onClick = { onToolsOpenChange(true) }, enabled = toolsEnabled) {
                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.document_tools))
                }
                DropdownMenu(expanded = toolsOpen, onDismissRequest = { onToolsOpenChange(false) }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.pdf_import)) },
                        onClick = { onToolsOpenChange(false); onImportPdf() }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.backup_create)) },
                        onClick = { onToolsOpenChange(false); onCreateBackup() }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.backup_restore)) },
                        onClick = { onToolsOpenChange(false); onRestoreBackup() }
                    )
                }
            }
            IconButton(onClick = { onLangMenuOpenChange(true) }) {
                Icon(
                    imageVector = Icons.Default.Language,
                    contentDescription = stringResource(R.string.language_title)
                )
            }
            DropdownMenu(
                expanded = langMenuOpen,
                onDismissRequest = { onLangMenuOpenChange(false) }
            ) {
                AppLanguage.LANGUAGES.forEach { (code, _, label) ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = if (code == activeLang) "● $label" else label,
                                fontWeight = if (code == activeLang) FontWeight.SemiBold else null
                            )
                        },
                        onClick = {
                            onLangMenuOpenChange(false)
                            if (code != activeLang) onSelectLanguage(code)
                        }
                    )
                }
            }
        }
    )
}
