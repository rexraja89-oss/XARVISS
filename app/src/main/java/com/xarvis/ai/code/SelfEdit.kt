package com.xarvis.ai.code

/**
 * The careful part of XARVIS changing its own code (Rex, 25 Dec 2026: "Fix…"): small edits instead of whole files, a
 * search through the code, and what a free brain may never touch. Pure, unit-tested.
 */
object SelfEdit {
    /** The new text, or why the edit can't be made. */
    data class Edited(val text: String?, val problem: String = "")

    /** Puts [new] in the place of [old], which must be in [text] exactly once (spaces at line ends don't matter). */
    fun apply(text: String, old: String, new: String): Edited {
        val o = old.trim('\n')
        if (o.isBlank()) return Edited(null, "the first block (the old text) is empty")
        val n = new.trim('\n')
        when (count(text, o)) {
            1 -> return Edited(text.replaceFirst(o, n))
            0 -> Unit
            else -> return Edited(null, "the old text is there more than once: include more lines around it")
        }
        // The same lines, but with other spaces at the ends or another indentation.
        val lines = text.split("\n")
        val want = o.split("\n").map { it.trim() }
        val at = (0..lines.size - want.size).filter { i -> want.indices.all { lines[i + it].trim() == want[it] } }
        if (at.size > 1) return Edited(null, "the old text is there more than once: include more lines around it")
        if (at.isEmpty()) return Edited(null, "the old text isn't in the file: READ it again and copy it exactly")
        fun indent(s: String) = s.takeWhile { it == ' ' }.length
        val first = want.indices.first { want[it].isNotEmpty() }
        val shift = indent(lines[at[0] + first]) - indent(o.split("\n")[first])
        val put = n.split("\n").map { l -> if (l.isBlank()) l else if (shift >= 0) " ".repeat(shift) + l else l.drop(minOf(-shift, indent(l))) }
        return Edited((lines.take(at[0]) + put + lines.drop(at[0] + want.size)).joinToString("\n"))
    }

    /** What's left of a file, and the lines that were taken out of it. */
    data class Moved(val left: String?, val taken: String = "", val problem: String = "")

    /** Takes lines [from] to [to] out of [text] (counted from 1, both included) and puts [instead] there. */
    fun move(text: String, from: Int, to: Int, instead: String?): Moved {
        val lines = text.split("\n")
        if (from < 1 || to < from || to > lines.size) return Moved(null, problem = "the file has ${lines.size} lines")
        val put = instead?.trim('\n')?.takeIf { it.isNotBlank() }?.split("\n").orEmpty()
        return Moved((lines.take(from - 1) + put + lines.drop(to)).joinToString("\n"), lines.subList(from - 1, to).joinToString("\n"))
    }

    /** Lines for a .css or .js file without the <style> or <script> tags around them, which would break it there. */
    fun bare(taken: String, target: String): String {
        val tag = if (target.endsWith(".css")) "style" else if (target.endsWith(".js")) "script" else return taken
        return taken.replace(Regex("""^\s*<$tag\b[^>]*>[ \t]*\n?""", RegexOption.IGNORE_CASE), "").replace(Regex("""\n?[ \t]*</$tag\s*>\s*$""", RegexOption.IGNORE_CASE), "")
    }

    /** "index.html 12-340 style.css" → from which file, which lines, to which file. */
    fun moveOf(arg: String): Triple<String, IntRange, String>? {
        val m = Regex("""^`?([^\s`]+)`?[:\s]+(?:lines?\s+)?(\d+)\s*(?:-|–|to|\.\.)\s*(\d+)\s+(?:(?:to|into|->|→)\s+)?`?([^\s`]+)`?$""").find(arg.trim()) ?: return null
        val (path, a, b, target) = m.destructured
        return Triple(path, (a.toIntOrNull() ?: return null)..(b.toIntOrNull() ?: return null), target)
    }

    private fun count(text: String, part: String): Int {
        var n = 0
        var i = text.indexOf(part)
        while (i >= 0) { n++; i = text.indexOf(part, i + 1) }
        return n
    }

