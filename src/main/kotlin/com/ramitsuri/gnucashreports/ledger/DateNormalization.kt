package com.ramitsuri.gnucashreports.ledger

import com.ramitsuri.gnucashreports.model.report.MonthYear
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlinx.datetime.Month

object DateNormalization {
    private val gnuCashDateFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC)

    /**
     * Returns current UTC time formatted as "YYYY-MM-DD HH:MM:SS" for GnuCash enter_date.
     */
    fun nowUtcGnuCashDate(): String {
        return gnuCashDateFormatter.format(Instant.now())
    }

    /**
     * Normalizes an input date string to "YYYY-MM-DD HH:MM:SS".
     * Handles formats like "YYYY-MM-DD", "YYYY-MM-DD HH:MM:SS", "YYYYMMDD", "YYYYMMDDHHMMSS".
     */
    fun normalizeToGnuCashDate(input: String): String {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return nowUtcGnuCashDate()

        // Already "YYYY-MM-DD HH:MM:SS" or similar
        if (trimmed.length == 19 && trimmed[10] == ' ') {
            return trimmed
        }

        // Just "YYYY-MM-DD"
        if (trimmed.length == 10 && trimmed[4] == '-' && trimmed[7] == '-') {
            return "$trimmed 00:00:00"
        }

        // Unhyphenated "YYYYMMDD" (8 chars)
        if (trimmed.length == 8 && trimmed.all { it.isDigit() }) {
            val y = trimmed.substring(0, 4)
            val m = trimmed.substring(4, 6)
            val d = trimmed.substring(6, 8)
            return "$y-$m-$d 00:00:00"
        }

        // Unhyphenated "YYYYMMDDHHMMSS" (14 chars)
        if (trimmed.length == 14 && trimmed.all { it.isDigit() }) {
            val y = trimmed.substring(0, 4)
            val m = trimmed.substring(4, 6)
            val d = trimmed.substring(6, 8)
            val hh = trimmed.substring(8, 10)
            val mm = trimmed.substring(10, 12)
            val ss = trimmed.substring(12, 14)
            return "$y-$m-$d $hh:$mm:$ss"
        }

        return trimmed
    }

    /**
     * Extracts MonthYear from any input date string.
     */
    fun parseMonthYear(input: String): MonthYear {
        val normalized = normalizeToGnuCashDate(input)
        val year = normalized.substring(0, 4).toInt()
        val monthInt = normalized.substring(5, 7).toInt()
        return MonthYear(month = Month.of(monthInt), year = year)
    }

    /**
     * Returns unhyphenated ("YYYYMMDD%") and hyphenated ("YYYY-MM-DD%") prefixes
     * given a date input (e.g., "2026-11-18", "20261118", etc.).
     */
    fun dateToPrefixedPatterns(dateInput: String): Pair<String, String> {
        val digits = dateInput.replace("-", "").replace("/", "").trim()
        return if (digits.length >= 8) {
            val y = digits.substring(0, 4)
            val m = digits.substring(4, 6)
            val d = digits.substring(6, 8)
            Pair("$y$m$d%", "$y-$m-$d%")
        } else {
            Pair("$dateInput%", "$dateInput%")
        }
    }
}
