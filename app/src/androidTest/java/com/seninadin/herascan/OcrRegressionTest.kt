package com.seninadin.herascan

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.seninadin.herascan.data.ScanRepository
import com.seninadin.herascan.db.HeraScanDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class OcrRegressionTest {
    @Test
    fun recognizesLatinTextAndDoesNotCarryItIntoTheNextScan() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val db = Room.inMemoryDatabaseBuilder(app, HeraScanDatabase::class.java).build()
        val image = File.createTempFile("ocr-page", ".jpg", app.cacheDir)
        val models = ViewModelStore()
        try {
            val bitmap = Bitmap.createBitmap(1024, 512, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.drawColor(Color.WHITE)
                canvas.drawText("INVOICE 12345", 70f, 220f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 100f
                })
                image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            } finally {
                bitmap.recycle()
            }
            val model = withContext(Dispatchers.Main) {
                ViewModelProvider(models, MainViewModelFactory(app, ScanRepository(db.scanHistoryDao())))
                    .get(MainViewModel::class.java)
            }
            val uri = Uri.fromFile(image)
            withContext(Dispatchers.Main) {
                model.updateScanResults(listOf(uri), null, "Invoice")
                model.dismissRenameDialog()
                model.extractTextFromImage(uri)
            }
            val completed = withTimeout(30_000) { model.uiState.first { !it.isOcrLoading } }
            assertTrue(completed.extractedText, completed.extractedText.contains("INVOICE 12345"))
            assertTrue(completed.showBottomSheet)
            withContext(Dispatchers.Main) {
                model.extractTextFromImage(uri)
                model.updateScanResults(listOf(uri), null, "Next scan")
            }
            val next = model.uiState.value
            assertEquals("Next scan", next.documentName)
            assertFalse(next.isOcrLoading)
            assertFalse(next.showBottomSheet)
            assertEquals("", next.extractedText)
        } finally {
            withContext(Dispatchers.Main) { models.clear() }
            db.close()
            image.delete()
        }
    }
}
