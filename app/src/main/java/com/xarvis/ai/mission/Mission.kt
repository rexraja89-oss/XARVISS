package com.xarvis.ai.mission

/**
 * A mission from Claude (Rex, 24 Nov 2026: "programming a task whenever you wish inside XARVIS… it performs all the
 * steps and reports back to you"): a short script of exact steps that XARVIS runs with its Hands and answers with a
 * report (screenshots, screen text, what worked). Written by Claude in Rex's private bridge repo, never anywhere else.
 *
 * The language, one step a line (blank lines and `#` comments ignored):
 * ```
 * MISSION: Check Galaxy AI call features      (optional title)
 * PHONE: benco                                (optional; without it the S22 runs it)
 * SKILL: Good morning message                 (when every step worked, XARVIS keeps this job as Rex's skill: "do my good
 *                                              morning message"; "SAVE SKILL: name" keeps it without doing it now)
 * open Settings
 * tap Galaxy AI                               (quotes optional: tap "Call assist"; scrolls down to find it)
 * try tap Call assist                         ("try" = a miss doesn't stop the mission; waits only 3 s)
 * if Skip ad: tap Skip ad                     (runs the step only if "Skip ad" is on screen right now; no waiting)
 * long Photo 1                                (long press)
 * tapxy 0.5 0.3                               (a spot, as parts of the screen width/height)
 * type hello                                  (into the box with the cursor)
 * type hello into Search                      (REPLACES what's in the box labelled/hinted "Search"; the last " into " counts, \n = new line)
 * type {message=Good morning} into Message     (in a skill: a text that changes each time, with one for this run)
 * clear Search                                (empties that box)
 * enter                                       (the keyboard's Enter/Send/Search in the box with the cursor)
 * download channel/logo.png                   (a file from this repo → the phone's Pictures/XARVIS/Missions)
 * scroll down | scroll up
 * swipe left | swipe right [at 30%]          (sideways, e.g. the quick panel's pages; at = height, middle by default)
 * swipe 0.8 0.3 0.2 0.3                      (from x y to x y, as parts of the screen or %)
 * upload recording | video | picture [N]     (the phone's newest one, or the Nth newest → this repo's "media" release)
 * back | home | recents | notifications | quick
 * wait 5                                      (seconds, at most 300: "wait 1500" isn't 1.5 s, so it's refused)
 * wait for Connected 30                       (until it's on screen, at most 30 s; 15 by default)
 * look Galaxy AI page                         (screenshot + screen text into the report)
 * read                                        (screen layout only: every label with its x%,y% spot)
 * read full                                   (all the text on screen, uncut: a long note or page)
 * note any words                              (a line in the report)
 * url https://example.com                     (opens it in the browser)
 * crashes                                     (XARVIS's own saved crash reports)
 * state                                       (the phone's condition without its screen: app in front, lock, battery,
 *                                              heat, network, Hands, version, who is driving; quiet)
 * expect ChatGPT                              (stops here unless that app is in front, so nothing lands in another app)
 * check App installed                         (fails unless that label is on screen now: one look, no waiting)
 * release                                     (this line is done: the other assistant may drive at once; quiet)
 * unlink benco                                (forgets a linked phone by name; no screen needed)
 * keep ably                                   (saves the API key shown on screen inside XARVIS; never reported)
 * FINALLY:                                    (the steps after it always run, even when a step before failed —
 *                                              to switch back off what the mission switched on; not after STOP)
 * ```
 */
data class Mission(val title: String, val phone: String, val steps: List<Step>, val problems: List<String>, val skill: String = "", val skillOnly: Boolean = false) {

    data class Step(val line: Int, val text: String, val kind: Kind, val arg: String = "", val arg2: String = "", val seconds: Int = 0, val optional: Boolean = false, val onlyIf: String = "", val always: Boolean = false, val variable: String = "")

    enum class Kind { OPEN, TAP, LONG, TAPXY, TYPE, ENTER, CLEAR, DOWNLOAD, SCROLL, SWIPE, UPLOAD, KEY, WAIT, WAIT_FOR, LOOK, READ, NOTE, URL, CRASHES, KEEP, UNLINK, DRAG, CODEX, STATE, EXPECT, CHECK, RELEASE, PICK }

