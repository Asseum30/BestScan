package com.bestscan.app.util

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure-JVM OOXML Word (.docx) generator with:
 * - Strict XML 1.0 invalid control-character stripping
 * - Automatic RTL paragraph (<w:bidi/>, <w:jc w:val="right"/>) & run (<w:rtl/>) formatting for Arabic text
 */
object WordDocxBuilder {

    fun stripInvalidXmlChars(input: String): String {
        val sb = StringBuilder(input.length)
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            val charCount = Character.charCount(cp)
            val isValidXml10 = cp == 0x9 || cp == 0xA || cp == 0xD ||
                (cp in 0x20..0xD7FF) ||
                (cp in 0xE000..0xFFFD) ||
                (cp in 0x10000..0x10FFFF)
            if (isValidXml10) {
                sb.appendCodePoint(cp)
            }
            i += charCount
        }
        return sb.toString()
    }

    fun containsRtlChars(text: String): Boolean {
        for (ch in text) {
            val code = ch.code
            if (code in 0x0590..0x08FF || code in 0xFB50..0xFDFF || code in 0xFE70..0xFEFF) {
                return true
            }
        }
        return false
    }

    fun escapeXml(raw: String): String {
        val clean = stripInvalidXmlChars(raw)
        val sb = StringBuilder(clean.length)
        for (ch in clean) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun buildDocumentXml(docName: String, extractedText: String, emptyFallback: String): String {
        val cleanTitle = stripInvalidXmlChars(docName)
        val cleanBody = stripInvalidXmlChars(extractedText).ifBlank { stripInvalidXmlChars(emptyFallback) }
        val lines = cleanBody.lines()
        val rtlLineCount = lines.count { containsRtlChars(it) }
        val isDocRtl = containsRtlChars(cleanTitle) || rtlLineCount * 2 >= lines.count { it.isNotBlank() }.coerceAtLeast(1)

        val paragraphsXml = buildString {
            val titleRtl = containsRtlChars(cleanTitle) || isDocRtl
            append("<w:p>")
            if (titleRtl) append("<w:pPr><w:bidi/><w:jc w:val=\"right\"/></w:pPr>")
            append("<w:r><w:rPr><w:b/><w:sz w:val=\"32\"/>")
            if (titleRtl) append("<w:rtl/>")
            append("</w:rPr><w:t xml:space=\"preserve\">${escapeXml(cleanTitle)}</w:t></w:r></w:p>")

            lines.forEach { line ->
                val lineRtl = containsRtlChars(line)
                append("<w:p>")
                if (lineRtl) append("<w:pPr><w:bidi/><w:jc w:val=\"right\"/></w:pPr>")
                append("<w:r>")
                if (lineRtl) append("<w:rPr><w:rtl/></w:rPr>")
                append("<w:t xml:space=\"preserve\">${escapeXml(line)}</w:t></w:r></w:p>")
            }
        }

        val sectPr = if (isDocRtl) "<w:sectPr><w:bidi/></w:sectPr>" else "<w:sectPr/>"
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:body>
    $paragraphsXml
    $sectPr
  </w:body>
</w:document>"""
    }

    fun writeDocx(outFile: File, docName: String, extractedText: String, emptyFallback: String): File {
        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>"""

        val rels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""

        val documentXml = buildDocumentXml(docName, extractedText, emptyFallback)

        ZipOutputStream(FileOutputStream(outFile)).use { zip ->
            fun putText(path: String, text: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            putText("[Content_Types].xml", contentTypes)
            putText("_rels/.rels", rels)
            putText("word/document.xml", documentXml)
        }
        return outFile
    }
}
