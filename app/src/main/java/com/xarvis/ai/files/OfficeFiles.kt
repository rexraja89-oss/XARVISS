package com.xarvis.ai.files

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Word, Excel and PowerPoint files are zips of XML. This reads their text for Gemma and writes
 * simple Word and Excel files from what Gemma wrote, without a big office library.
 */
object OfficeFiles {

    // ---- Reading ------------------------------------------------------------------------

    /** The paragraphs of a .docx. */
    fun docxText(bytes: ByteArray): String {
        val xml = unzip(bytes)["word/document.xml"] ?: throw IllegalArgumentException("this Word file has no text part")
        val out = StringBuilder()
        Regex("""<w:t(?:\s[^>]*)?>([^<]*)</w:t>|</w:p>|<w:tab\s*/>|<w:br\b[^>]*/>""").findAll(xml).forEach { m ->
            when {
                m.value.startsWith("</w:p") -> out.append('\n')
                m.value.startsWith("<w:tab") -> out.append('\t')
                m.value.startsWith("<w:br") -> out.append('\n')
                else -> out.append(unescape(m.groupValues[1]))
            }
        }
        return out.toString()
    }

    /** Every sheet of an .xlsx, one row per line with cells separated by " | ". */
    fun xlsxText(bytes: ByteArray): String {
        val parts = unzip(bytes)
        val shared = parts["xl/sharedStrings.xml"]?.let { xml ->
            Regex("""<si>(.*?)</si>""", RegexOption.DOT_MATCHES_ALL).findAll(xml).map { texts(it.groupValues[1]) }.toList()
        }.orEmpty()
        val sheets = parts.keys.mapNotNull { k -> SHEET.matchEntire(k)?.let { it.groupValues[1].toInt() to k } }.sortedBy { it.first }
        return sheets.joinToString("\n\n") { (n, key) ->
            val rows = ROW.findAll(parts.getValue(key)).map { row ->
                CELL.findAll(row.groupValues[1]).map { c ->
                    val attrs = c.groupValues[1]
                    val inner = c.groupValues[3]
                    val value = Regex("""<v>([^<]*)</v>""").find(inner)?.groupValues?.get(1)
                    when {
                        attrs.contains("""t="s"""") -> value?.toIntOrNull()?.let { shared.getOrNull(it) }.orEmpty()
                        attrs.contains("""t="inlineStr"""") -> texts(inner)
                        else -> value?.let(::unescape).orEmpty()
                    }
                }.joinToString(" | ").trimEnd(' ', '|')
            }.filter { it.isNotBlank() }.joinToString("\n")
            (if (sheets.size > 1) "Sheet $n:\n" else "") + rows
        }
    }

    /** The text of each slide of a .pptx. */
    fun pptxText(bytes: ByteArray): String {
        val parts = unzip(bytes)
        val slides = parts.keys.mapNotNull { k -> SLIDE.matchEntire(k)?.let { it.groupValues[1].toInt() to k } }.sortedBy { it.first }
        return slides.joinToString("\n\n") { (n, key) ->
            val text = StringBuilder()
            Regex("""<a:t>([^<]*)</a:t>|</a:p>""").findAll(parts.getValue(key)).forEach { m ->
                if (m.value.startsWith("</a:p")) text.append('\n') else text.append(unescape(m.groupValues[1]))
            }
            "Slide $n:\n" + text.toString().lines().filter { it.isNotBlank() }.joinToString("\n")
        }
    }

    // ---- Writing ------------------------------------------------------------------------

    /** A Word file from Gemma's text: "# " lines become headings, "- " lines bullets, **words** bold. */
    fun docx(content: String): ByteArray {
        val body = StringBuilder()
        for (line in content.lines()) {
            val t = line.trim()
            val heading = Regex("""^(#{1,6})\s+(.*)$""").find(t)
            body.append("<w:p>")
            when {
                heading != null -> {
                    val size = when (heading.groupValues[1].length) { 1 -> 36; 2 -> 30; else -> 26 }
                    body.append(run(heading.groupValues[2].replace("**", ""), bold = true, size = size))
                }
                BULLET.containsMatchIn(t) -> {
                    body.append("<w:pPr><w:ind w:left=\"360\"/></w:pPr>")
                    runs(body, "• " + t.replaceFirst(BULLET, ""))
                }
                else -> runs(body, t)
            }
            body.append("</w:p>")
        }
        return zip(
            "[Content_Types].xml" to XML_HEAD + """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""" +
                """<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""" +
                """<Default Extension="xml" ContentType="application/xml"/>""" +
                """<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>""" +
                "</Types>",
            "_rels/.rels" to XML_HEAD + rels("officeDocument", "word/document.xml"),
            "word/document.xml" to XML_HEAD +
                """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""" + body +
                """<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="708" w:footer="708" w:gutter="0"/></w:sectPr>""" +
                "</w:body></w:document>",
        )
    }

    // ---- A scanned file, page by page ---------------------------------------------------------

    /** A page of the scan: typed again, or kept as a picture. */
    sealed interface ScanPage {
        data class Typed(val parts: List<PagePart>) : ScanPage
        class Picture(val jpeg: ByteArray, val width: Int, val height: Int) : ScanPage
    }

    /** A Word file with one page for each page of a scan. */
    fun scanDocx(pages: List<ScanPage>): ByteArray {
        val body = StringBuilder()
        val media = mutableListOf<Pair<String, ByteArray>>()
        val links = StringBuilder()
        pages.forEachIndexed { i, page ->
            val brk = if (i > 0) "<w:pageBreakBefore/>" else ""
            when (page) {
                is ScanPage.Picture -> {
                    val n = media.size + 1
                    media += "word/media/page$n.jpg" to page.jpeg
                    links.append("""<Relationship Id="rIdP$n" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/page$n.jpg"/>""")
                    val scale = minOf(TEXT_W.toDouble() / page.width, (TEXT_H - 400).toDouble() / page.height)
                    val w = (page.width * scale * 635).toLong() // twips to EMU
                    val h = (page.height * scale * 635).toLong()
                    body.append("<w:p><w:pPr>$brk<w:spacing w:before=\"0\" w:after=\"0\"/><w:jc w:val=\"center\"/></w:pPr><w:r><w:drawing>")
                    body.append("""<wp:inline distT="0" distB="0" distL="0" distR="0"><wp:extent cx="$w" cy="$h"/><wp:docPr id="$n" name="Page ${i + 1}"/>""")
                    body.append("""<a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:pic><pic:nvPicPr><pic:cNvPr id="$n" name="page$n.jpg"/><pic:cNvPicPr/></pic:nvPicPr>""")
                    body.append("""<pic:blipFill><a:blip r:embed="rIdP$n"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>""")
                    body.append("""<pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="$w" cy="$h"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:inline>""")
                    body.append("</w:drawing></w:r></w:p>")
                }
                is ScanPage.Typed -> {
                    // A table can't start a page by itself: a hair-thin line before it does.
                    if (i > 0) body.append("<w:p><w:pPr>$brk<w:spacing w:before=\"0\" w:after=\"0\" w:line=\"20\" w:lineRule=\"exact\"/></w:pPr></w:p>")
                    for (part in page.parts) when (part) {
                        is PagePart.Text -> part.paras.forEach { body.append(paragraph(it)) }
                        is PagePart.Columns -> {
                            val left = (TEXT_W * part.leftShare).toInt()
                            table(body, listOf(left, TEXT_W - left), lines = false, rows = listOf(listOf(
                                part.left.joinToString("") { paragraph(it) }, part.right.joinToString("") { paragraph(it) },
                            )))
                        }
                        is PagePart.Grid -> {
                            val n = part.rows.maxOf { it.size }
                            table(body, List(n) { TEXT_W / n }, lines = true, rows = part.rows.map { r ->
                                List(n) { c -> paragraph(Para(r.getOrElse(c) { "" }, size = 10)) }
                            })
                        }
                    }
                }
            }
        }
        val texts = listOf(
            "[Content_Types].xml" to XML_HEAD + """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""" +
                """<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""" +
                """<Default Extension="xml" ContentType="application/xml"/><Default Extension="jpg" ContentType="image/jpeg"/>""" +
                """<Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""",
            "_rels/.rels" to XML_HEAD + rels("officeDocument", "word/document.xml"),
            "word/_rels/document.xml.rels" to XML_HEAD + """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">$links</Relationships>""",
            "word/document.xml" to XML_HEAD +
                """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" """ +
                """xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" """ +
                """xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"><w:body>""" + body +
                """<w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="850" w:right="1000" w:bottom="700" w:left="1000" w:header="400" w:footer="400" w:gutter="0"/></w:sectPr></w:body></w:document>""",
        )
        return zipBytes(texts.map { it.first to it.second.toByteArray(Charsets.UTF_8) } + media)
    }

    private fun paragraph(p: Para): String {
        val props = "<w:spacing w:before=\"${if (p.gapBefore) 200 else 0}\" w:after=\"60\"/>" +
            (if (p.bullet) "<w:ind w:left=\"360\" w:hanging=\"260\"/>" else "") +
            (if (p.centered) "<w:jc w:val=\"center\"/>" else "")
        val text = if (p.bullet) "•\u00A0\u00A0" + p.text else p.text
        val run = "<w:rFonts w:ascii=\"Arial\" w:hAnsi=\"Arial\" w:cs=\"Arial\"/>" + (if (p.bold) "<w:b/>" else "") + "<w:sz w:val=\"${p.size * 2}\"/>"
        return "<w:p><w:pPr>$props</w:pPr><w:r><w:rPr>$run</w:rPr><w:t xml:space=\"preserve\">${escape(text)}</w:t></w:r></w:p>"
    }

    /** [rows]: the finished paragraphs of each cell. */
    private fun table(out: StringBuilder, widths: List<Int>, lines: Boolean, rows: List<List<String>>) {
        out.append("<w:tbl><w:tblPr><w:tblW w:w=\"${widths.sum()}\" w:type=\"dxa\"/>")
        if (lines) out.append("<w:tblBorders>" + listOf("top", "left", "bottom", "right", "insideH", "insideV")
            .joinToString("") { "<w:$it w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"808080\"/>" } + "</w:tblBorders>")
        out.append("<w:tblLayout w:type=\"fixed\"/></w:tblPr><w:tblGrid>" + widths.joinToString("") { "<w:gridCol w:w=\"$it\"/>" } + "</w:tblGrid>")
        for (r in rows) {
            out.append("<w:tr>")
            r.forEachIndexed { c, cell -> out.append("<w:tc><w:tcPr><w:tcW w:w=\"${widths[c]}\" w:type=\"dxa\"/></w:tcPr>${cell.ifEmpty { "<w:p/>" }}</w:tc>") }
            out.append("</w:tr>")
        }
        out.append("</w:tbl><w:p><w:pPr><w:spacing w:before=\"0\" w:after=\"0\" w:line=\"20\" w:lineRule=\"exact\"/></w:pPr></w:p>")
    }

    private const val TEXT_W = 9906
    private const val TEXT_H = 15288

    /** An Excel file from rows Gemma wrote as CSV (or a markdown table). Numbers stay numbers. */
    fun xlsx(content: String): ByteArray {
        val rows = table(content)
        val sheet = StringBuilder()
        rows.forEachIndexed { r, cells ->
            sheet.append("<row r=\"${r + 1}\">")
            cells.forEachIndexed { c, value ->
                val ref = column(c) + (r + 1)
                if (NUMBER.matches(value)) sheet.append("<c r=\"$ref\"><v>$value</v></c>")
                else if (value.isNotEmpty()) sheet.append("<c r=\"$ref\" t=\"inlineStr\"><is><t xml:space=\"preserve\">${escape(value)}</t></is></c>")
            }
            sheet.append("</row>")
        }
        return zip(
            "[Content_Types].xml" to XML_HEAD + """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""" +
                """<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>""" +
                """<Default Extension="xml" ContentType="application/xml"/>""" +
                """<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""" +
                """<Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""" +
                "</Types>",
            "_rels/.rels" to XML_HEAD + rels("officeDocument", "xl/workbook.xml"),
            "xl/workbook.xml" to XML_HEAD +
                """<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">""" +
                """<sheets><sheet name="Sheet1" sheetId="1" r:id="rId1"/></sheets></workbook>""",
            "xl/_rels/workbook.xml.rels" to XML_HEAD + rels("worksheet", "worksheets/sheet1.xml"),
            "xl/worksheets/sheet1.xml" to XML_HEAD +
                """<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>$sheet</sheetData></worksheet>""",
        )
    }

    /** Rows from CSV lines or a markdown table ("| a | b |", with its "---" line skipped). */
    fun table(content: String): List<List<String>> = content.lines().map { it.trim() }.filter { it.isNotEmpty() }
        .filterNot { it.contains("--") && it.all { ch -> ch in "|:- " } }
        .map { line ->
            if (line.startsWith("|")) line.trim('|').split('|').map { it.trim().replace("**", "") }
            else csvLine(if (!line.contains(',') && line.contains('\t')) line.replace('\t', ',') else line)
        }

    private fun csvLine(line: String): List<String> {
        val cells = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' && quoted && line.getOrNull(i + 1) == '"' -> { cell.append('"'); i++ }
                ch == '"' -> quoted = !quoted
                ch == ',' && !quoted -> { cells += cell.toString().trim(); cell.clear() }
                else -> cell.append(ch)
            }
            i++
        }
        cells += cell.toString().trim()
        return cells
    }

