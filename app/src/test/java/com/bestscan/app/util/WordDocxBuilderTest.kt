package com.bestscan.app.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
    fun arabicText_setsRtlParagraphA4PageSizeAndSectionBidi() {
        val xml = WordDocxBuilder.buildDocumentXml(
            docName = "Images 20270102_142102",
            extractedText = "الشركة الجزائرية لتوزيع الكهرباء والغاز\nالمبلغ: 1200 دج",
            emptyFallback = "فارغ"
        )
        assertTrue(xml.contains("<w:bidi/>"))
        assertTrue(xml.contains("<w:jc w:val=\"right\"/>"))
        assertTrue(xml.contains("<w:rtl/>"))
        assertTrue(xml.contains("<w:pgSz w:w=\"11906\" w:h=\"16838\"/>"))
        assertTrue(xml.contains("<w:pgMar"))
        // Temp filename must NOT be injected as an unwanted document heading by default
        assertFalse(xml.contains("Images 20270102_142102"))
    }

    @Test
    fun invalidXmlControlCharacters_areStrippedCleanly() {
        val dirty = "Hello\u0000\u0007\u000B\u000C\u001F World & <tag>"
        val xml = WordDocxBuilder.buildDocumentXml("Test\u0001Doc", dirty, "Empty", includeTitle = true)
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
            assertNotNull(zip.getEntry("[Content_Types].xml"))
            assertNotNull(zip.getEntry("_rels/.rels"))
            assertNotNull(zip.getEntry("word/document.xml"))
        }
    }

    @Test
    fun writeDocxWithPageImages_embedsJpegAndBilingualEditableText() {
        val imgFile = File(tempFolder.root, "page1.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))
        }
        val outFile = File(tempFolder.root, "layout_bill.docx")
        WordDocxBuilder.writeDocxWithPageImages(
            outFile = outFile,
            pageImages = listOf(EmbeddedPageImage(imgFile, 1200, 1700)),
            extractedText = "Sonelgaz Distribution\nالشركة الجزائرية للكهرباء والغاز\nTotal: 5400.00 DA",
            emptyFallback = "Empty"
        )

        ZipFile(outFile).use { zip ->
            val contentTypes = zip.getInputStream(zip.getEntry("[Content_Types].xml")).bufferedReader().readText()
            val rels = zip.getInputStream(zip.getEntry("word/_rels/document.xml.rels")).bufferedReader().readText()
            val docXml = zip.getInputStream(zip.getEntry("word/document.xml")).bufferedReader().readText()

            assertNotNull(zip.getEntry("word/media/page_1.jpg"))
            assertTrue(contentTypes.contains("Extension=\"jpg\""))
            assertTrue(rels.contains("Id=\"rIdImg1\""))
            assertTrue(rels.contains("Target=\"media/page_1.jpg\""))
            assertTrue(docXml.contains("<w:drawing>"))
            assertTrue(docXml.contains("r:embed=\"rIdImg1\""))
            assertTrue(docXml.contains("<w:br w:type=\"page\"/>"))
            assertTrue(docXml.contains("Sonelgaz Distribution"))
            assertTrue(docXml.contains("الشركة الجزائرية للكهرباء والغاز"))
            assertTrue(docXml.contains("<w:rtl/>"))
        }
    }
}
