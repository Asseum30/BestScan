package com.bestscan.app.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrLayoutFormatterTest {

    @Test
    fun formatLinesByRow_groupsTableCellsHorizontallyInsteadOfVertically() {
        val cells = listOf(
            PositionedLine("Electricité", left = 40, top = 100, right = 220, bottom = 130),
            PositionedLine("1200 kWh", left = 360, top = 102, right = 520, bottom = 132),
            PositionedLine("4500.00 DA", left = 680, top = 99, right = 860, bottom = 129),
            PositionedLine("Gaz", left = 42, top = 180, right = 130, bottom = 210),
            PositionedLine("320 th", left = 365, top = 181, right = 480, bottom = 211),
            PositionedLine("900.00 DA", left = 682, top = 179, right = 850, bottom = 209)
        )

        val formatted = OcrLayoutFormatter.formatLinesByRow(cells)
        val rows = formatted.lines()
        assertEquals(2, rows.size)
        assertTrue(rows[0].contains("Electricité") && rows[0].contains("1200 kWh") && rows[0].contains("4500.00 DA"))
        assertTrue(rows[1].contains("Gaz") && rows[1].contains("320 th") && rows[1].contains("900.00 DA"))
    }

    @Test
    fun mergeBilingualOcr_preservesBothArabicAndFrenchRegardlessOfUiLanguage() {
        val arabicEngine = """
            الشركة الجزائرية لتوزيع الكهرباء والغاز
            فاتورة استهلاك الكهرباء والغاز
            x99 noise latin line
            المبلغ الإجمالي: 5400 دج
        """.trimIndent()
        val latinEngine = """
            SONELGAZ DISTRIBUTION
            Facture Electricite et Gaz
            Montant a payer: 5400.00 DA
        """.trimIndent()

        // Even when app UI is English/French (preferArabicOrder = false), Arabic must NOT be dropped!
        val mergedLtrFirst = OcrLayoutFormatter.mergeBilingualOcr(
            arabicRaw = arabicEngine,
            latinRaw = latinEngine,
            preferArabicOrder = false
        )
        assertTrue(mergedLtrFirst.contains("SONELGAZ DISTRIBUTION"))
        assertTrue(mergedLtrFirst.contains("الشركة الجزائرية لتوزيع الكهرباء والغاز"))
        assertTrue(mergedLtrFirst.contains("المبلغ الإجمالي: 5400 دج"))
        // Tesseract gibberish line with zero Arabic letters must be stripped
        assertFalse(mergedLtrFirst.contains("x99 noise latin line"))

        // When app UI is Arabic (preferArabicOrder = true), Arabic appears first and French still stays!
        val mergedRtlFirst = OcrLayoutFormatter.mergeBilingualOcr(
            arabicRaw = arabicEngine,
            latinRaw = latinEngine,
            preferArabicOrder = true
        )
        assertTrue(
            mergedRtlFirst.indexOf("الشركة الجزائرية") < mergedRtlFirst.indexOf("SONELGAZ DISTRIBUTION")
        )
    }

    @Test
    fun mergeBilingualOcr_monolingualPagesKeepSingleCleanEngine() {
        val latinOnly = OcrLayoutFormatter.mergeBilingualOcr(
            arabicRaw = "| _ .",
            latinRaw = "Invoice #2027-01\nTotal: 150 EUR",
            preferArabicOrder = true
        )
        assertEquals("Invoice #2027-01\nTotal: 150 EUR", latinOnly)

        val arabicOnly = OcrLayoutFormatter.mergeBilingualOcr(
            arabicRaw = "شهادة ميلاد\nالجمهورية الجزائرية الديمقراطية الشعبية",
            latinRaw = "---",
            preferArabicOrder = false
        )
        assertEquals("شهادة ميلاد\nالجمهورية الجزائرية الديمقراطية الشعبية", arabicOnly)
    }
}
