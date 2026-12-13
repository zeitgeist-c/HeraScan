package com.seninadin.herascan.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE scan_history ADD COLUMN pageUrisJson TEXT")
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE scan_history ADD COLUMN pageCount INTEGER")
        db.execSQL("ALTER TABLE scan_history ADD COLUMN source TEXT NOT NULL DEFAULT 'scan'")
        db.execSQL("ALTER TABLE scan_history ADD COLUMN documentKey TEXT NOT NULL DEFAULT ''")
        db.execSQL("UPDATE scan_history SET documentKey = lower(hex(randomblob(16)))")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS index_scan_history_documentKey ON scan_history (documentKey)")
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS scan_ocr_pages (
                scanId INTEGER NOT NULL,
                pageIndex INTEGER NOT NULL,
                text TEXT,
                geometryJson TEXT,
                PRIMARY KEY(scanId, pageIndex),
                FOREIGN KEY(scanId) REFERENCES scan_history(id) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE VIRTUAL TABLE IF NOT EXISTS `scan_search` USING FTS4(" +
                "`scanId` TEXT, `pageIndex` TEXT, `tokens` TEXT, " +
                "tokenize=unicode61, notindexed=`scanId`, notindexed=`pageIndex`)"
        )
        db.compileStatement("INSERT INTO scan_search (scanId, pageIndex, tokens) VALUES (?, ?, ?)").use { insert ->
            db.query("SELECT id, title FROM scan_history").use { rows ->
                while (rows.moveToNext()) {
                    insert.bindString(1, rows.getLong(0).toString())
                    insert.bindString(2, TITLE_SEARCH_PAGE)
                    insert.bindString(3, searchableText(rows.getString(1)))
                    insert.executeInsert()
                }
            }
        }
    }
}

@Database(
    entities = [ScanHistory::class, ScanOcrPage::class, ScanSearchEntry::class],
    version = 3,
    exportSchema = true
)
abstract class HeraScanDatabase : RoomDatabase() {
    abstract fun scanHistoryDao(): ScanHistoryDao

    companion object {
        @Volatile
        private var INSTANCE: HeraScanDatabase? = null

        fun getDatabase(context: Context): HeraScanDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    HeraScanDatabase::class.java,
                    "herascan_database"
                ).addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                    .build()
                    .also { INSTANCE = it }
            }
        }
    }
}
