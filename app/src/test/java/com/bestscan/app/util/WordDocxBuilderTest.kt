package com.bestscan.app.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class WordDocxBuilderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun arabicText_setsRtlParagraphAndSectionBidi() {
        val xml = WordDocxBuilder.buildDocumentXml(
            docName = "فاتورة الكهرباء",
            extractedText = "الشركة الجزائرية لتوزيع الكهرباء والغاز\nالمبلغ: 1200 دج",
            emptyFallback = "فارغ"
        )
        assertTrue(xml.contains("<w:bidi/>"))
        assertTrue(xml.contains("<w:jc w:val=\"right\"/>"))
        assertTrue(xml.contains("<w:rtl/>"))
        assertTrue(xml.contains("<w:sectPr><w:bidi/></w:sectPr>"))
    }

    @Test
    fun invalidXmlControlCharacters_areStrippedCleanly() {
        val dirty = "Hello\u0000\u0007\u000B\u000C\u001F World & <tag>"
        val xml = WordDocxBuilder.buildDocumentXml("Test\u0001Doc", dirty, "Empty")
        assertFalse(xml.contains('\u0000'))
        assertFalse(xml.contains('\u0001'))
        assertFalse(xml.contains('\u0007'))
        assertFalse(xml.contains('\u000B'))
        assertFalse(xml.contains('\u000C'))
        assertFalse(xml.contains('\u001F'))
        assertTrue(xml.contains("Hello World &amp; &lt;tag&gt;"))

        val outFile = File(tempFolder.root, "sample.docx")
        WordDocxBuilder.writeDocx(outFile, "Test", dirty, "Empty")
        ZipFile(outFile).use { zip ->
            assertTrue(zip.getEntry("[Content_Types].xml") != null)
            assertTrue(zip.getEntry("_rels/.rels") != null)
            assertTrue(zip.getEntry("word/document.xml") != null)
        }
    }
}
