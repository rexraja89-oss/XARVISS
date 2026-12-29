package com.xarvis.ai.files

/** One line of text the phone read in a picture of a page, with its place in pixels. */
data class ScanLine(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int, val sure: Float = 1f) {
    val height get() = bottom - top
    val width get() = right - left
    val midY get() = (top + bottom) / 2
}

/** One paragraph of the Word file. [size] is in points. */
data class Para(
    val text: String,
    val size: Int = 11,
    val bold: Boolean = false,
    val centered: Boolean = false,
    val bullet: Boolean = false,
    val gapBefore: Boolean = false,
)

/** A piece of a typed page, from top to bottom. */
sealed interface PagePart {
    data class Text(val paras: List<Para>) : PagePart
    /** Two columns side by side (many CVs); [leftShare] is the left one's part of the width. */
    data class Columns(val leftShare: Float, val left: List<Para>, val right: List<Para>) : PagePart
    data class Grid(val rows: List<List<String>>) : PagePart
}

/**
 * Rex, 29 Dec 2026: "teach xarvis how you did it" (a scanned PDF into Word). The thinking part, without
 * Android: which pages are papers that must stay pictures, and how read lines become paragraphs again.
 */
object ScanLayout {

    // ---- Which pages stay pictures --------------------------------------------------------

    /** Passport, certificate, marks, official letter: retyped it would be worth nothing, so it stays a picture. */
    fun isOfficial(lines: List<ScanLine>): Boolean {
        val all = lines.joinToString(" ") { it.text }.lowercase().replace(Regex("""\s+"""), " ")
        if (Regex("""<{3,}""").containsMatchIn(all) || Regex("""\bp<[a-z]{3}""").containsMatchIn(all)) return true
        val cv = CV_WORDS.count { it in all }
        val official = OFFICIAL.count { it.containsMatchIn(all) }
        return official >= if (cv >= 2) 4 else 2
    }

    /** Hardly any text, or text the phone could not really read (a photo, a drawing, another script). */
    fun isUnreadable(lines: List<ScanLine>): Boolean {
        val letters = lines.sumOf { l -> l.text.count { it.isLetterOrDigit() } }
        if (letters < 40) return true
        return lines.sumOf { (it.sure * it.text.length).toDouble() } / lines.sumOf { it.text.length } < 0.45
    }

    private val CV_WORDS = listOf("objective", "work experience", "technical skills", "soft skills", "softskills",
        "curriculum vitae", "resume", "additional skills", "professional experience", "career", "hobbies", "languages known", "job responsibilities")
    private val OFFICIAL = listOf(
        """this is (?:to )?certify""", """to whom (?:it|so ?ever it) may""", """marks? (?:statement|sheet)|statement of marks|marks obtained""",
        """certificate (?:no|of)\b""", """\broll\b.{0,12}\bno\b""", """reg(?:n|istration)?\.? ?no\b""", """republic of""", """passport no""",
        """place of (?:birth|issue)""", """date of (?:issue|expiry|birth)""", """controller of exam""", """file no\b""",
        """legal guardian""", """name of (?:father|mother|spouse)""", """driving licen[cs]e|identity card|resident id""",
        """\bissued on\b""", """examination held|secondary school exam|senior secondary exam""", """cumulative grade|grade point|scheme of studies""", """scholastic areas?""", """authori[sz]ed signat""", """\b(?:secretary|director|principal|registrar)\b""",
    ).map { Regex(it) }

    // ---- A typed page ---------------------------------------------------------------------

    fun parts(raw: List<ScanLine>, pageWidth: Int): List<PagePart> {
        val lines = raw.filter { !isNoise(it) }.sortedBy { it.top }
        if (lines.isEmpty()) return emptyList()
        val body = lines.map { it.height }.sorted()[lines.size / 2].coerceAtLeast(1)
        grid(lines, body)?.let { return it }
        val gutter = gutter(lines, pageWidth) ?: return listOf(PagePart.Text(paras(lines, body)))
        val out = mutableListOf<PagePart>()
        var band = mutableListOf<ScanLine>()
        fun flush() {
            if (band.isEmpty()) return
            val left = band.filter { (it.left + it.right) / 2 < gutter }
            val right = band - left.toSet()
            out += if (left.isEmpty() || right.isEmpty()) PagePart.Text(paras(band, body))
            else {
                val from = lines.minOf { it.left }
                val to = lines.maxOf { it.right }
                PagePart.Columns(((gutter - from).toFloat() / (to - from)).coerceIn(0.2f, 0.8f), paras(left, body), paras(right, body))
            }
            band = mutableListOf()
        }
        for (l in lines) {
            if (l.left < gutter - body && l.right > gutter + body) {
                flush()
                val last = out.lastOrNull()
                val p = paras(listOf(l), body)
                if (last is PagePart.Text) out[out.lastIndex] = PagePart.Text(last.paras + p) else out += PagePart.Text(p)
            } else band += l
        }
        flush()
        return out
    }