    companion object {
        const val MAX_STEPS = 80
        /** The longest `wait` / `wait for`, in seconds. */
        const val MAX_WAIT_S = 300

        /**
         * Why a `wait` is too long to run, or null. Waits are seconds; one over [MAX_WAIT_S] used to shrink to 300
         * without a word, and "wait 1500" (meant as 1.5 s) held Codex for five minutes (19 Dec 2026). Rex approved
         * catching such mistakes before they run (20 Dec 2026), so the whole command isn't started.
         */
        fun tooLong(line: String): String? {
            val m = LONG_WAIT.find(line.trim()) ?: return null
            val n = m.groupValues[1].ifEmpty { m.groupValues[2] }.toLongOrNull()
            if (n != null && n <= MAX_WAIT_S) return null
            val long = when {
                n == null -> "far too long"
                n >= 3600 -> "$n s would be ${n / 3600} h ${n % 3600 / 60} min"
                else -> "$n s would be ${n / 60} min ${n % 60} s"
            }
            return "waits are in seconds, at most $MAX_WAIT_S ($long); wait in parts, or between commands"
        }
        // "wait N", or "wait for Label N" where N is 1 to 3 digits, as [step] reads them ("wait for Room 1001" is a label).
        private val LONG_WAIT = Regex("""^(?:if\s+.+?:\s+)?(?:try\s+)?wait\s+(?:(\d+)|for\s+.+?\s+(\d{1,3}))\s*s?$""", RegexOption.IGNORE_CASE)

        /** "owner/name" → (owner, name); null if it isn't that shape. */
        fun split(full: String): Pair<String, String>? {
            val m = Regex("""^\s*([A-Za-z0-9-]+)/([A-Za-z0-9._-]+)\s*$""").find(full) ?: return null
            return m.groupValues[1] to m.groupValues[2]
        }

        /** A mission file's id ("2026-11-24-galaxy-ai.txt" → "2026-11-24-galaxy-ai"); null for anything else. */
        fun missionId(file: String): String? =
            Regex("""^([A-Za-z0-9._-]{1,80})\.(?:txt|md)$""").find(file)?.groupValues?.get(1)?.takeIf { !it.startsWith(".") }
        private val KEYS = setOf("back", "home", "recents", "notifications", "quick")

        fun parse(text: String): Mission {
            var title = ""
            var phone = ""
            val steps = ArrayList<Step>()
            val problems = ArrayList<String>()
            var always = false
            var skill = ""
            var skillOnly = false
            text.lines().forEachIndexed { i, raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) return@forEachIndexed
                header(line, "MISSION")?.let { title = it; return@forEachIndexed }
                header(line, "PHONE")?.let { phone = it; return@forEachIndexed }
                header(line, "SKILL")?.let { skill = it; return@forEachIndexed }
                header(line, "SAVE SKILL")?.let { skill = it; skillOnly = true; return@forEachIndexed }
                if (header(line, "FINALLY") == "") { always = true; return@forEachIndexed }
                tooLong(line)?.let { problems += "line ${i + 1}: \"$line\" — $it"; return@forEachIndexed }
                val step = step(i + 1, line)
                if (step == null) problems += "line ${i + 1}: I don't understand \"$line\"" else steps += if (always) step.copy(always = true) else step
            }
            if (steps.size > MAX_STEPS) problems += "more than $MAX_STEPS steps; split it into two missions"
            return Mission(title.ifBlank { "Mission" }, phone, steps.take(MAX_STEPS), problems, skill, skillOnly)
        }

        private val CHANGING = Regex("""(?s)^\{([A-Za-z][A-Za-z0-9 ]{0,20})=(.+)\}$""")

        private fun frac(t: String): Float? = t.removeSuffix("%").toFloatOrNull()?.let { if (it > 1f) it / 100f else it }?.takeIf { it in 0f..1f }

