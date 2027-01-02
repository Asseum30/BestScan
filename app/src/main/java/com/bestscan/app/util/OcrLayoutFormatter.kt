package com.bestscan.app.util

import kotlin.math.abs
import kotlin.math.max

/**
 * Bounding-box-positioned OCR line used to reconstruct horizontal table rows
 * instead of dumping multi-column cells as one word per line.
 */
data class PositionedLine(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val centerY: Int get() = (top + bottom) / 2
    val height: Int get() = (bottom - top).coerceAtLeast(1)
}

/**
 * Pure-JVM OCR spatial layout & bilingual text merger for Arabic + Latin documents
 * (e.g. utility bills, invoices, certificates, forms).
 */
object OcrLayoutFormatter {

    /**
     * Groups bounding-box lines that share a horizontal baseline into rows,
     * ordering segments left-to-right within each row so tabular layouts stay readable.
     */
    fun formatLinesByRow(lines: List<PositionedLine>): String {
        val valid = lines
            .map { it.copy(text = it.text.trim()) }
            .filter { it.text.isNotEmpty() }
        if (valid.isEmpty()) return ""

        val sorted = valid.sortedWith(compareBy<PositionedLine> { it.centerY }.thenBy { it.left })
        val rows = mutableListOf<MutableList<PositionedLine>>()

        for (line in sorted) {
            val matchingRow = rows.lastOrNull()?.takeIf { row ->
                val avgCenterY = row.map { it.centerY }.average()
                val avgHeight = row.map { it.height }.average()
                val tolerance = max(14.0, avgHeight * 0.65)
                abs(line.centerY - avgCenterY) <= tolerance
            }
            if (matchingRow != null) {
                matchingRow.add(line)
            } else {
                rows.add(mutableListOf(line))
            }
        }

        return rows.joinToString("\n") { row ->
            val ordered = row.sortedBy { it.left }
            val sb = StringBuilder()
            ordered.forEachIndexed { idx, seg ->
                if (idx > 0) {
                    val prev = ordered[idx - 1]
                    val gap = seg.left - prev.right
                    val sep = if (gap > max(24, prev.height)) "   " else " "
                    sb.append(sep)
                }
                sb.append(seg.text)
            }
            sb.toString().trim()
        }.let(::cleanOcrNoise)
    }

    fun countArabicLetters(text: String): Int {
        var count = 0
        for (ch in text) {
            val code = ch.code
            if (code in 0x0621..0x064A || code in 0x0671..0x06D3 || code in 0x06FA..0x06FC) {
                count++
            }
        }
        return count
    }

    fun countLatinAlnum(text: String): Int {
        var count = 0
        for (ch in text) {
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' ||
                ch in '\u00C0'..'\u024F'
            ) {
                count++
            }
        }
        return count
    }

    /**
     * Strips stray border/table punctuation noise lines and collapses excessive blank lines.
     */
    fun cleanOcrNoise(raw: String): String {
        val out = mutableListOf<String>()
        var consecutiveBlank = 0
        for (rawLine in raw.lines()) {
            val line = rawLine.trim().replace(Regex("\\s{4,}"), "   ")
            if (line.isEmpty()) {
                if (out.isNotEmpty() && consecutiveBlank == 0) {
                    out.add("")
                    consecutiveBlank++
                }
                continue
            }
            val hasMeaningfulChar = line.any { it.isLetterOrDigit() }
            if (!hasMeaningfulChar && line.length <= 4) {
                continue
            }
            out.add(line)
            consecutiveBlank = 0
        }
        return out.joinToString("\n").trim()
    }

    /**
     * Merges Tesseract Arabic OCR and ML Kit Latin OCR cleanly:
     * - Bilingual pages (e.g. Arabic + French bills) keep BOTH Arabic lines and Latin rows
     *   regardless of UI language, while stripping Tesseract's non-Arabic gibberish lines.
     * - Monolingual Arabic or Latin pages return only the clean engine output.
     */
    fun mergeBilingualOcr(
        arabicRaw: String,
        latinRaw: String,
        preferArabicOrder: Boolean = false
    ): String {
        val cleanAr = cleanOcrNoise(arabicRaw)
        val cleanLat = cleanOcrNoise(latinRaw)

        val arLetters = countArabicLetters(cleanAr)
        val latAlnum = countLatinAlnum(cleanLat)

        val hasMeaningfulArabic = arLetters >= 4
        val hasMeaningfulLatin = latAlnum >= 4

        return when {
            hasMeaningfulArabic && hasMeaningfulLatin -> {
                // Keep only lines from Tesseract Arabic that actually contain Arabic script,
                // so Latin/French lines are not duplicated as corrupted Tesseract characters.
                val filteredArabic = cleanAr.lines()
                    .filter { line -> line.isBlank() || countArabicLetters(line) >= 2 }
                    .joinToString("\n")
                    .let(::cleanOcrNoise)
                if (filteredArabic.isBlank()) {
                    cleanLat
                } else if (preferArabicOrder) {
                    "$filteredArabic\n\n$cleanLat"
                } else {
                    "$cleanLat\n\n$filteredArabic"
                }
            }
            hasMeaningfulArabic -> cleanAr
            hasMeaningfulLatin -> cleanLat
            else -> if (cleanAr.length >= cleanLat.length) cleanAr else cleanLat
        }
    }
}
