package com.bestscan.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CsvFormatterTest {

    @Test
    fun formulaInjectionPrefixes_areNeutralizedWithLeadingQuote() {
        assertEquals("'=SUM(A1:A10)", CsvFormatter.sanitizeCell("=SUM(A1:A10)"))
        assertEquals("'+cmd|' /C calc'!A0", CsvFormatter.sanitizeCell("+cmd|' /C calc'!A0"))
        assertEquals("'-2+3", CsvFormatter.sanitizeCell("-2+3"))
        assertEquals("'@SUM(1+1)", CsvFormatter.sanitizeCell("@SUM(1+1)"))
        assertEquals("'\t=1+1", CsvFormatter.sanitizeCell("\t=1+1"))
        assertEquals("'\r=1+1", CsvFormatter.sanitizeCell("\r=1+1"))
        assertEquals("'  =1+1", CsvFormatter.sanitizeCell("  =1+1"))
    }

    @Test
    fun safeCellsAndQuotes_areEscapedCorrectly() {
        assertEquals("Normal text", CsvFormatter.sanitizeCell("Normal text"))
        assertEquals("Say \"\"Hello\"\"", CsvFormatter.sanitizeCell("Say \"Hello\""))

        val csv = CsvFormatter.formatLinesAsCsv("=1+1\nفاتورة 1200")
        assertTrue(csv.startsWith("\uFEFFLine,Content\n"))
        assertTrue(csv.contains("1,\"'=1+1\"\n"))
        assertTrue(csv.contains("2,\"فاتورة 1200\"\n"))
    }
}
