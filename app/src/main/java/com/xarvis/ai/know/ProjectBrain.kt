package com.xarvis.ai.know

import android.content.Context
import android.util.Log
import com.xarvis.ai.XarvisApp
import com.xarvis.ai.code.XarvisCode
import com.xarvis.ai.mission.BridgeRepo
import com.xarvis.ai.mission.Mission
import com.xarvis.ai.mission.MissionBridge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Keeps the notes of Rex's projects on this phone and looks at them again every few hours: Claude and Codex's shared desk,
 * the games, XARVIS's own notes. Only text notes, and only those that changed (a few KB), so it's fine on mobile data.
 * Which repos: `knowledge/sources.json` in Rex's private bridge repo. Notes that hold a key are never kept.
 */
object ProjectBrain {
    private const val TAG = "XarvisKnow"
    private const val EVERY_MS = 4 * 3_600_000L
    private const val LIST = "knowledge/sources.json"
    private const val MAX_FILE = 200_000
    private val lock = Mutex()

    @Volatile private var loaded: Pair<List<Knowledge.Source>, List<Knowledge.Section>>? = null

    private fun dir(c: Context) = File(c.filesDir, "know").apply { mkdirs() }
    private fun file(c: Context, s: Knowledge.Source) = File(dir(c), "${s.owner}-${s.repo}-${s.name.filter { it.isLetterOrDigit() }}.json") // two sources may share a repo: with one file for both, the second wiped the first (26 Dec 2026)
    private fun prefs(c: Context) = c.getSharedPreferences("know", Context.MODE_PRIVATE)

    /** Runs for as long as XARVIS does. */
    suspend fun keepFresh(c: Context) {
        delay(90_000) // not while XARVIS is starting
        while (true) {
            val wait = prefs(c).getLong("at", 0L) + EVERY_MS - System.currentTimeMillis()
            if (wait > 0) { delay(minOf(wait, EVERY_MS)); continue }
            val said = refresh(c)
            // Offline or refused: again in half an hour.
            if (said.startsWith("Couldn't")) delay(30 * 60_000L)
        }
    }

    private fun read(c: Context, s: Knowledge.Source): Map<String, Pair<String, String>> = runCatching {
        val o = JSONObject(file(c, s).readText())
        o.keys().asSequence().associateWith { k -> o.getJSONObject(k).let { it.getString("sha") to it.getString("text") } }
    }.getOrDefault(emptyMap())

    private fun sourcesHere(c: Context) = Knowledge.sources(runCatching { File(dir(c), "sources.json").readText() }.getOrDefault(""))

    private fun all(c: Context): Pair<List<Knowledge.Source>, List<Knowledge.Section>> = loaded ?: run {
        val sources = sourcesHere(c)
        (sources to sources.flatMap { s -> read(c, s).flatMap { (path, v) -> Knowledge.sections(s.name, path, v.second) } }).also { loaded = it }
    }

