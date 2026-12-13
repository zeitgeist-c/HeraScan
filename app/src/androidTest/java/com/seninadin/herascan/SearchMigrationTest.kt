package com.seninadin.herascan

import android.database.sqlite.SQLiteDatabase
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.seninadin.herascan.db.HeraScanDatabase
import com.seninadin.herascan.db.MIGRATION_1_2
import com.seninadin.herascan.db.MIGRATION_2_3
import com.seninadin.herascan.db.ScanHistoryDao
import com.seninadin.herascan.db.ScanOcrPage
import com.seninadin.herascan.db.ScanSearchResult
import com.seninadin.herascan.db.searchExpression
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class SearchMigrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun bothLegacySchemasRetainHistoryAndBuildTheTitleIndex() = runBlocking {
        for (version in listOf(1, 2)) {
            val name = "migration-${UUID.randomUUID()}.db"
            val file = context.getDatabasePath(name)
            check(file.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
            val pagesColumn = if (version == 2) ", pageUrisJson TEXT" else ""
            SQLiteDatabase.openOrCreateDatabase(file, null).use { legacy ->
                legacy.execSQL(
                    "CREATE TABLE scan_history (id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "title TEXT NOT NULL, dateMillis INTEGER NOT NULL, pdfUri TEXT, thumbnailUri TEXT$pagesColumn)"
                )
                legacy.execSQL(
                    "INSERT INTO scan_history (id, title, dateMillis, pdfUri) VALUES (7, 'İşlem Faturası', 123, 'content://old/pdf')"
                )
                legacy.execSQL("INSERT INTO scan_history (id, title, dateMillis) VALUES (8, 'Banka Özeti', 456)")
                if (version == 2) {
                    legacy.execSQL("UPDATE scan_history SET pageUrisJson = '[\"content://old/page\"]' WHERE id = 7")
                }
                legacy.version = version
            }
            val db = Room.databaseBuilder(context, HeraScanDatabase::class.java, name)
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3).build()
            try {
                val dao = db.scanHistoryDao()
                val hit = search(dao, "islem").single()
                assertEquals(7L, hit.scan.id)
                assertEquals("content://old/pdf", hit.scan.pdfUri)
                assertEquals(if (version == 2) "[\"content://old/page\"]" else null, hit.scan.pageUrisJson)
                assertNull(hit.pageIndex)
                assertNotEquals(
                    hit.scan.documentKey,
                    search(dao, "banka ozeti").single().scan.documentKey
                )

                assertTrue(dao.saveOcrPage(ScanOcrPage(7L, 2, "Firma referansı INV-2026-041")))
                assertTrue(dao.saveOcrPage(ScanOcrPage(7L, 2, "Firma referansı INV-2026-041")))
                assertEquals(2, search(dao, "inv-2026-041").single().pageIndex)
                assertEquals(1, dao.getOcrPages(7L).size)
                assertEquals(1, dao.renameScan(7L, "Yeni Fatura"))
                assertTrue(search(dao, "islem").isEmpty())
                assertEquals(7L, search(dao, "yeni").single().scan.id)
                dao.deleteScan(hit.scan)
                assertTrue(search(dao, "inv-2026-041").isEmpty())
                assertTrue(dao.getOcrPages(7L).isEmpty())
                assertFalse(dao.saveOcrPage(ScanOcrPage(7L, 2, "Obsolete OCR")))
            } finally {
                db.close()
                context.deleteDatabase(name)
            }
        }
    }

    private suspend fun search(dao: ScanHistoryDao, query: String): List<ScanSearchResult> {
        val source = dao.searchScansPagingSource(searchExpression(query))
        val result = source.load(PagingSource.LoadParams.Refresh(null, 20, false))
        require(result is PagingSource.LoadResult.Page) { result.toString() }
        return result.data
    }
}
