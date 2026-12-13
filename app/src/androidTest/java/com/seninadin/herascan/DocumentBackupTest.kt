package com.seninadin.herascan

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.seninadin.herascan.data.DocumentBackup
import com.seninadin.herascan.data.ScanRepository
import com.seninadin.herascan.db.ArchivedScan
import com.seninadin.herascan.db.HeraScanDatabase
import com.seninadin.herascan.db.ScanHistory
import com.seninadin.herascan.db.ScanOcrPage
import com.seninadin.herascan.utils.deletePrivateCopies
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class DocumentBackupTest {
    private val app: Context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext

    @Test
    fun archiveRoundTripPreservesOcrAndAvoidsDuplicateRestore() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(app, HeraScanDatabase::class.java).build()
        val target = Room.inMemoryDatabaseBuilder(app, HeraScanDatabase::class.java).build()
        val repository = ScanRepository(database.scanHistoryDao())
        val destination = ScanRepository(target.scanHistoryDao())
        val archive = File.createTempFile("backup", ".zip", app.cacheDir)
        val sample = File.createTempFile("sample", ".pdf", app.cacheDir).apply { writeText("backup asset") }
        val fileUri = Uri.fromFile(sample).toString()
        try {
            val scan = ScanHistory(title = "Fatura", dateMillis = 1L, pdfUri = fileUri, pageCount = 2)
            val pages = listOf(ScanOcrPage(0, 1, "Fatura AB-2026"))
            repository.restoreBatch(listOf(ArchivedScan(scan, pages)))
            assertEquals(1, DocumentBackup(app, repository).exportTo(Uri.fromFile(archive)))
            ZipFile(archive).use { zip ->
                val manifest = zip.getInputStream(zip.getEntry("manifest.json")).bufferedReader().use { it.readText() }
                assertFalse(manifest.contains(fileUri))
            }
            val backup = DocumentBackup(app, destination)
            backup.prepareRestore(Uri.fromFile(archive)).use { staged ->
                assertEquals(1, staged.newCount)
                assertEquals(1, backup.restore(staged))
            }
            val restored = destination.getArchiveSnapshot().single()
            assertEquals(scan.documentKey, restored.scan.documentKey)
            assertEquals(2, restored.scan.pageCount)
            val page = restored.pages.single()
            assertEquals(restored.scan.id, page.scanId)
            assertEquals(1, page.pageIndex)
            assertEquals("Fatura AB-2026", page.text)
            app.contentResolver.openInputStream(Uri.parse(restored.scan.pdfUri))!!.use {
                assertArrayEquals(sample.readBytes(), it.readBytes())
            }
            backup.prepareRestore(Uri.fromFile(archive)).use { staged ->
                assertEquals(1, staged.duplicateCount)
                assertEquals(0, backup.restore(staged))
            }
            assertEquals(1, destination.getArchiveSnapshot().size)
        } finally {
            destination.getArchiveSnapshot().forEach { deletePrivateCopies(app, it.scan.pdfUri) }
            target.close()
            database.close()
            archive.delete()
            sample.delete()
        }
        Unit
    }

    @Test
    fun rejectsUnexpectedEntryWithoutChangingArchive() = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(app, HeraScanDatabase::class.java).build()
        val repository = ScanRepository(database.scanHistoryDao())
        val archive = File.createTempFile("invalid-backup", ".zip", app.cacheDir)
        try {
            ZipOutputStream(archive.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("unexpected.txt"))
                zip.write(byteArrayOf(1))
                zip.closeEntry()
            }
            val result = runCatching {
                DocumentBackup(app, repository).prepareRestore(Uri.fromFile(archive)).close()
            }
            assertTrue(result.exceptionOrNull() is IOException)
            assertTrue(repository.getArchiveSnapshot().isEmpty())
        } finally {
            database.close()
            archive.delete()
        }
        Unit
    }
}
