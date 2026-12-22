package com.seninadin.herascan.data

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.map
import com.seninadin.herascan.db.ArchivedScan
import com.seninadin.herascan.db.ScanHistory
import com.seninadin.herascan.db.ScanHistoryDao
import com.seninadin.herascan.db.ScanOcrPage
import com.seninadin.herascan.db.ScanSearchResult
import com.seninadin.herascan.db.searchExcerpt
import com.seninadin.herascan.db.searchExpression
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

class ScanRepository(private val scanHistoryDao: ScanHistoryDao) {
    private val pagingConfig = PagingConfig(pageSize = 20, enablePlaceholders = false, prefetchDistance = 5)

    fun getScansPaged(): Flow<PagingData<ScanHistory>> {
        return Pager(
            config = pagingConfig,
            pagingSourceFactory = { scanHistoryDao.getScansPagingSource() }
        ).flow
    }

    fun searchScansPaged(query: String): Flow<PagingData<ScanSearchResult>> {
        val expression = searchExpression(query)
        if (expression.isEmpty()) return flowOf(PagingData.empty())
        return Pager(config = pagingConfig) {
            scanHistoryDao.searchScansPagingSource(expression)
        }.flow.map { results ->
            results.map { it.copy(excerpt = searchExcerpt(it.excerpt, query)) }
        }
    }

    suspend fun insert(scan: ScanHistory): Long = scanHistoryDao.insertScan(scan)

    suspend fun delete(scan: ScanHistory) {
        scanHistoryDao.deleteScan(scan)
    }

    suspend fun rename(id: Long, title: String): Int = scanHistoryDao.renameScan(id, title)

    suspend fun updateScanFiles(
        id: Long,
        pdfUri: String?,
        thumbnailUri: String?,
        pageUrisJson: String?,
        pageCount: Int?,
        dateMillis: Long
    ): Int = scanHistoryDao.updateScanFiles(id, pdfUri, thumbnailUri, pageUrisJson, pageCount, dateMillis)

    suspend fun getOcrPages(scanId: Long): List<ScanOcrPage> = scanHistoryDao.getOcrPages(scanId)

    suspend fun saveOcrPage(page: ScanOcrPage): Boolean = scanHistoryDao.saveOcrPage(page)

    suspend fun getArchiveSnapshot(): List<ArchivedScan> = scanHistoryDao.getArchiveSnapshot()

    suspend fun getStorageReferences(): List<ScanHistory> = scanHistoryDao.getStorageReferences()

    suspend fun restoreBatch(records: List<ArchivedScan>): List<Long> = scanHistoryDao.restoreBatch(records)
}
