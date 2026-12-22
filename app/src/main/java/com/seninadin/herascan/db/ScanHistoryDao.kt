package com.seninadin.herascan.db

import androidx.paging.PagingSource
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert

@Dao
interface ScanHistoryDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertRecord(scanHistory: ScanHistory): Long

    @Delete
    suspend fun deleteRecord(scanHistory: ScanHistory): Int

    @Query("UPDATE scan_history SET title = :title WHERE id = :id")
    suspend fun renameRecord(id: Long, title: String): Int

    @Query(
        """
        UPDATE scan_history
        SET pdfUri = :pdfUri,
            thumbnailUri = :thumbnailUri,
            pageUrisJson = :pageUrisJson,
            pageCount = :pageCount,
            dateMillis = :dateMillis
        WHERE id = :id
        """
    )
    suspend fun updateScanFiles(
        id: Long,
        pdfUri: String?,
        thumbnailUri: String?,
        pageUrisJson: String?,
        pageCount: Int?,
        dateMillis: Long
    ): Int

    @Query("SELECT * FROM scan_history ORDER BY dateMillis DESC, id DESC")
    fun getScansPagingSource(): PagingSource<Int, ScanHistory>

    @Query(
        """
        WITH matches AS (
            SELECT CAST(scanId AS INTEGER) AS documentId,
                   MIN(NULLIF(CAST(pageIndex AS INTEGER), -1)) AS matchedPage
            FROM scan_search
            WHERE scan_search MATCH :expression
            GROUP BY documentId
        )
        SELECT scan_history.*, matches.matchedPage AS pageIndex, scan_ocr_pages.text AS excerpt
        FROM matches
        JOIN scan_history ON scan_history.id = matches.documentId
        LEFT JOIN scan_ocr_pages
          ON scan_ocr_pages.scanId = scan_history.id
          AND scan_ocr_pages.pageIndex = matches.matchedPage
        ORDER BY scan_history.dateMillis DESC, scan_history.id DESC
        """
    )
    fun searchScansPagingSource(expression: String): PagingSource<Int, ScanSearchResult>

    @Query("SELECT * FROM scan_ocr_pages WHERE scanId = :scanId ORDER BY pageIndex")
    suspend fun getOcrPages(scanId: Long): List<ScanOcrPage>

    @Query("SELECT EXISTS(SELECT 1 FROM scan_history WHERE id = :scanId)")
    suspend fun hasScan(scanId: Long): Boolean

    @Upsert
    suspend fun upsertPage(page: ScanOcrPage)

    @Insert
    suspend fun insertSearchEntry(entry: ScanSearchEntry)

    @Query("DELETE FROM scan_search WHERE scanId = :id AND pageIndex = :page")
    suspend fun removeSearchPage(id: String, page: String)

    @Query("DELETE FROM scan_search WHERE scanId = :id")
    suspend fun removeScanFromSearch(id: String)

    @Transaction
    @Query("SELECT * FROM scan_history ORDER BY dateMillis DESC, id DESC")
    suspend fun getArchiveSnapshot(): List<ArchivedScan>

    @Query("SELECT * FROM scan_history ORDER BY dateMillis DESC, id DESC")
    suspend fun getStorageReferences(): List<ScanHistory>

    @Transaction
    suspend fun insertScan(scan: ScanHistory): Long {
        val id = insertRecord(scan)
        insertSearchEntry(ScanSearchEntry(id.toString(), TITLE_SEARCH_PAGE, searchableText(scan.title)))
        return id
    }

    @Transaction
    suspend fun deleteScan(scan: ScanHistory) {
        if (deleteRecord(scan) != 0) removeScanFromSearch(scan.id.toString())
    }

    @Transaction
    suspend fun renameScan(id: Long, title: String): Int {
        val updated = renameRecord(id, title)
        if (updated != 0) {
            removeSearchPage(id.toString(), TITLE_SEARCH_PAGE)
            insertSearchEntry(ScanSearchEntry(id.toString(), TITLE_SEARCH_PAGE, searchableText(title)))
        }
        return updated
    }

    @Transaction
    suspend fun saveOcrPage(page: ScanOcrPage): Boolean {
        require(page.pageIndex >= 0)
        if (!hasScan(page.scanId)) return false
        upsertPage(page)
        val id = page.scanId.toString()
        val index = page.pageIndex.toString()
        removeSearchPage(id, index)
        if (!page.text.isNullOrBlank()) insertSearchEntry(ScanSearchEntry(id, index, searchableText(page.text)))
        return true
    }

    @Transaction
    suspend fun restoreBatch(records: List<ArchivedScan>): List<Long> {
        return records.map { (scan, pages) ->
            val id = insertScan(scan.copy(id = 0))
            pages.forEach { saveOcrPage(it.copy(scanId = id)) }
            id
        }
    }
}