    /** An icon or a smudge read as a letter or two. */
    private fun isNoise(l: ScanLine): Boolean {
        val letters = l.text.count { it.isLetterOrDigit() }
        return l.height <= 0 || letters == 0 || (letters <= 5 && l.sure < 0.2f) || (letters <= 3 && l.sure < 0.6f) || (letters == 1 && l.text.trim().length <= 3 && !l.text.trim()[0].isDigit())
    }

    /** The empty strip between two columns, or null for an ordinary page. */
    private fun gutter(lines: List<ScanLine>, pageWidth: Int): Int? {
        if (lines.size < 10) return null
        val from = lines.minOf { it.left }
        val to = lines.maxOf { it.right }
        if (to - from < pageWidth / 2) return null
        var best: Int? = null
        var bestScore = 0
        var start = 0
        var x = from + (to - from) * 20 / 100
        val end = from + (to - from) * 75 / 100
        val step = ((to - from) / 200).coerceAtLeast(1)
        // The middle of the strip crossed by the fewest lines, with enough lines on both sides.
        while (x <= end) {
            val crossing = lines.count { it.left < x && it.right > x }
            val left = lines.count { it.right <= x && it.text.length >= 4 }
            val right = lines.count { it.left >= x && it.text.length >= 4 }
            val score = if (minOf(left, right) >= 3 && maxOf(left, right) >= 6 && crossing * 8 <= lines.size) 1000 - crossing * 20 + minOf(left, right) else 0
            if (score > bestScore) { bestScore = score; best = x; start = x }
            else if (score == bestScore && score > 0 && x - step * 60 < start) best = (start + x) / 2
            x += step
        }
        return best
    }

    private fun rows(lines: List<ScanLine>): List<List<ScanLine>> {
        val rows = mutableListOf<MutableList<ScanLine>>()
        for (l in lines.sortedBy { it.midY }) {
            val row = rows.lastOrNull()
            if (row != null && l.midY - row.map { it.midY }.average() < minOf(l.height, row.first().height) * 0.5) row += l else rows += mutableListOf(l)
        }
        return rows.map { r -> r.sortedBy { it.left } }
    }

    /** A real table: three or more rows under each other with three or more cells in the same places. */
    private fun grid(lines: List<ScanLine>, body: Int): List<PagePart>? {
        val rows = rows(lines)
        val out = mutableListOf<PagePart>()
        var loose = mutableListOf<ScanLine>()
        var found = false
        var i = 0
        while (i < rows.size) {
            var j = i
            while (j < rows.size && rows[j].size >= 3 && (j == i || rows[j].first().top - rows[j - 1].maxOf { it.bottom } < body * 3)) j++
            if (j - i >= 3) {
                if (loose.isNotEmpty()) out += PagePart.Text(paras(loose, body))
                loose = mutableListOf()
                val columns = mutableListOf<IntArray>() // left and right edge of each column
                for (c in rows.subList(i, j).flatten().sortedBy { it.left }) {
                    val col = columns.firstOrNull { c.left < it[1] && c.right > it[0] }
                    if (col == null) columns += intArrayOf(c.left, c.right)
                    else { col[0] = minOf(col[0], c.left); col[1] = maxOf(col[1], c.right) }
                }
                columns.sortBy { it[0] }
                out += PagePart.Grid(rows.subList(i, j).map { r ->
                    columns.map { col -> r.filter { (it.left + it.right) / 2 in col[0]..col[1] }.joinToString(" ") { it.text } }
                })
                found = true
                i = j
            } else {
                loose += rows[i]
                i++
            }
        }
        if (!found) return null
        if (loose.isNotEmpty()) out += PagePart.Text(paras(loose, body))
        return out
    }