    /** Fetches what changed; a line about it ("Couldn't …" when it failed). */
    suspend fun refresh(c: Context): String = lock.withLock {
        withContext(Dispatchers.IO) {
            try {
                val core = (c.applicationContext as XarvisApp).core
                val token = core.githubKey() ?: return@withContext "Couldn't look: there's no GitHub key on this phone (☰ → Control → XARVIS Code)."
                val (owner, bridge) = Mission.split(MissionBridge.repo(c)) ?: return@withContext "Couldn't look: the bridge repo isn't set."
                val list = BridgeRepo(token, owner, bridge).text(LIST)
                val sources = Knowledge.sources(list)
                if (sources.isEmpty()) return@withContext "Couldn't look: the list of projects is empty."
                File(dir(c), "sources.json").writeText(list)
                var changed = 0
                val news = StringBuilder()
                val missed = ArrayList<String>()
                for (s in sources) {
                    try {
                        val old = read(c, s)
                        val now = LinkedHashMap<String, Pair<String, String>>()
                        val fresh = LinkedHashMap<String, String>()
                        for ((path, sha) in BridgeRepo(token, s.owner, s.repo).tree(MAX_FILE).filterKeys { Knowledge.wanted(s, it) }) {
                            val kept = old[path]?.takeIf { it.first == sha }
                            if (kept != null) { now[path] = kept; continue }
                            val text = BridgeRepo(token, s.owner, s.repo).text(path)
                            if (XarvisCode.secretsIn(text).isNotEmpty()) continue
                            now[path] = sha to text
                            fresh[path] = text
                        }
                        if (fresh.isEmpty() && now.keys == old.keys) continue
                        changed += fresh.size
                        val o = JSONObject()
                        now.forEach { (p, v) -> o.put(p, JSONObject().put("sha", v.first).put("text", v.second)) }
                        val tmp = File(dir(c), "${s.repo}.tmp")
                        tmp.writeText(o.toString())
                        tmp.renameTo(file(c, s))
                        // The first look isn't news: everything is new then.
                        if (old.isNotEmpty() && fresh.isNotEmpty()) news.append("# ${s.name}\n").append(Knowledge.news(old.mapValues { it.value.second }, fresh)).append("\n\n")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        missed += s.name
                        Log.w(TAG, "${s.name}: ${e.message}")
                    }
                }
                loaded = null
                prefs(c).edit().putLong("at", System.currentTimeMillis()).apply()
                if (news.isNotBlank()) keepNews(c, news.toString())
                val count = all(c).second.map { it.source to it.path }.distinct().size
                "I know $count notes from ${sources.size - missed.size} projects" + (if (changed > 0) ", $changed new or changed" else ", nothing new") +
                    (if (missed.isEmpty()) "." else "; I couldn't reach ${missed.joinToString()}.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "Couldn't look at the project notes: ${e.message}"
            }
        }
    }

    /** What changed, kept as it was written (the brain words it when Rex asks). The newest twenty. */
    private fun keepNews(c: Context, text: String) {
        val f = File(dir(c), "news.json")
        val old = runCatching { JSONArray(f.readText()) }.getOrDefault(JSONArray())
        val out = JSONArray().put(JSONObject().put("at", System.currentTimeMillis()).put("text", text.take(8_000)))
        for (i in 0 until minOf(old.length(), 19)) out.put(old.get(i))
        f.writeText(out.toString())
    }

    /** The latest changes on the desk and in the projects, after looking once more. */
    suspend fun whatsNew(c: Context): String {
        val said = refresh(c)
        val arr = runCatching { JSONArray(File(dir(c), "news.json").readText()) }.getOrDefault(JSONArray())
        val fmt = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.US)
        val news = (0 until minOf(arr.length(), 4)).joinToString("\n\n") { i -> arr.getJSONObject(i).let { "Seen ${fmt.format(it.getLong("at"))}:\n${it.getString("text")}" } }
        val (sources, sections) = all(c)
        val desk = sources.filter { it.desk }.map { it.name }.toSet()
        val board = sections.filter { it.source in desk && Regex("(?i)(BOARD|HANDOVER)\\.md").matches(it.path) }
        return ("Just looked: $said\n\nWhat changed lately:\n" + news.ifBlank { "(nothing since I started following it)" }).take(5_000) +
            "\n\nThe shared desk now:\n" + Knowledge.asText(board, 5_000)
    }

    /** What the notes say about [question], or "" when they say nothing. */
    suspend fun answer(c: Context, question: String): String = withContext(Dispatchers.IO) {
        var here = all(c)
        if (here.second.isEmpty()) { refresh(c); here = all(c) }
        val (_, sections) = here
        val found = Knowledge.find(sections, question)
        if (found.isEmpty()) return@withContext ""
        val overview = sections.filter { it.path.equals("knowledge/overview.md", true) }
        "Rex's own project notes, written by Claude and Codex.\n\nHOW THINGS STAND NOW (the newest; start from this):\n" +
            Knowledge.asText(overview, 3_500) + "\n\nDETAILS (may be older plans: something planned here may be finished by now, and newer dates beat older ones):\n" +
            Knowledge.asText(found.filterNot { it in overview }, 7_500)
    }

    /** The job book's page for [goal], from what this phone has kept ("" when there's none; never waits for the internet). */
    suspend fun job(c: Context, goal: String): String =
        withContext(Dispatchers.IO) { runCatching { Knowledge.jobPage(all(c).second, goal) }.getOrDefault("") }

    /** Whether [message] is about one of the projects. */
    suspend fun about(c: Context, message: String): Boolean =
        withContext(Dispatchers.IO) { runCatching { Knowledge.about(message, sourcesHere(c).flatMap { it.topics }) }.getOrDefault(false) }
}