    /** 0 -> A, 25 -> Z, 26 -> AA. */
    fun column(index: Int): String {
        var n = index + 1
        val s = StringBuilder()
        while (n > 0) {
            val r = (n - 1) % 26
            s.append('A' + r)
            n = (n - 1) / 26
        }
        return s.reverse().toString()
    }

    private fun runs(out: StringBuilder, text: String) {
        // "**bold**" pieces: every odd piece is bold.
        text.split("**").forEachIndexed { i, piece -> if (piece.isNotEmpty()) out.append(run(piece, bold = i % 2 == 1)) }
    }

    private fun run(text: String, bold: Boolean = false, size: Int? = null): String {
        val props = (if (bold) "<w:b/>" else "") + (size?.let { "<w:sz w:val=\"$it\"/>" } ?: "")
        return "<w:r>" + (if (props.isNotEmpty()) "<w:rPr>$props</w:rPr>" else "") +
            "<w:t xml:space=\"preserve\">${escape(text)}</w:t></w:r>"
    }

    private fun rels(type: String, target: String) =
        """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
            """<Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/$type" Target="$target"/>""" +
            "</Relationships>"

    private fun zip(vararg entries: Pair<String, String>): ByteArray =
        zipBytes(entries.map { it.first to it.second.toByteArray(Charsets.UTF_8) })

