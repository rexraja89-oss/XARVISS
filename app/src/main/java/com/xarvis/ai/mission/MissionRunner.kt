package com.xarvis.ai.mission

import com.xarvis.ai.agent.PhoneAgent
import com.xarvis.ai.task.SkillMatch

/**
 * Carries out a [Mission] on a phone, step by step, with no brain: the steps are exact, so it's fast and free (the
 * same idea as replaying a taught skill). Every step is written into the report; `look` adds a screenshot and the
 * screen's words; a step that fails (unless it's a `try`) ends the mission with a look at where it stopped.
 *
 * Rex's rules hold here too: nothing with money (banking/payment apps are never opened, and if one comes to the front
 * the mission presses Home and stops), no payment/password/code buttons, nothing typed into password boxes, no codes
 * typed, keys hidden in what goes back. His STOP on the banner ends it. They hold on every line, Claude's and Codex's
 * own alike: Codex's line went without them for a day, and Rex put them back on 19 Dec 2026 ("put it back").
 */
class MissionRunner(private val phone: PhoneAgent.Target, private val io: Io) {

    interface Io {
        suspend fun pause(ms: Long)
        fun now(): Long
        fun progress(line: String)
        /** XARVIS's own saved crash reports (newest first), or "" when there are none. */
        suspend fun crashes(): String
        /** Copies [path] from the bridge repo onto the phone; says where it went. Throws when it can't. */
        suspend fun download(path: String): String = throw IllegalStateException("downloads aren't possible here")
        /** Forgets the linked phone called [name] (exactly one must match); a line saying what happened. */
        suspend fun unlink(name: String): String = throw IllegalStateException("unlinking isn't possible here")
        /** Saves a key found on screen inside XARVIS (never into a report); a line saying what was kept. */
        suspend fun keep(name: String, value: String): String = throw IllegalStateException("keys can't be kept here")
        /** Sends the phone's newest recording/video/picture to the bridge repo; a line saying where it went. */
        suspend fun upload(what: String, nth: Int = 1): String = throw IllegalStateException("uploads aren't possible here")
        /** Rex's "Let Codex use this phone" switch, set without the screen (`codex on|off`, Claude's line only). */
        suspend fun codex(on: Boolean): String = throw IllegalStateException("Codex's switch isn't changed from this line")
        /**
         * `state`: the phone's condition without its screen (Rex, 20 Dec 2026: a quiet status check that shows
         * battery, heat and version, and nothing from his screen). [app] is the app in front, read by the runner.
         */
        suspend fun state(app: String): String = throw IllegalStateException("the phone's state isn't available here")
        /** `release`: this line is done with the phone, so the other assistant may drive at once ([DriveLock]). */
        suspend fun release(): String = throw IllegalStateException("there's no turn to give back here")
        /** Keeps [mission] as one of Rex's skills ("do my …"); a line saying so. Throws when it can't be one. */
        suspend fun learn(mission: Mission): String = throw IllegalStateException("skills can't be kept here")
    }

    data class Look(val n: Int, val afterStep: Int, val title: String, val jpeg: ByteArray?, val text: String)

    data class Report(
        val mission: Mission,
        val finished: Boolean,
        val summary: String,
        val lines: List<String>,
        val looks: List<Look>,
        val seconds: Long,
    )

    private val lines = ArrayList<String>()
    private val looks = ArrayList<Look>()

