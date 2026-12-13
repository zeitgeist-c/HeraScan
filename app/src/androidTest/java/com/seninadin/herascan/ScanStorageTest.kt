package com.seninadin.herascan

import android.app.Application
import android.content.ContentUris
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.content.ContentResolver
import android.provider.MediaStore
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.seninadin.herascan.data.ScanRepository
import com.seninadin.herascan.db.HeraScanDatabase
import com.seninadin.herascan.db.ScanHistory
import com.seninadin.herascan.utils.deletePrivateCopies
import com.seninadin.herascan.utils.savePdfToDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ScanStorageTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application

    @Test
    fun failedPageCopyRollsBackPrivateFilesAndLeavesNamingOpen() = runBlocking {
        val pdf = createPdf()
        val before = privateFiles()
        val db = Room.inMemoryDatabaseBuilder(app, HeraScanDatabase::class.java).build()
        try {
            val model = MainViewModel(app, ScanRepository(db.scanHistoryDao()))
            val missingPage = Uri.fromFile(File(app.cacheDir, UUID.randomUUID().toString()))
            saveScan(model, "Copy failure", Uri.fromFile(pdf), listOf(missingPage))

            assertTrue(model.uiState.value.showRenameDialog)
            assertTrue(loadHistory(db).isEmpty())
            assertEquals(before, privateFiles())
        } finally {
            db.close()
            pdf.delete()
        }
    }

    @Test
    fun sameNamedScansKeepIndependentCopiesAndReuseTheFirstPageForTheCover() = runBlocking {
        val pdf = createPdf()
        val image = File.createTempFile("page", ".jpg", app.cacheDir).apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val db = Room.inMemoryDatabaseBuilder(app, HeraScanDatabase::class.java).build()
        try {
            val model = MainViewModel(app, ScanRepository(db.scanHistoryDao()))
            repeat(2) {
                saveScan(model, "Same title", Uri.fromFile(pdf), listOf(Uri.fromFile(image)))
                assertFalse(model.uiState.value.showRenameDialog)
            }
            val history = loadHistory(db)
            assertEquals(2, history.size)
            assertNotEquals(history[0].pdfUri, history[1].pdfUri)
            assertNotEquals(history[0].thumbnailUri, history[1].thumbnailUri)
            history.forEach { scan ->
                assertEquals(scan.thumbnailUri, JSONArray(scan.pageUrisJson).getString(0))
                app.contentResolver.openInputStream(Uri.parse(scan.pdfUri))!!.use {
                    assertArrayEquals(pdf.readBytes(), it.readBytes())
                }
            }
            deletePrivateCopies(app, history[0].pdfUri, history[0].thumbnailUri)
            app.contentResolver.openInputStream(Uri.parse(history[1].pdfUri))!!.use {
                assertArrayEquals(pdf.readBytes(), it.readBytes())
            }
        } finally {
            loadHistory(db).forEach { deletePrivateCopies(app, it.pdfUri, it.thumbnailUri) }
            db.close()
            pdf.delete()
            image.delete()
        }
    }

    @Test
    @SdkSuppress(minSdkVersion = 30)
    fun exportsMatchPublishedMediaStoreRowsAndFailedCopiesLeaveNoRow() = runBlocking {
        val pdf = createPdf()
        val id = "HeraScanAudit-${UUID.randomUUID()}"
        val export = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val resolver = app.contentResolver
        fun exportedRows(): List<Uri> = resolver.query(
            export,
            arrayOf(MediaStore.MediaColumns._ID),
            Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("$id%"))
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            },
            null
        )!!.use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(ContentUris.withAppendedId(export, cursor.getLong(0)))
            }
        }
        try {
            assertTrue(savePdfToDevice(app, Uri.fromFile(pdf), id).isSuccess)
            assertTrue(savePdfToDevice(app, Uri.fromFile(pdf), id).isSuccess)
            assertTrue(savePdfToDevice(app, Uri.fromFile(File(app.cacheDir, "$id-missing")), "$id-invalid").isFailure)
            val publishedRows = exportedRows()
            assertEquals(2, publishedRows.size)
            publishedRows.forEach { uri ->
                resolver.query(uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.IS_PENDING), null, null, null)!!.use {
                    assertTrue(it.moveToFirst())
                    assertEquals("Documents/HeraScan/", it.getString(0))
                    assertEquals(0, it.getInt(1))
                }
                resolver.openInputStream(uri)!!.use { assertArrayEquals(pdf.readBytes(), it.readBytes()) }
            }
        } finally {
            exportedRows().forEach { resolver.delete(it, null, null) }
            pdf.delete()
        }
    }

    private suspend fun saveScan(model: MainViewModel, title: String, pdf: Uri, images: List<Uri>) {
        withContext(Dispatchers.Main) {
            model.updateScanResults(images, pdf, title)
            model.saveCurrentScanToHistory()
            assertTrue(model.uiState.value.isSaving)
        }
        withTimeout(10_000) { model.uiState.first { !it.isSaving } }
    }

    private suspend fun loadHistory(db: HeraScanDatabase): List<ScanHistory> {
        val result = db.scanHistoryDao().getScansPagingSource().load(
            PagingSource.LoadParams.Refresh(null, 20, false)
        )
        check(result is PagingSource.LoadResult.Page)
        return result.data
    }

    private fun privateFiles(): Set<File> = listOf("pdfs", "images").flatMap { folder ->
        File(app.filesDir, folder).listFiles().orEmpty().toList()
    }.toSet()

    private fun createPdf(): File {
        val file = File.createTempFile("scan", ".pdf", app.cacheDir)
        val pdf = PdfDocument()
        try {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(200, 300, 1).create())
            pdf.finishPage(page)
            file.outputStream().use(pdf::writeTo)
        } finally {
            pdf.close()
        }
        return file
    }
}