    private fun zipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { z ->
            for ((name, content) in entries) {
                z.putNextEntry(ZipEntry(name))
                z.write(content)
                z.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    /** The XML parts of a zip, by path. */
    private fun unzip(bytes: ByteArray): Map<String, String> {
        val parts = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (!e.isDirectory && e.name.endsWith(".xml")) parts[e.name] = z.readBytes().toString(Charsets.UTF_8)
            }
        }
        if (parts.isEmpty()) throw IllegalArgumentException("this file isn't a readable Office file")
        return parts
    }

    private fun texts(xml: String) = Regex("""<t(?:\s[^>]*)?>([^<]*)</t>""").findAll(xml).joinToString("") { unescape(it.groupValues[1]) }

    fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        .filter { it == '\t' || it == '\n' || it >= ' ' }

    fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
        .replace(Regex("""&#(x?)([0-9a-fA-F]+);""")) { m ->
            val code = m.groupValues[2].toIntOrNull(if (m.groupValues[1].isEmpty()) 10 else 16)
            code?.let { String(Character.toChars(it)) } ?: m.value
        }
        .replace("&amp;", "&")

    private const val XML_HEAD = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>"""
    private val SHEET = Regex("""xl/worksheets/sheet(\d+)\.xml""")
    private val SLIDE = Regex("""ppt/slides/slide(\d+)\.xml""")
    private val ROW = Regex("""<row\b[^>]*?(?<!/)>(.*?)</row>""", RegexOption.DOT_MATCHES_ALL)
    private val CELL = Regex("""<c\b([^>]*?)(/>|>(.*?)</c>)""", RegexOption.DOT_MATCHES_ALL)
    private val BULLET = Regex("""^[-*•]\s+""")
    private val NUMBER = Regex("""-?(?:0|[1-9]\d{0,14})(?:\.\d+)?""")
}