    suspend fun run(mission: Mission): Report {
        val start = io.now()
        lines.clear()
        looks.clear()
        if (mission.problems.isNotEmpty() || mission.steps.isEmpty()) {
            val why = mission.problems.ifEmpty { listOf("the mission has no steps") }
            return Report(mission, false, "Not started: " + why.joinToString("; "), why.map { "⚠ $it" }, emptyList(), 0)
        }
        if (mission.skillOnly) {
            val said = runCatching { io.learn(mission) }
            val line = said.getOrElse { it.message ?: it.javaClass.simpleName }
            return Report(mission, said.isSuccess, line, listOf((if (said.isSuccess) "🎓 " else "❌ ") + line), emptyList(), 0)
        }
        var finished = true
        var summary = "All ${mission.steps.size} steps done"
        var cleanupFrom = -1 // a failure before the FINALLY steps: they still run
        // Steps that don't use the screen (unlink, note, crashes, download, wait, state, release) don't show the "controlling this phone"
        // banner, so Rex isn't interrupted while he uses the phone.
        val screenless = screenFree(mission)
        try {
            if (!screenless) phone.begin()
            for ((i, step) in mission.steps.withIndex()) {
                val n = i + 1
                if (phone.stopped()) {
                    finished = false; summary = "Stopped: you pressed STOP before step $n"; lines += "⏹ $summary"; break
                }
                if (io.now() - start > MAX_MS) {
                    finished = false; summary = "Stopped: the mission ran longer than ${MAX_MS / 60_000} minutes"; lines += "⏹ $summary"; cleanupFrom = i; break
                }
                io.progress("▶ $n/${mission.steps.size}: ${step.text}")
                if (step.onlyIf.isNotBlank() && runCatching { find(phone.screen(), step.onlyIf) }.getOrNull() == null) {
                    lines += "$n. ➖ `${step.text}` — skipped: \"${step.onlyIf}\" isn't on screen"
                    continue
                }
                val result = runCatching { act(n, step) }.getOrElse { Outcome(false, it.message ?: it.javaClass.simpleName) }
                lines += "$n. ${if (result.ok) "✅" else if (step.optional) "➖" else "❌"} `${step.text}` — ${hide(result.detail)}"
                if (result.hardStop) {
                    finished = false; summary = "Stopped at step $n: ${hide(result.detail)}"; break
                }
                if (!result.ok && !step.optional) {
                    finished = false
                    summary = "Stopped at step $n (`${step.text}`): ${hide(result.detail)}"
                    look(n, "Where it stopped (step $n)")
                    cleanupFrom = i + 1
                    break
                }
                // A banking or payment app must never stay in front (Rex's rule), however it got there. A command that
                // doesn't touch the screen can't have brought one up: it leaves Rex's own banking alone (20 Dec 2026).
                val app = if (screenless) "" else runCatching { phone.screen().app }.getOrDefault("")
                if (PhoneAgent.Safety.moneyApp(app)) {
                    runCatching { phone.key("home") }
                    finished = false
                    summary = "Stopped after step $n: a banking/payment app ($app) came up, and I never use those"
                    lines += "⛔ $summary"
                    break
                }
            }
            if (cleanupFrom >= 0) {
                for (i in cleanupFrom until mission.steps.size) {
                    val step = mission.steps[i]
                    if (!step.always || phone.stopped()) continue
                    val n = i + 1
                    io.progress("🧹 $n/${mission.steps.size}: ${step.text}")
                    val result = runCatching { act(n, step) }.getOrElse { Outcome(false, it.message ?: it.javaClass.simpleName) }
                    lines += "$n. 🧹${if (result.ok) "✅" else "➖"} `${step.text}` — ${hide(result.detail)}"
                    if (result.hardStop) break
                }
            }
        } finally {
            if (!screenless) runCatching { phone.end() }
        }
        if (finished && mission.skill.isNotBlank()) {
            val said = runCatching { io.learn(mission) }
            lines += (if (said.isSuccess) "🎓 " else "❌ ") + said.getOrElse { "not kept as a skill: ${it.message}" }
        }
        return Report(mission, finished, summary, lines.toList(), looks.toList(), (io.now() - start) / 1000)
    }

    private data class Outcome(val ok: Boolean, val detail: String, val hardStop: Boolean = false)

