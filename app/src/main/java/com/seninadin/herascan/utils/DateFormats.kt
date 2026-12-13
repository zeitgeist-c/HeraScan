package com.seninadin.herascan.utils

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Central date formatters (single contract point).
 * Display dates follow the app's active resource locale.
 */
object DateFormats {
    private const val HISTORY_PATTERN = "d MMM yyyy"
    private const val SCAN_PATTERN = "dd MMMM yyyy HH:mm"
    private val FILE_PATTERN_LOCALE = Locale.US
    private const val FILE_PATTERN = "yyyyMMdd_HHmm"

    fun formatHistoryDate(millis: Long, locale: Locale): String =
        SimpleDateFormat(HISTORY_PATTERN, locale).format(Date(millis))

    fun formatScanTimestamp(date: Date, locale: Locale): String =
        SimpleDateFormat(SCAN_PATTERN, locale).format(date)

    fun formatFileTimestamp(date: Date): String =
        SimpleDateFormat(FILE_PATTERN, FILE_PATTERN_LOCALE).format(date)
}