    /** Lines of one column joined into paragraphs, with headings, bullets and centred lines kept. */
    internal fun paras(column: List<ScanLine>, body: Int): List<Para> {
        // Pieces of the same line (a wide gap in it) first become one line again.
        val lines = rows(column).map { r ->
            ScanLine(r.joinToString(" ") { it.text.trim() }, r.minOf { it.left }, r.minOf { it.top }, r.maxOf { it.right }, r.maxOf { it.bottom })
        }
        val from = lines.minOf { it.left }
        val to = lines.maxOf { it.right }
        val wide = (to - from).coerceAtLeast(1)
        val out = mutableListOf<Para>()
        var last: ScanLine? = null
        var starts = false // the line before is the first of its paragraph
        for (l in lines) {
            val mark = BULLET.find(l.text)
            val text = if (mark != null) l.text.substring(mark.range.last + 1).trim() else l.text.trim()
            val ratio = l.height.toFloat() / body
            // A slightly turned photo makes long lines look taller than they are: only short ones can be headings.
            val size = if (ratio < 0.6f) 9 else if (ratio > 1.45f && text.length <= 40) (11 * ratio).toInt().coerceIn(14, 24) else 11
            val letters = text.filter { it.isLetter() }
            val capitals = letters.length >= 4 && letters.all { it.isUpperCase() } && text.length <= 45
            val leftGap = l.left - from
            val rightGap = to - l.right
            val centered = mark == null && leftGap > wide * 0.1 && rightGap > wide * 0.1 && kotlin.math.abs(leftGap - rightGap) < wide * 0.1
            val gap = last?.let { l.top - it.bottom } ?: 0
            val before = out.lastOrNull()
            // A word that would still have fitted on the line above was put on a new line on purpose.
            val firstWord = text.substringBefore(' ').length + 1
            val full = last != null && last.right + firstWord * (last.width / last.text.length.coerceAtLeast(1)) > to - body * 0.3
            val goesOn = text.firstOrNull()?.let { it.isLowerCase() || it.isDigit() } == true
            // Set in under its first line: "• Active member in / TECH-EXPO."
            val hangs = last != null && before != null && starts && l.left - last.left in (body * 0.6f).toInt()..body * 4 && !before.centered &&
                (before.bullet || full)
            val joins = last != null && before != null && mark == null && (!capitals || hangs) && before.size == size && size <= 13 && !before.bold &&
                gap < body * 0.9 && !LABEL.containsMatchIn(text) && !WEB.containsMatchIn(before.text) &&
                (hangs || if (full) before.centered == centered || goesOn else goesOn && !ENDS.containsMatchIn(before.text))
            if (joins) {
                val glue = if (before!!.text.endsWith("-") && text.firstOrNull()?.isLowerCase() == true) "" else " "
                out[out.lastIndex] = before.copy(text = before.text + glue + text)
                starts = false
            } else if (text.isNotEmpty()) {
                out += Para(text, size, bold = capitals || size > 13, centered = centered, bullet = mark != null, gapBefore = gap > body * 1.1)
                starts = true
            }
            last = l
        }
        return out
    }

    private val BULLET = Regex("""^\s*(?:[•●▪◦■□▢▭✓✔➤➢►*·¥«»~=§¤]+|[-–](?=\s)|[ovVY](?=\s+[A-Z][a-z]))\s*""")
    private val ENDS = Regex("""[.:;!?]$""")
    private val WEB = Regex("""\S@\S+$""")
    /** "Date of Birth: ..." starts a line of its own. */
    private val LABEL = Regex("""^[A-Z][\w /.]{1,28}\s*[:=]\s""")

    /** The typed page as plain text, for questions about the file. */
    fun text(parts: List<PagePart>): String = parts.joinToString("\n") { p ->
        when (p) {
            is PagePart.Text -> p.paras.joinToString("\n") { line(it) }
            is PagePart.Columns -> (p.left + p.right).joinToString("\n") { line(it) }
            is PagePart.Grid -> p.rows.joinToString("\n") { it.joinToString(" | ") }
        }
    }

    private fun line(p: Para) = (if (p.bullet) "- " else "") + p.text
}