        /** "left [at 30%]" / "right" / "x y x2 y2" → ("x,y", "x2,y2") as parts of the screen; null if it isn't one. */
        private fun swipe(rest: String): Pair<String, String>? {
            val dir = Regex("""^(left|right)(?:\s+at\s+(\S+))?$""", RegexOption.IGNORE_CASE).find(rest.trim())
            if (dir != null) {
                val y = if (dir.groupValues[2].isBlank()) 0.5f else frac(dir.groupValues[2]) ?: return null
                return if (dir.groupValues[1].lowercase() == "left") "0.85,$y" to "0.15,$y" else "0.15,$y" to "0.85,$y"
            }
            val n = rest.trim().split(Regex("""[\s,]+""")).map { frac(it) ?: return null }
            return if (n.size == 4) "${n[0]},${n[1]}" to "${n[2]},${n[3]}" else null
        }

        private fun header(line: String, name: String): String? =
            Regex("""^$name\s*:\s*(.*)$""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)?.trim()

        private fun unquote(s: String): String {
            val t = s.trim()
            return if (t.length >= 2 && (t.first() == '"' && t.last() == '"' || t.first() == '\'' && t.last() == '\'')) t.substring(1, t.length - 1) else t
        }

        private fun lines(t: String) = t.replace("\\n", "\n")

        fun step(n: Int, original: String): Step? {
            var line = original
            var optional = false
            var onlyIf = ""
            // "if <label>: <step>" — only when that label is on screen now (one look, no waiting).
            Regex("""^if\s+(.+?)\s*:\s+(\S.*)$""", RegexOption.IGNORE_CASE).find(line)?.let {
                onlyIf = unquote(it.groupValues[1]); line = it.groupValues[2]; optional = true
                if (onlyIf.isBlank()) return null
            }
            Regex("""^try\s+""", RegexOption.IGNORE_CASE).find(line)?.let { optional = true; line = line.substring(it.range.last + 1) }
            val verb = line.substringBefore(' ').lowercase()
            val rest = line.substringAfter(' ', "").trim()
            fun s(kind: Kind, arg: String = "", arg2: String = "", seconds: Int = 0) = Step(n, original, kind, arg, arg2, seconds, optional, onlyIf)
            return when (verb) {
                "open" -> rest.takeIf { it.isNotBlank() }?.let { s(Kind.OPEN, unquote(it)) }
                "tap", "click", "press" -> rest.takeIf { it.isNotBlank() }?.let { s(Kind.TAP, unquote(it)) }
                "long" -> rest.removePrefix("press ").takeIf { it.isNotBlank() }?.let { s(Kind.LONG, unquote(it)) }
                // "pick My CV.pdf": a tap with the "controlling" banner hidden for a moment — Android's file picker ignores
                // touches while another app's window covers part of the screen (it filters obscured touches).
                "pick" -> rest.takeIf { it.isNotBlank() }?.let { s(Kind.PICK, unquote(it)) }
                // "drag King Ludo to 50% 60%": hold the thing, then carry it there (an app icon onto the home screen).
                "drag" -> Regex("""^(.+?)\s+to\s+(\S+?)[\s,]+(\S+)$""", RegexOption.IGNORE_CASE).find(rest.trim())?.let { m ->
                    val x = frac(m.groupValues[2]) ?: return@let null
                    val y = frac(m.groupValues[3]) ?: return@let null
                    s(Kind.DRAG, unquote(m.groupValues[1]), "$x,$y")
                }
                "tapxy" -> {
                    val nums = rest.split(Regex("""[\s,]+""")).mapNotNull { it.removeSuffix("%").toFloatOrNull() }
                    if (nums.size != 2) null else {
                        val (x, y) = nums.map { if (it > 1f) it / 100f else it }
                        if (x !in 0f..1f || y !in 0f..1f) null else s(Kind.TAPXY, x.toString(), y.toString())
                    }
                }
                "type" -> {
                    if (rest.isBlank()) null else {
                        // The LAST " into " names the box, so the text itself may say "into"; "\n" in the text = a new line.
                        val into = Regex("""^(.*)\s+into\s+(.+)$""", RegexOption.IGNORE_CASE).find(rest)
                        val what = unquote(if (into != null) into.groupValues[1] else rest)
                        val changing = CHANGING.find(what)
                        s(Kind.TYPE, lines(changing?.groupValues?.get(2) ?: what), if (into != null) unquote(into.groupValues[2]) else "")
                            .copy(variable = changing?.groupValues?.get(1)?.trim().orEmpty())
                    }
                }
                "enter" -> if (rest.isBlank()) s(Kind.ENTER) else null
                "clear" -> rest.takeIf { it.isNotBlank() }?.let { s(Kind.CLEAR, unquote(it)) }
                "download" -> unquote(rest).takeIf { Regex("""^[A-Za-z0-9._/-]{1,200}$""").matches(it) && ".." !in it }?.let { s(Kind.DOWNLOAD, it) }
                "scroll", "swipe" -> when (rest.lowercase()) {
                    "", "down" -> s(Kind.SCROLL, "down")
                    "up" -> s(Kind.SCROLL, "up")
                    else -> swipe(rest)?.let { (a, b) -> s(Kind.SWIPE, a, b) }
                }
                "upload" -> {
                    val num = Regex("""\s+(\d{1,2})$""").find(rest)
                    val nth = (num?.groupValues?.get(1)?.toIntOrNull() ?: 1).coerceAtLeast(1)
                    val words = (if (num != null) rest.substring(0, num.range.first) else rest)
                    when (val what = words.lowercase().removePrefix("the ").removePrefix("newest ").removePrefix("latest ").trim()) {
                        "", "recording", "screen recording" -> s(Kind.UPLOAD, "recording", nth.toString())
                        "video" -> s(Kind.UPLOAD, "video", nth.toString())
                        "picture", "photo", "screenshot" -> s(Kind.UPLOAD, if (what == "screenshot") "screenshot" else "picture", nth.toString())
                        else -> null
                    }
                }
                in KEYS -> if (rest.isBlank()) s(Kind.KEY, verb) else null
                "wait" -> {
                    val f = Regex("""^for\s+(.+?)(?:\s+(\d{1,3})\s*s?)?$""", RegexOption.IGNORE_CASE).find(rest)
                    when {
                        f != null -> s(Kind.WAIT_FOR, unquote(f.groupValues[1]), seconds = (f.groupValues[2].toIntOrNull() ?: 15).coerceIn(1, 300))
                        else -> rest.removeSuffix("s").trim().toIntOrNull()?.let { s(Kind.WAIT, seconds = it.coerceIn(1, 300)) }
                    }
                }
                "look", "report", "screenshot" -> s(Kind.LOOK, unquote(rest))
                "read" -> when (rest.lowercase()) {
                    "" -> s(Kind.READ)
                    "full", "all", "everything" -> s(Kind.READ, "full")
                    else -> null
                }
                "note" -> s(Kind.NOTE, rest)
                "url" -> rest.takeIf { it.startsWith("http://") || it.startsWith("https://") }?.let { s(Kind.URL, it) }
                "crashes" -> s(Kind.CRASHES)
                "unlink" -> unquote(rest).takeIf { it.trim().length >= 3 }?.let { s(Kind.UNLINK, it.trim()) }
                "keep" -> if (rest.lowercase() == "ably") s(Kind.KEEP, "ably") else null
                // Codex's switch on this phone, without its screen (Claude's line only, when Rex asks; 18 Dec 2026).
                "codex" -> when (rest.lowercase()) {
                    "on", "off" -> s(Kind.CODEX, rest.lowercase())
                    else -> null
                }
                // Claude's and Codex's checks, approved by Rex on 20 Dec 2026 ("Yes approve 1 to 4").
                "state" -> if (rest.isBlank()) s(Kind.STATE) else null
                "expect" -> unquote(rest).takeIf { it.isNotBlank() }?.let { s(Kind.EXPECT, it) }
                "check" -> unquote(rest).takeIf { it.isNotBlank() }?.let { s(Kind.CHECK, it) }
                "release" -> if (rest.isBlank()) s(Kind.RELEASE) else null
                else -> null
            }
        }
    }
}