    /** Lines with [query] in them, as "path:line: text" (code first, then notes). */
    fun search(files: Map<String, String>, query: String, max: Int = 40): String {
        val q = query.trim().trim('"', '`')
        if (q.length < 3) return "(search for at least 3 letters)"
        val hits = ArrayList<String>()
        var more = 0
        for ((path, text) in files.entries.sortedBy { (p, _) -> if (p.endsWith(".kt")) 0 else if (p.endsWith(".xml")) 1 else 2 }) {
            text.lineSequence().forEachIndexed { i, line ->
                if (line.contains(q, ignoreCase = true)) if (hits.size < max) hits += "$path:${i + 1}: ${line.trim().take(160)}" else more++
            }
        }
        return if (hits.isEmpty()) "(nothing has \"$q\" in it; try fewer or other words)"
        else hits.joinToString("\n") + if (more > 0) "\n(and $more more: search for something more exact)" else ""
    }

    /** [text] from line [from] on, as much as fits in [chars], with where it is and how to go on. */
    fun page(path: String, text: String, from: Int, chars: Int): String {
        val lines = text.split("\n")
        val start = from.coerceIn(1, lines.size)
        var used = 0
        var end = start - 1
        while (end < lines.size && (used == 0 || used + lines[end].length + 1 <= chars)) { used += lines[end].length + 1; end++ }
        return "(lines $start to $end of ${lines.size}" + (if (end < lines.size) "; READ $path ${end + 1} for more" else "") + ")\n" +
            lines.subList(start - 1, end).joinToString("\n")
    }

    /** "Main.kt 240", "Main.kt:240", "Main.kt lines 240-300" → the path and the first line. */
    fun pathAndLine(arg: String): Pair<String, Int> {
        val m = Regex("""^(\S+?)(?:[:\s]+(?:from\s+)?(?:lines?\s+)?(\d+).*)?$""").find(arg.trim().trim('`')) ?: return arg.trim() to 1
        return m.groupValues[1] to (m.groupValues[2].toIntOrNull() ?: 1)
    }

    /** Why this change of [path] from [old] (null: a new file) to [new] is not allowed, or null when it is. */
    fun refuse(path: String, old: String?, new: String): String? {
        val p = path.trim().removePrefix("./").trimStart('/')
        val file = p.substringAfterLast('/')
        return when {
            ".." in p -> "that path isn't allowed"
            !p.startsWith("app/src/") && !p.startsWith("shared/src/") -> "only the app's own code may change (app/src, shared/src), not the build, the keys or the notes"
            file in LOCKED -> "$file is what keeps Rex in charge of repairs, or his keys: it never changes this way"
            "/test/" in p && old != null -> "existing tests stay as they are: when one fails, the change is wrong"
            old != null && safety(old) != safety(new) -> "the safety rules (money, passwords, codes) are Rex's: they never change"
            file == "AndroidManifest.xml" && permissions(new) != permissions(old.orEmpty()) -> "permissions never change by themselves: Android may refuse the update"
            old != null && old.count { it == '\n' } > SMALL && new.length < old.length * 6 / 10 -> "that would throw away a big part of the file: use EDIT on the few lines that matter"
            else -> null
        }
    }

    /** Every `object Safety { … }` in a file, for comparing. */
    private fun safety(text: String): List<String> = Regex("""object Safety\s*\{""").findAll(text).map { m ->
        var depth = 0
        var i = m.range.last
        while (i < text.length) {
            if (text[i] == '{') depth++
            if (text[i] == '}' && --depth == 0) break
            i++
        }
        text.substring(m.range.first, minOf(i + 1, text.length))
    }.toList() + Regex("""(?m)^.*(?:Safety\.(?:moneyApp|check|secret|money)\(|never\().*$""").findAll(text).map { it.value.trim() }.sorted()

    private fun permissions(text: String) = Regex("""<uses-permission[^>]*>""").findAll(text).map { it.value }.toSet()

    /** The repair's own rules, Rex's yes, and where the keys are kept. */
    private val LOCKED = setOf("SelfEdit.kt", "GitHubAgent.kt", "Repair.kt", "RepairActivity.kt", "BrainKeys.kt")

    private const val SMALL = 60
}
