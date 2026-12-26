package com.xarvis.ai.know

import com.xarvis.ai.memory.Related
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ln

/**
 * What Claude and Codex wrote down about Rex's projects, as XARVIS's own knowledge (Rex, 25 Dec 2026: "xarvis should know
 * everything, what you and codex know about project"). Notes are cut into sections by their headings; a question gets
 * the sections that fit it best. Pure, unit-tested; [ProjectBrain] fetches the notes.
 */
object Knowledge {
    /** One repo whose notes count: which files ([include]/[exclude], with * and **) and words that mean it ([topics]). */
    data class Source(val name: String, val owner: String, val repo: String, val include: List<String>, val exclude: List<String>, val topics: List<String>, val desk: Boolean = false)

    data class Section(val source: String, val path: String, val title: String, val text: String)

    /** The list Claude keeps in Rex's private bridge repo, so nothing private is named in this public code. */
    fun sources(json: String): List<Source> = runCatching {
        val arr = JSONObject(json).getJSONArray("sources")
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.getJSONObject(i)
            val (owner, repo) = o.getString("repo").split("/").takeIf { it.size == 2 } ?: return@mapNotNull null
            Source(o.optString("name", repo), owner, repo, o.optJSONArray("include").strings().ifEmpty { listOf("**.md") }, o.optJSONArray("exclude").strings(), o.optJSONArray("topics").strings(), o.optBoolean("desk"))
        }
    }.getOrDefault(emptyList())

    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { optString(it) }.filter { it.isNotBlank() }

    fun wanted(s: Source, path: String): Boolean = s.include.any { glob(it, path) } && s.exclude.none { glob(it, path) }

    /** "docs/ **" (everything below), "*.md" (only in the top folder), "**.md" (anywhere). */
    fun glob(pattern: String, path: String): Boolean {
        val re = pattern.split("**").joinToString(".*") { part -> part.split("*").joinToString("[^/]*") { if (it.isEmpty()) "" else Regex.escape(it) } }
        return Regex("(?i)$re").matches(path)
    }

    /** A note cut at its headings; long parts are cut again at paragraphs and lines. */
    fun sections(source: String, path: String, text: String): List<Section> {
        val out = ArrayList<Section>()
        val heads = ArrayList<Pair<Int, String>>()
        val body = StringBuilder()
        var fenced = false
        fun flush() {
            val t = body.toString().trim()
            body.setLength(0)
            if (t.isEmpty()) return
            val title = heads.joinToString(" › ") { it.second }.ifBlank { path.substringAfterLast('/') }
            for (part in cut(t)) out += Section(source, path, title, part)
        }
        for (line in text.lineSequence()) {
            if (line.trimStart().startsWith("```")) fenced = !fenced
            val h = if (fenced) null else Regex("""^(#{1,4})\s+(.+)$""").find(line)
            if (h != null) {
                flush()
                val level = h.groupValues[1].length
                heads.removeAll { it.first >= level }
                heads += level to h.groupValues[2].trim().trim('#', ' ')
            } else body.append(line).append('\n')
        }
        flush()
        return out
    }

    private fun cut(t: String): List<String> {
        if (t.length <= PART) return listOf(t)
        val out = ArrayList<String>()
        val now = StringBuilder()
        for (line in t.split("\n").flatMap { if (it.length > PART) it.chunked(PART) else listOf(it) }) {
            if (now.length + line.length > PART && now.isNotBlank()) { out += now.toString().trim(); now.setLength(0) }
            now.append(line).append('\n')
        }
        if (now.isNotBlank()) out += now.toString().trim()
        return out
    }

    /** The sections that fit [question] best: rare words count more, words in a heading or file name count double. */
    fun find(all: List<Section>, question: String, limit: Int = 6): List<Section> {
        val want = Related.words(question).map(::stem).toSet()
        if (want.isEmpty() || all.isEmpty()) return emptyList()
        val texts = all.map { s -> count(s.text) }
        val titles = all.map { s -> count(s.title + " " + s.path.replace('/', ' ').replace('-', ' ') + " " + s.source).keys }
        val df = want.associateWith { w -> all.indices.count { texts[it].containsKey(w) || w in titles[it] } }
        val n = all.size.toDouble()
        return all.indices.map { i ->
            all[i] to want.sumOf { w ->
                val tf = texts[i][w] ?: 0
                val weight = ln(1 + n / (1 + (df[w] ?: 0)))
                weight * (tf * 2.2 / (tf + 1.2) + if (w in titles[i]) 1.5 else 0.0)
            }
        }.filter { it.second > 0 }.sortedByDescending { it.second }.take(limit).map { it.first }
    }

    private fun count(t: String): Map<String, Int> =
        t.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.length > 2 }.groupingBy(::stem).eachCount()

    private fun stem(w: String) = if (w.length > 4 && w.endsWith("s") && !w.endsWith("ss")) w.dropLast(1) else w

    /** The found sections as text for the brain, at most [max] characters. */
    fun asText(found: List<Section>, max: Int): String {
        val sb = StringBuilder()
        for (s in found) {
            val block = "[${s.source}: ${s.path} — ${s.title}]\n${s.text}\n\n"
            if (sb.length + block.length > max) { if (sb.isEmpty()) sb.append(block.take(max)); continue }
            sb.append(block)
        }
        return sb.toString().trim()
    }

    /** What is in [new] that wasn't in [old] (both path → text), as "path: new line" for a short summary. */
    fun news(old: Map<String, String>, new: Map<String, String>, max: Int = 6_000): String {
        val sb = StringBuilder()
        for ((path, text) in new) {
            val before = old[path]?.lineSequence()?.map { it.trim() }?.toSet() ?: emptySet()
            val fresh = text.lineSequence().map { it.trim() }.filter { it.length > 3 && it !in before }.toList()
            if (fresh.isEmpty()) continue
            sb.append("== $path").append(if (path !in old) " (new)" else "").append('\n')
            // Every file gets its share, so one long note can't hide the others.
            sb.append(fresh.joinToString("\n").take(max / 4)).append('\n')
            if (sb.length > max) break
        }
        return sb.toString().take(max).trim()
    }

    /** Whether Rex's message is about his projects: it names one of the [topics]. */
    fun about(message: String, topics: Collection<String>): Boolean = topics.any { t ->
        t.isNotBlank() && Regex("(?i)(?<![\\p{L}\\p{N}])" + Regex.escape(t.trim()) + "(?![\\p{L}\\p{N}])").containsMatchIn(message)
    }

    /**
     * The page of the job book that tells how [goal] is done, or "" (Rex, 26 Dec 2026: "keep record so xarvis can access
     * and get help from there when I throw a job"). Pages are `knowledge/job-*.md`, one heading a job, with a line
     * "Say: …; …" of what Rex asks; the page counts when most words of one of those are in the goal.
     */
    fun jobPage(all: List<Section>, goal: String, max: Int = 2_000): String {
        val want = Related.words(goal).map(::stem).toSet()
        if (want.isEmpty()) return ""
        val best = all.filter { JOB_FILE.containsMatchIn(it.path) }.mapNotNull { s ->
            val says = SAY.find(s.text)?.groupValues?.get(1) ?: return@mapNotNull null
            val score = says.split(';').maxOf { say ->
                val words = Related.words(say).map(::stem).toSet()
                val hits = words.count { it in want }
                if (words.isEmpty() || hits < minOf(2, words.size) || hits < words.size * 0.66) 0.0 else hits + hits.toDouble() / words.size
            }
            (s to score).takeIf { score > 0 }
        }.maxByOrNull { it.second }?.first ?: return ""
        val text = all.filter { it.path == best.path && it.title == best.title }.joinToString("\n") { it.text }
        return (best.title.substringAfterLast("› ") + "\n" + text.lineSequence().filterNot { SAY.containsMatchIn(it) || it.startsWith("Tried:") }.joinToString("\n")).trim().take(max)
    }

    private val JOB_FILE = Regex("""(?i)(?:^|/)job-[^/]*\.md$""")
    private val SAY = Regex("""(?im)^Say:\s*(.+)$""")

    private const val PART = 1_400
}
