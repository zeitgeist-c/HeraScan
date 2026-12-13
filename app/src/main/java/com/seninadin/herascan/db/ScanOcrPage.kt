package com.seninadin.herascan.db

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Fts4
import androidx.room.FtsOptions
import androidx.room.Relation
import java.text.Normalizer
import java.util.Locale

@Entity(
    tableName = "scan_ocr_pages",
    primaryKeys = ["scanId", "pageIndex"],
    foreignKeys = [
        ForeignKey(
            entity = ScanHistory::class,
            parentColumns = ["id"],
            childColumns = ["scanId"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class ScanOcrPage(
    val scanId: Long,
    val pageIndex: Int,
    // A null value records a failed attempt. An empty value records a readable page with no text.
    val text: String?,
    val geometryJson: String? = null
)

@Entity(tableName = "scan_search")
@Fts4(tokenizer = FtsOptions.TOKENIZER_UNICODE61, notIndexed = ["scanId", "pageIndex"])
data class ScanSearchEntry(val scanId: String, val pageIndex: String, val tokens: String)

data class ScanSearchResult(@Embedded val scan: ScanHistory, val pageIndex: Int?, val excerpt: String?)

data class ArchivedScan(
    @Embedded val scan: ScanHistory,
    @Relation(parentColumn = "id", entityColumn = "scanId") val pages: List<ScanOcrPage>
)

internal const val TITLE_SEARCH_PAGE = "-1"
private val combiningMarks = Regex("\\p{M}+")
private val searchTokens = Regex("[\\p{L}\\p{N}]+")

internal fun searchableText(raw: String): String = Normalizer.normalize(raw, Normalizer.Form.NFKD)
    .lowercase(Locale.ROOT)
    .replace('ı', 'i')
    .replace(combiningMarks, "")

internal fun searchExpression(raw: String): String = searchTokens.findAll(searchableText(raw.take(256)))
    .map { "${it.value}*" }.take(16).distinct().joinToString(" ")

internal fun searchExcerpt(text: String?, query: String): String? {
    if (text.isNullOrBlank()) return null
    val terms = searchTokens.findAll(searchableText(query.take(256))).take(16)
        .map { it.value }.toList()
    val match = searchTokens.findAll(text).firstOrNull { word ->
        val normalized = searchableText(word.value)
        terms.any(normalized::startsWith)
    }
    val index = match?.range?.first ?: 0
    val start = (index - 45).coerceAtLeast(0)
    val end = (start + 180).coerceAtMost(text.length)
    return buildString {
        if (start > 0) append('…')
        append(text.substring(start, end).replace(Regex("\\s+"), " ").trim())
        if (end < text.length) append('…')
    }
}