    private suspend fun act(n: Int, step: Mission.Step): Outcome = when (step.kind) {
        Mission.Kind.OPEN -> {
            if (PhoneAgent.Safety.moneyApp(step.arg)) Outcome(false, "I never open banking or payment apps", hardStop = true)
            else {
                val said = phone.open(step.arg)
                io.pause(SETTLE_MS * 2)
                Outcome(said.startsWith("opened"), said)
            }
        }
        Mission.Kind.TAP, Mission.Kind.LONG -> {
            val quick = step.optional || step.onlyIf.isNotBlank()
            tap(step.arg, long = step.kind == Mission.Kind.LONG, waitMs = if (quick) TRY_WAIT_MS else TAP_WAIT_MS, canScroll = !quick)
        }
        Mission.Kind.ENTER -> {
            val ok = phone.enter()
            io.pause(SETTLE_MS)
            Outcome(ok, if (ok) "pressed Enter" else "no text box with the cursor (tap the box first)")
        }
        Mission.Kind.TAPXY -> {
            val s = phone.screen()
            val x = (step.arg.toFloat() * s.width).toInt()
            val y = (step.arg2.toFloat() * s.height).toInt()
            val near = s.elements.filter { it.label.isNotBlank() }.minByOrNull { (it.x - x) * (it.x - x) + (it.y - y) * (it.y - y) }
            if (near != null && dist(near.x, near.y, x, y) < 90 && never(near.label)) {
                Outcome(false, "the spot is on \"${near.label}\", which looks like money, a password or a code — not touched", hardStop = true)
            } else {
                phone.tap(x, y)
                io.pause(SETTLE_MS)
                Outcome(true, "tapped at ${pct(step.arg)}, ${pct(step.arg2)}" + (near?.label?.takeIf { it.isNotBlank() }?.let { " (near \"$it\")" } ?: ""))
            }
        }
        Mission.Kind.TYPE -> type(step.arg, step.arg2)
        Mission.Kind.CLEAR -> {
            val box = findBox(phone.screen(), step.arg)
            when {
                box == null -> Outcome(false, "no text box called \"${step.arg}\" on screen")
                box.password -> Outcome(false, "that's a password box — yours", hardStop = true)
                phone.setText(box.x, box.y, "") -> { io.pause(600); Outcome(true, "emptied \"${step.arg}\"") }
                else -> Outcome(false, "the box wouldn't empty")
            }
        }
        Mission.Kind.DOWNLOAD -> Outcome(true, io.download(step.arg))
        Mission.Kind.SCROLL -> {
            phone.scroll(step.arg != "up")
            io.pause(SETTLE_MS)
            Outcome(true, "scrolled ${step.arg}")
        }
        Mission.Kind.PICK -> {
            phone.banner(false)
            try {
                io.pause(BANNER_GONE_MS)
                // A file picker's list ignores simulated fingers (only real ones or an accessibility click), so the
                // item is clicked through Accessibility first; a plain tap only when the phone can't do that.
                val e = find(phone.screen(), step.arg)
                if (e != null && !never(e.label) && phone.click(e.label)) {
                    io.pause(SETTLE_MS)
                    Outcome(true, "picked \"${e.label}\"")
                } else tap(step.arg, long = false, waitMs = TAP_WAIT_MS, canScroll = true)
            } finally {
                phone.banner(true)
            }
        }
        Mission.Kind.DRAG -> tap(step.arg, long = false, waitMs = TAP_WAIT_MS, canScroll = true, dragTo = step.arg2)
        Mission.Kind.SWIPE -> {
            val (x, y) = step.arg.split(",").map { it.toFloat() }
            val (x2, y2) = step.arg2.split(",").map { it.toFloat() }
            val ok = phone.swipe(x, y, x2, y2)
            io.pause(SETTLE_MS)
            Outcome(ok, if (ok) "swiped from ${pct(x.toString())}, ${pct(y.toString())} to ${pct(x2.toString())}, ${pct(y2.toString())}" else "this phone can't swipe")
        }
        Mission.Kind.UPLOAD -> Outcome(true, io.upload(step.arg, step.arg2.toIntOrNull() ?: 1))
        Mission.Kind.KEY -> {
            phone.key(step.arg)
            io.pause(KEY_SETTLE_MS)
            Outcome(true, "pressed ${step.arg}")
        }
        Mission.Kind.WAIT -> {
            var left = step.seconds * 1000L
            while (left > 0 && !phone.stopped()) { io.pause(minOf(1_000L, left)); left -= 1_000 }
            Outcome(true, "waited ${step.seconds} s")
        }
        Mission.Kind.WAIT_FOR -> {
            val until = io.now() + step.seconds * 1000L
            var found: PhoneAgent.Element? = null
            while (!phone.stopped()) {
                found = find(phone.screen(), step.arg)
                if (found != null || io.now() >= until) break
                io.pause(POLL_MS)
            }
            if (found != null) Outcome(true, "\"${found.label}\" is on screen") else Outcome(false, "\"${step.arg}\" didn't appear within ${step.seconds} s")
        }
        Mission.Kind.LOOK -> {
            val got = look(n, step.arg.ifBlank { "After step $n" })
            Outcome(true, if (got) "looked (screenshot + screen text below)" else "looked (screen text only: " + noShot + ")")
        }
        Mission.Kind.READ -> if (step.arg == "full") {
            val text = phone.fullText()
            if (text == null) Outcome(false, "this phone can't give the whole text") else Outcome(true, "all the text on screen:\n\n```\n" + hide(text) + "\n```")
        } else {
            Outcome(true, "screen (x%,y% label):\n\n```\n" + layout(phone.screen()) + "\n```")
        }
        Mission.Kind.NOTE -> Outcome(true, step.arg.ifBlank { "(note)" })
        Mission.Kind.URL -> {
            val ok = phone.openUrl(step.arg)
            io.pause(SETTLE_MS * 2)
            Outcome(ok, if (ok) "opened ${step.arg}" else "couldn't open the browser")
        }
        Mission.Kind.UNLINK -> Outcome(true, io.unlink(step.arg))
        Mission.Kind.CODEX -> Outcome(true, io.codex(step.arg == "on"))
        Mission.Kind.KEEP -> {
            val s = phone.screen()
            val found = s.elements.asSequence().flatMap { sequenceOf(it.label, it.value) }.mapNotNull { KEY.find(it)?.value }.firstOrNull()
            if (found == null) Outcome(false, "no API key in sight (show it on screen first)") else Outcome(true, io.keep(step.arg, found))
        }
        Mission.Kind.CRASHES -> {
            val c = io.crashes()
            Outcome(true, if (c.isBlank()) "no saved crashes" else "crash reports:\n\n```\n${c.take(MAX_CRASH)}\n```")
        }
        Mission.Kind.STATE -> {
            // Only the app's name, never what's on screen; not even that for a banking or payment app.
            val app = runCatching { phone.screen().app }.getOrElse { "unknown (${it.message ?: "Hands can't tell"})" }
                .let { if (PhoneAgent.Safety.moneyApp(it)) "a banking or payment app" else it.ifBlank { "nothing (locked, or the screen is off)" } }
            Outcome(true, "phone state:\n\n```\n" + hide(io.state(app)) + "\n```")
        }
        Mission.Kind.RELEASE -> Outcome(true, io.release())
        Mission.Kind.EXPECT -> {
            val app = phone.screen().app
            if (sameApp(app, step.arg)) Outcome(true, "$app is in front")
            else Outcome(false, "${app.ifBlank { "another app" }} is in front, not ${step.arg}: stopped here, so nothing lands in the wrong app")
        }
        Mission.Kind.CHECK -> {
            val found = find(phone.screen(), step.arg)
            if (found != null) Outcome(true, "\"${found.label.ifBlank { found.hint }.take(80)}\" is on screen")
            else Outcome(false, "\"${step.arg}\" isn't on screen")
        }
    }

    /**
     * Taps [label]. Not on screen: waits a moment, then (unless [canScroll] is off, for `try`/`if`) scrolls down to
     * look for it, until the list stops moving — one step instead of Claude's scroll-and-look rounds.
     */
    private suspend fun tap(label: String, long: Boolean, waitMs: Long, canScroll: Boolean, dragTo: String = ""): Outcome {
        val start = io.now()
        var el: PhoneAgent.Element? = null
        var scrolls = 0
        var last = ""
        while (!phone.stopped()) {
            val s = phone.screen()
            el = find(s, label)
            if (el != null) break
            val now = io.now()
            if (canScroll && scrolls < MAX_SCROLLS && now - start >= SCROLL_AFTER_MS) {
                val seen = screenText(s)
                if (scrolls > 0 && seen == last) {
                    scrolls = MAX_SCROLLS // the bottom: nothing moved
                } else {
                    last = seen
                    phone.scroll(true)
                    scrolls++
                    io.pause(SCROLL_SETTLE_MS)
                    continue
                }
            }
            if (now - start >= waitMs && (!canScroll || scrolls >= MAX_SCROLLS)) break
            io.pause(POLL_MS)
        }
        val e = el ?: return Outcome(false, "\"$label\" isn't on screen (waited ${waitMs / 1000} s" + (if (scrolls > 0) ", scrolled down $scrolls×" else "") + ")")
        if (never(e.label)) return Outcome(false, "\"${e.label}\" looks like money, a password or a code — I never press those", hardStop = true)
        if (dragTo.isNotBlank()) {
            val (x2, y2) = dragTo.split(",").map { it.toFloat() }
            val ok = phone.drag(e.x, e.y, x2, y2)
            io.pause(SETTLE_MS)
            return Outcome(ok, if (ok) "dragged \"${e.label}\" to ${pct(x2.toString())}, ${pct(y2.toString())}" else "this phone can't drag")
        }
        if (long) phone.longPress(e.x, e.y) else phone.tap(e.x, e.y)
        io.pause(SETTLE_MS)
        return Outcome(true, "${if (long) "pressed" else "tapped"} \"${e.label}\"" + if (scrolls > 0) " (after scrolling down $scrolls×)" else "")
    }

    private suspend fun type(text: String, into: String): Outcome {
        if (PhoneAgent.Safety.secret(text)) return Outcome(false, "that looks like a code or PIN — I never type those", hardStop = true)
        if (into.isNotBlank()) {
            val s = phone.screen()
            val box = findBox(s, into) ?: return Outcome(false, "no text box called \"$into\" on screen")
            if (box.password || never(box.label) || never(box.hint)) return Outcome(false, "\"$into\" is a password/PIN/code box — those are yours", hardStop = true)
            // "type … into" puts exactly this text in the box (web boxes kept what was there and added to it: the
            // YouTube handle became "TheFreeVersion-n5iTheFreeVersionTech", 25 Nov 2026).
            if (phone.setText(box.x, box.y, text)) {
                io.pause(SETTLE_MS)
                return Outcome(true, "put \"${text.take(60)}\" into \"$into\"")
            }
            phone.tap(box.x, box.y)
            io.pause(600)
        } else {
            val focused = phone.screen().elements.firstOrNull { it.editable && it.password }
            if (focused != null && phone.screen().elements.count { it.editable } == 1) return Outcome(false, "the only box is a password box — that's yours", hardStop = true)
        }
        val ok = phone.type(text)
        io.pause(SETTLE_MS)
        return Outcome(ok, if (ok) "typed \"${text.take(60)}\"" + (if (into.isNotBlank()) " into \"$into\"" else "") else "no text box took it (tap the box first)")
    }

    /** Screenshot + screen words into the report; whether a picture came. */
    private var noShot = ""

    private suspend fun look(n: Int, title: String): Boolean {
        val s = runCatching { phone.screen() }.getOrNull()
        // A secret key on screen: no picture (it would show it), and the words hide it.
        val secret = s?.elements?.any { KEY.containsMatchIn(it.label) || KEY.containsMatchIn(it.value) } == true
        val jpeg = if (secret) null else runCatching { phone.look() }.getOrNull()
        noShot = if (secret) "no picture while a key is on screen" else "Android gave no screenshot" + (phone.lookProblem()?.let { ": $it" } ?: "")
        looks += Look(looks.size + 1, n, title, jpeg, s?.let { layout(it) } ?: "(couldn't read the screen)")
        return jpeg != null
    }

    companion object {
        const val MAX_MS = 15 * 60_000L
        /** How long the banner is away before a `pick` tap (the picker must see an uncovered screen). */
        const val BANNER_GONE_MS = 700L
        private val QUIET = setOf(
            Mission.Kind.UNLINK, Mission.Kind.NOTE, Mission.Kind.CRASHES, Mission.Kind.DOWNLOAD, Mission.Kind.WAIT, Mission.Kind.CODEX,
            Mission.Kind.STATE, Mission.Kind.RELEASE,
        )

        /**
         * A command that doesn't need the screen: only quiet steps, or one that won't start at all (a step it doesn't
         * understand, a wait that's too long). It shows no banner, isn't held up by a locked phone or the other
         * assistant's turn, and its answer carries no screen listing (Rex, 20 Dec 2026: the screen only when needed).
         */
        fun screenFree(m: Mission): Boolean = m.skillOnly || m.problems.isNotEmpty() || m.steps.isEmpty() || m.steps.all { it.kind in QUIET }

        /** [app] (the name in front, or its package) is the one called [want]: "ChatGPT", "chatgpt", "Samsung Notes"… */
        fun sameApp(app: String, want: String): Boolean {
            val a = SkillMatch.norm(app)
            val w = SkillMatch.norm(want)
            if (a.isEmpty() || w.isEmpty()) return false
            return a == w || a.substringAfterLast('.') == w || (w.length >= 3 && SkillMatch.hasWords(a, w))
        }
        const val TAP_WAIT_MS = 8_000L
        /** A `try` or `if` tap: the label is probably there or not at all, so don't wait long. */
        const val TRY_WAIT_MS = 3_000L
        private val PROGRESS = Regex("""[▶🧹] \d+/\d+: |Claude's mission(?!s)""")
        const val POLL_MS = 500L
        const val SETTLE_MS = 700L
        /** Back/Home/Recents: Android's own quick animations (live line, 5 Dec 2026: each round waited 0.9 s). */
        const val KEY_SETTLE_MS = 500L
        /** A tap whose label isn't there: scroll to look for it after this long, at most [MAX_SCROLLS] times. */
        const val SCROLL_AFTER_MS = 1_500L
        const val MAX_SCROLLS = 6
        const val SCROLL_SETTLE_MS = 700L
        private const val MAX_CRASH = 6_000

        /** An API key like Ably's ("appId.keyId:secret"): never written into a report or answer. */
        val KEY = Regex("""[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}:[A-Za-z0-9_+/=-]{20,}""")
        fun hide(t: String) = KEY.replace(t, "[🔑 key hidden]")

        private fun dist(x1: Int, y1: Int, x2: Int, y2: Int) = kotlin.math.sqrt(((x1 - x2) * (x1 - x2) + (y1 - y2) * (y1 - y2)).toDouble())
        private fun pct(f: String) = "${((f.toFloatOrNull() ?: 0f) * 100).toInt()}%"

        fun never(label: String): Boolean = label.isNotBlank() && PhoneAgent.Safety.check(label, "") == PhoneAgent.Safety.Verdict.NEVER

        /** The screen's words, top to bottom: "[app] a · b · c". */
        fun screenText(s: PhoneAgent.Screen): String {
            val words = s.elements.sortedWith(compareBy({ it.y }, { it.x }))
                .map { e -> buildString {
                    append(hide(e.label.ifBlank { e.hint }.replace('\n', ' ').trim()))
                    if (e.editable) append(if (e.value.isNotBlank()) " [box: ${hide(e.value).take(40)}]" else " [box]")
                } }
                .filter { it.isNotBlank() }
                .distinct()
            return "[${s.app}] " + words.joinToString(" · ")
        }

        /**
         * The whole screen, one thing a line, top to bottom, with its spot as parts of the screen ("43,76" = 43%
         * across, 76% down — what `tapxy` takes): "[app]" then "43,76 Wi-Fi" / "50,12 Search [box: hello]" / "· " for
         * things that can't be tapped.
         */
        fun layout(s: PhoneAgent.Screen): String = buildString {
            append("[${s.app}]")
            for (e in s.elements.sortedWith(compareBy({ it.y }, { it.x }))) {
                val name = hide(e.label.ifBlank { e.hint }.replace('\n', ' ').trim())
                if (name.isBlank() && !e.editable) continue
                val x = if (s.width > 0) e.x * 100 / s.width else e.x
                val y = if (s.height > 0) e.y * 100 / s.height else e.y
                append('\n').append(x).append(',').append(y).append(if (e.tappable || e.editable) " " else " · ").append(name)
                if (e.editable) append(if (e.password) " [password box]" else if (e.value.isNotBlank()) " [box: ${hide(e.value).take(60)}]" else " [box]")
            }
        }

        /** The element called [label]: same words, then whole words inside a longer label, then any part of it. */
        fun find(s: PhoneAgent.Screen, label: String): PhoneAgent.Element? {
            val want = SkillMatch.norm(label)
            if (want.isEmpty()) return null
            // Never a text box: what was just typed into a search box would otherwise "be" the result (24 Nov 2026,
            // the first mission tapped the box holding "live translate" instead of a result).
            // Nor XARVIS's own progress lines ("▶ 3/12: tap Edit" on its screen or notification): every step's label
            // is in them, so "tap Edit" tapped the progress line instead of the Gallery's Edit (25 Nov 2026).
            val els = s.elements.filter { !it.editable && (it.label.isNotBlank() || it.hint.isNotBlank()) && !PROGRESS.containsMatchIn(it.label) }
            fun best(list: List<PhoneAgent.Element>) = list.sortedWith(compareBy({ !it.tappable }, { it.y }, { it.x })).firstOrNull()
            fun name(e: PhoneAgent.Element) = SkillMatch.norm(e.label.ifBlank { e.hint })
            best(els.filter { name(it) == want })?.let { return it }
            if (want.length >= 3) best(els.filter { SkillMatch.hasWords(name(it), want) && name(it).length <= want.length + 40 })?.let { return it }
            if (want.length >= 4) best(els.filter { name(it).contains(want) && name(it).length <= want.length + 40 })?.let { return it }
            return null
        }

        /** The text box for [label]: its own label/hint, else the nearest box under a label with those words. */
        fun findBox(s: PhoneAgent.Screen, label: String): PhoneAgent.Element? {
            val want = SkillMatch.norm(label)
            val boxes = s.elements.filter { it.editable }
            if (boxes.isEmpty()) return null
            boxes.firstOrNull { SkillMatch.norm(it.hint) == want || SkillMatch.norm(it.label) == want }?.let { return it }
            boxes.firstOrNull { val h = SkillMatch.norm(it.hint + " " + it.label); want.length >= 3 && SkillMatch.hasWords(h, want) }?.let { return it }
            val tag = find(PhoneAgent.Screen(s.app, s.elements.filter { !it.editable }, s.width, s.height), label) ?: return null
            return boxes.filter { it.y >= tag.y - 20 && it.y - tag.y < 400 }.minByOrNull { (it.y - tag.y) + kotlin.math.abs(it.x - tag.x) / 4 }
        }

        /** The report as Markdown; screenshots are referenced as shot-N.jpg next to it. */
        fun markdown(r: Report, id: String, phone: String, version: String, at: String): String = buildString {
            appendLine("# Mission $id: ${r.mission.title}")
            appendLine()
            appendLine("- Phone: $phone · XARVIS $version · $at")
            appendLine("- Result: ${if (r.finished) "✅" else "❌"} ${r.summary} (${r.seconds} s)")
            appendLine()
            appendLine("## Steps")
            r.lines.forEach { appendLine(it) }
            for (l in r.looks) {
                appendLine()
                appendLine("## Look ${l.n}: ${l.title} (after step ${l.afterStep})")
                if (l.jpeg != null) appendLine("![shot ${l.n}](shot-${l.n}.jpg)")
                appendLine()
                appendLine("Screen (x%,y% label):")
                appendLine()
                appendLine("```")
                appendLine(l.text)
                appendLine("```")
            }
        }
    }
}
