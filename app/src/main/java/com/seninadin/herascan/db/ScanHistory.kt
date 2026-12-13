package com.seninadin.herascan.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID

@Entity(tableName = "scan_history", indices = [Index(value = ["documentKey"], unique = true)])
data class ScanHistory(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val title: String,          // Default document name (e.g. "Scan_20240325")
    val dateMillis: Long,       // Scan date
    val pdfUri: String? = null, // Generated PDF path
    val thumbnailUri: String? = null, // Cover photo of the first page the user can see
    val pageUrisJson: String? = null,
    val pageCount: Int? = null,
    @ColumnInfo(defaultValue = "'scan'")
    val source: String = SOURCE_SCAN,
    @ColumnInfo(defaultValue = "''")
    val documentKey: String = UUID.randomUUID().toString()
) {
    companion object {
        const val SOURCE_SCAN = "scan"
        const val SOURCE_PDF = "pdf"
    }
}
