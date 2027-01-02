package com.bestscan.app.util

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.min

enum class WordExportMode {
    /** Embeds each page's crisp layout image fitted to A4 plus editable bilingual extracted text below. */
    PRESERVE_LAYOUT_WITH_IMAGE,
    /** Writes clean formatted A4 editable text only without page images. */
    TEXT_ONLY
}

data class EmbeddedPageImage(
    val file: File,
    val widthPx: Int,
    val heightPx: Int
)

/**
 * Pure-JVM OOXML Word (.docx) generator with:
 * - Strict XML 1.0 invalid control-character stripping
 * - Proper A4 page dimensions (595x842pt -> 11906x16838 twips) and clean margins
 * - Automatic RTL paragraph (<w:bidi/>, <w:jc w:val="right"/>) & run (<w:rtl/>) formatting for Arabic text
 * - Optional layout-preserving DrawingML page image embedding paired with editable extracted text
 */
object WordDocxBuilder {

    // A4 printable area inside 0.75-inch margins (in EMUs: 1 inch = 914400 EMUs)
    private const val MAX_IMAGE_WIDTH_EMU = 5_850_000L
    private const val MAX_IMAGE_HEIGHT_EMU = 8_500_000L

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

    private fun computeImageEmuDimensions(widthPx: Int, heightPx: Int): Pair<Long, Long> {
        val safeW = widthPx.coerceAtLeast(1).toDouble()
        val safeH = heightPx.coerceAtLeast(1).toDouble()
        val scale = min(MAX_IMAGE_WIDTH_EMU / safeW, MAX_IMAGE_HEIGHT_EMU / safeH)
        val cx = (safeW * scale).toLong().coerceAtLeast(914_400L)
        val cy = (safeH * scale).toLong().coerceAtLeast(914_400L)
        return cx to cy
    }

    private fun buildTextParagraphsXml(
        lines: List<String>,
        includeTitle: Boolean,
        cleanTitle: String,
        isDocRtl: Boolean
    ): String = buildString {
        if (includeTitle && cleanTitle.isNotBlank()) {
            val titleRtl = containsRtlChars(cleanTitle) || isDocRtl
            append("<w:p><w:pPr><w:spacing w:after=\"160\"/>")
            if (titleRtl) append("<w:bidi/><w:jc w:val=\"right\"/>")
            append("</w:pPr><w:r><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\" w:cs=\"Arial\"/><w:b/><w:sz w:val=\"28\"/><w:szCs w:val=\"28\"/>")
            if (titleRtl) append("<w:rtl/>")
            append("</w:rPr><w:t xml:space=\"preserve\">${escapeXml(cleanTitle)}</w:t></w:r></w:p>")
        }

        lines.forEach { line ->
            val lineRtl = containsRtlChars(line)
            append("<w:p><w:pPr><w:spacing w:after=\"100\" w:line=\"276\" w:lineRule=\"auto\"/>")
            if (lineRtl) append("<w:bidi/><w:jc w:val=\"right\"/>")
            append("</w:pPr><w:r><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\" w:cs=\"Arial\"/><w:sz w:val=\"22\"/><w:szCs w:val=\"22\"/>")
            if (lineRtl) append("<w:rtl/>")
            append("</w:rPr><w:t xml:space=\"preserve\">${escapeXml(line)}</w:t></w:r></w:p>")
        }
    }

    private fun buildSectPrXml(isDocRtl: Boolean): String = buildString {
        append("<w:sectPr>")
        append("<w:pgSz w:w=\"11906\" w:h=\"16838\"/>")
        append("<w:pgMar w:top=\"1080\" w:right=\"1080\" w:bottom=\"1080\" w:left=\"1080\" w:header=\"720\" w:footer=\"720\" w:gutter=\"0\"/>")
        if (isDocRtl) append("<w:bidi/>")
        append("</w:sectPr>")
    }

