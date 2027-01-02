package com.bestscan.app.util

/**
 * Pure-JVM CSV serializer with formula-injection neutralization (OWASP CSV Injection defense).
 * Cells starting with '=', '+', '-', '@', tab ('\t'), or CR ('\r') are prefixed with a single quote.
 */
object CsvFormatter {

    fun sanitizeCell(raw: String): String {
        val trimmedLeading = raw.trimStart(' ')
        val needsPrefix = trimmedLeading.isNotEmpty() &&
            (trimmedLeading[0] == '=' ||
                trimmedLeading[0] == '+' ||
                trimmedLeading[0] == '-' ||
                trimmedLeading[0] == '@' ||
                raw[0] == '\t' ||
                raw[0] == '\r')
        val neutralized = if (needsPrefix) "'$raw" else raw
        return neutralized.replace("\"", "\"\"")
    }

    fun formatLinesAsCsv(extractedText: String): String {
        val sb = StringBuilder()
        // UTF-8 BOM so Microsoft Excel renders Arabic & European scripts cleanly
        sb.append('\uFEFF')
        sb.append("Line,Content\n")
        extractedText.lines()
            .filter { it.isNotBlank() }
            .forEachIndexed { idx, line ->
                val cleanLine = line.replace("\r", "")
                sb.append("${idx + 1},\"${sanitizeCell(cleanLine)}\"\n")
            }
        return sb.toString()
    }
}