    fun buildDocumentXml(
        docName: String,
        extractedText: String,
        emptyFallback: String,
        includeTitle: Boolean = false
    ): String {
        val cleanTitle = stripInvalidXmlChars(docName)
        val cleanBody = stripInvalidXmlChars(extractedText).ifBlank { stripInvalidXmlChars(emptyFallback) }
        val lines = cleanBody.lines()
        val nonBlankLines = lines.count { it.isNotBlank() }.coerceAtLeast(1)
        val rtlLineCount = lines.count { containsRtlChars(it) }
        val isDocRtl = rtlLineCount * 2 >= nonBlankLines || (includeTitle && containsRtlChars(cleanTitle))

        val paragraphsXml = buildTextParagraphsXml(
            lines = lines,
            includeTitle = includeTitle,
            cleanTitle = cleanTitle,
            isDocRtl = isDocRtl
        )

        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:body>
    $paragraphsXml
    ${buildSectPrXml(isDocRtl)}
  </w:body>
</w:document>"""
    }

    fun buildDocumentWithImagesXml(
        pageImages: List<EmbeddedPageImage>,
        extractedText: String,
        emptyFallback: String
    ): String {
        val cleanBody = stripInvalidXmlChars(extractedText).ifBlank { stripInvalidXmlChars(emptyFallback) }
        val lines = cleanBody.lines()
        val nonBlankLines = lines.count { it.isNotBlank() }.coerceAtLeast(1)
        val rtlLineCount = lines.count { containsRtlChars(it) }
        val isDocRtl = rtlLineCount * 2 >= nonBlankLines

        val imagesXml = buildString {
            pageImages.forEachIndexed { idx, img ->
                val relId = "rIdImg${idx + 1}"
                val docPrId = idx + 1
                val (cx, cy) = computeImageEmuDimensions(img.widthPx, img.heightPx)
                append(
                    """<w:p><w:pPr><w:jc w:val="center"/><w:spacing w:after="120"/></w:pPr><w:r><w:drawing>""" +
                        """<wp:inline distT="0" distB="0" distL="0" distR="0">""" +
                        """<wp:extent cx="$cx" cy="$cy"/>""" +
                        """<wp:docPr id="$docPrId" name="Page ${idx + 1}"/>""" +
                        """<a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture">""" +
                        """<pic:pic><pic:nvPicPr><pic:cNvPr id="$docPrId" name="page_${idx + 1}.jpg"/><pic:cNvPicPr/></pic:nvPicPr>""" +
                        """<pic:blipFill><a:blip r:embed="$relId"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>""" +
                        """<pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="$cx" cy="$cy"/></a:xfrm>""" +
                        """<a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr>""" +
                        """</pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>"""
                )
            }
            if (pageImages.isNotEmpty()) {
                append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
            }
        }

        val textParagraphsXml = buildTextParagraphsXml(
            lines = lines,
            includeTitle = false,
            cleanTitle = "",
            isDocRtl = isDocRtl
        )

        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
            xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
            xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
            xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main"
            xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture">
  <w:body>
    $imagesXml
    $textParagraphsXml
    ${buildSectPrXml(isDocRtl)}
  </w:body>
</w:document>"""
    }

    fun writeDocx(
        outFile: File,
        docName: String,
        extractedText: String,
        emptyFallback: String,
        includeTitle: Boolean = false
    ): File {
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

        val documentXml = buildDocumentXml(docName, extractedText, emptyFallback, includeTitle = includeTitle)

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

    fun writeDocxWithPageImages(
        outFile: File,
        pageImages: List<EmbeddedPageImage>,
        extractedText: String,
        emptyFallback: String
    ): File {
        val validImages = pageImages.filter { it.file.exists() && it.file.length() > 0L }
        if (validImages.isEmpty()) {
            return writeDocx(outFile, "", extractedText, emptyFallback, includeTitle = false)
        }

        val contentTypes = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Default Extension="jpg" ContentType="image/jpeg"/>
  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
</Types>"""

        val rootRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""

        val docRels = buildString {
            append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
            append("\n<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n")
            validImages.forEachIndexed { idx, _ ->
                append(
                    """  <Relationship Id="rIdImg${idx + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/page_${idx + 1}.jpg"/>"""
                )
                append("\n")
            }
            append("</Relationships>")
        }

        val documentXml = buildDocumentWithImagesXml(validImages, extractedText, emptyFallback)

        ZipOutputStream(FileOutputStream(outFile)).use { zip ->
            fun putText(path: String, text: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            putText("[Content_Types].xml", contentTypes)
            putText("_rels/.rels", rootRels)
            putText("word/_rels/document.xml.rels", docRels)
            putText("word/document.xml", documentXml)

            validImages.forEachIndexed { idx, img ->
                zip.putNextEntry(ZipEntry("word/media/page_${idx + 1}.jpg"))
                FileInputStream(img.file).use { input -> input.copyTo(zip) }
                zip.closeEntry()
            }
        }
        return outFile
    }
}
