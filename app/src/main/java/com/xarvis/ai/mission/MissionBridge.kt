package com.xarvis.ai.mission

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.xarvis.ai.BuildConfig
import com.xarvis.ai.R
import com.xarvis.ai.XarvisApp
import com.xarvis.ai.agent.LocalPhone
import com.xarvis.ai.hands.HandsBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Claude's missions (Rex, 24 Nov 2026): Claude writes `missions/<id>.txt` into Rex's private bridge repo; XARVIS looks
 * every [POLL_MS], runs a new one with its Hands ([MissionRunner]) and writes `reports/<id>/report.md` (+ `shot-N.jpg`)
 * back. Off until Rex turns it on in ☰ → 📱 My devices → 🛠 Claude's missions. Uses the GitHub key XARVIS Code already has.
 */
object MissionBridge {
    private const val PREFS = "mission"
    private const val POLL_MS = 30_000L
    /**
     * While Claude is working with this phone (a mission in the last [BUSY_MS]): look every second (Rex, 4 Dec 2026:
     * "I want live performance"). The look asks GitHub "anything new since <etag>?"; an unchanged answer doesn't count
     * against the key's hourly limit.
     */
    private const val FAST_POLL_MS = 1_000L
    /** A mission's screen listings hold everything on screen (the brain's 60 left out the bottom of long pages). */
    private const val MAX_ELEMENTS = 300
    private const val BUSY_MS = 15 * 60_000L
    @Volatile private var lastMission = 0L
    private const val UNLOCK_WAIT_MS = 10 * 60_000L
    private const val CHANNEL = "xarvis_mission"
    private const val NOTE_ID = 7500

    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val running = Mutex()
    /** One assistant drives this phone at a time, Claude or Codex (Rex, 20 Dec 2026). */
    internal val drive = DriveLock()
    private val checking = Mutex()
    private var loop: Job? = null

    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal val connected: Boolean get() = ably?.connected == true || ntfy?.connected == true

    fun on(c: Context) = prefs(c).getBoolean("on", false)
    fun repo(c: Context) = prefs(c).getString("repo", "") ?: ""
    fun setRepo(c: Context, full: String) = prefs(c).edit().putString("repo", full.trim()).remove("etag").putBoolean("announced", false).apply()

    fun setOn(c: Context, value: Boolean) {
        prefs(c).edit().putBoolean("on", value).putBoolean("announced", false).apply()
        if (value) start(c) else { loop?.cancel(); loop = null; ntfy?.stop(); ably?.stop(); ably = null; _status.value = "Off" }
    }

    /** The last few lines of what happened (newest first). */
    fun history(c: Context): List<String> = runCatching {
        val a = JSONArray(prefs(c).getString("log", "[]"))
        (0 until a.length()).map { a.getString(it) }
    }.getOrDefault(emptyList())

    /** A line in the missions screen's "Recent" list (also for Codex's own bridge, [CodexBridge]). */
    internal fun note(c: Context, line: String) = log(c, line)

    /** The Ably key XARVIS keeps for the live line (`keep ably`, or handed over by the other phone); null before that. */
    internal fun ablyKey(c: Context): String? = prefs(c).getString("ablyKey", null)

    private fun log(c: Context, line: String) {
        val stamp = SimpleDateFormat("d MMM HH:mm", Locale.US).format(Date())
        val list = listOf("$stamp · $line") + history(c)
        prefs(c).edit().putString("log", JSONArray(list.take(20)).toString()).apply()
        _status.value = line
    }

    /** Starts the look-every-30-seconds loop (from XarvisCore at start-up, and when Rex switches it on). */
    fun start(context: Context, relay: com.xarvis.ai.net.Relay? = null) {
        val c = context.applicationContext
        if (relay != null) this.relay = relay
        CodexBridge.start(c) // Codex's own line, when Rex left it on (independent of Claude's switch)
        if (!on(c) || loop?.isActive == true) return
        lastMission = System.currentTimeMillis() // just switched on / restarted (e.g. after an update): Claude is likely waiting
        startLive(c)
        loop = scope.launch {
            while (on(c)) {
                runCatching { checkNow(c) }.onFailure { _status.value = "⚠ ${it.message}" }
                delay(if (System.currentTimeMillis() - lastMission < BUSY_MS) FAST_POLL_MS else POLL_MS)
            }
        }
    }

    /** "Check now" from the screen: runs in XARVIS's own scope, so leaving the screen doesn't cut a mission short. */
    fun checkInBackground(context: Context) {
        val c = context.applicationContext
        scope.launch { runCatching { checkNow(c) }.onFailure { _status.value = "⚠ ${it.message}" } }
    }

    /** Looks for new missions now and runs them (one look at a time); a short line about what happened. */
    suspend fun checkNow(context: Context): String = checking.withLock { look(context) }

    private suspend fun look(context: Context): String = withContext(Dispatchers.IO) {
        val c = context.applicationContext
        val core = (c as XarvisApp).core
        val token = core.githubKey() ?: return@withContext "No GitHub key yet: connect GitHub in ☰ → XARVIS Code first.".also { _status.value = it }
        // No repo typed (the grey example looked filled in, 24 Nov 2026): use <your GitHub name>/xarvis-bridge.
        if (repo(c).isBlank()) {
            com.xarvis.ai.code.XarvisCode.verify(token).data?.takeIf { it.isNotBlank() }?.let { setRepo(c, "$it/${BridgeRepo.DEFAULT_NAME}") }
        }
        val (owner, name) = Mission.split(repo(c)) ?: return@withContext "Set the bridge repo first (owner/name).".also { _status.value = it }
        val gh = BridgeRepo(token, owner, name)
        announce(c, gh)
        liveGh = gh
        runCatching { shareLive(c, gh) }
        runCatching { shareAblyOnce(c) }
        runCatching { shareBrainKeysOnce(c) }
        val listed = gh.list("missions", prefs(c).getString("etag", null))
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        if (listed == null) return@withContext "Checked $stamp: nothing new.".also { _status.value = it }
        val (files, etag) = listed
        val done = prefs(c).getStringSet("done", emptySet()) ?: emptySet()
        var ran = 0
        for (file in files.sorted()) {
            val id = Mission.missionId(file) ?: continue
            if (id in done) continue
            val mission = Mission.parse(gh.text("missions/$file"))
            if (!forThisPhone(mission.phone)) continue
            markDone(c, id)
            if (gh.exists("reports/$id/report.md")) continue // answered before (e.g. XARVIS was reinstalled)
            running.withLock { runOne(c, gh, id, mission) }
            ran++
        }
        prefs(c).edit().putString("etag", etag).apply()
        (if (ran == 0) "Checked $stamp: nothing new." else "Checked $stamp: ran $ran mission${if (ran > 1) "s" else ""}.").also { _status.value = it }
    }

    private fun markDone(c: Context, id: String) {
        val done = (prefs(c).getStringSet("done", emptySet()) ?: emptySet()).toMutableSet()
        done += id
        prefs(c).edit().putStringSet("done", done.toList().takeLast(300).toSet()).apply()
    }

    /** No PHONE line = the S22 (the phone with Hands built in); otherwise the phone named. */
    private fun forThisPhone(phone: String): Boolean {
        val p = phone.lowercase().trim()
        if (p.isEmpty()) return HandsBridge.builtIn
        val full = HandsBridge.builtIn
        return when {
            Regex("""s22|galaxy|ultra|samsung""").containsMatchIn(p) -> full
            Regex("""benco|v91|g-?tab|\btab\b""").containsMatchIn(p) -> !full
            p == "any" || p == "both" -> true
            else -> android.os.Build.MODEL.lowercase().contains(p)
        }
    }

    internal fun phoneName(c: Context): String =
        Settings.Global.getString(c.contentResolver, "device_name")?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL

    /** Once per switch-on or version: status/<phone>.md says the bridge is alive, so Claude can see it before sending. */
    private fun announce(c: Context, gh: BridgeRepo) {
        val key = "announced"
        // Built-in Hands (S22) or the separate Hands app (G-Tab); the status said "OFF" on the G-Tab, and on both
        // phones right after a start, before Accessibility had connected — so it's rewritten when this changes.
        val handsOn = HandsBridge.service != null || runCatching { com.xarvis.ai.hands.ExternalHands.get(c) }.getOrNull() != null
        if (prefs(c).getBoolean(key, false) && prefs(c).getString("announcedVersion", "") == BuildConfig.VERSION_NAME &&
            prefs(c).getBoolean("announcedHands", false) == handsOn) return
        gh.checkRepo()?.let { throw IllegalStateException(it) }
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val hands = when {
            HandsBridge.service != null -> "on (built in)"
            handsOn -> "on (XARVIS Hands app)"
            else -> "OFF (missions will fail until it's on)"
        }
        gh.put(
            "status/${BuildConfig.FLAVOR}.md",
            "# ${phoneName(c)}\n\n- XARVIS ${BuildConfig.VERSION_NAME} (${BuildConfig.FLAVOR} build)\n- Missions on since $now, checked every ${POLL_MS / 1000} s (every ${FAST_POLL_MS / 1000} s for ${BUSY_MS / 60_000} min after a mission)\n- XARVIS Hands: $hands\n".toByteArray(),
            "XARVIS on ${phoneName(c)}: missions on",
        )
        prefs(c).edit().putBoolean(key, true).putString("announcedVersion", BuildConfig.VERSION_NAME).putBoolean("announcedHands", handsOn).apply()
        log(c, "Bridge connected to ${gh.owner}/${gh.repo}")
    }

    private suspend fun runOne(c: Context, gh: BridgeRepo, id: String, mission: Mission) {
        val at = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val phone = phoneName(c)
        log(c, "▶ Mission $id: ${mission.title}")
        notify(c, "🛠 Claude's mission: ${mission.title}", "Running ${mission.steps.size} steps. The ✱ banner's STOP ends it.")
        lastMission = System.currentTimeMillis()
        val runningSha = runCatching { gh.put("reports/$id/report.md", "# Mission $id: ${mission.title}\n\n⏳ Running on $phone since $at…\n".toByteArray(), "Mission $id: started", fresh = true) }.getOrNull()

        // A mission is Claude driving too: it doesn't run over Codex's turn (20 Dec 2026). One that doesn't need the
        // screen (state, note, crashes…) needs neither Hands nor an unlocked phone, and doesn't wake the screen.
        val screenFree = MissionRunner.screenFree(mission)
        val report = (if (screenFree) null else (prepare(c) ?: drive.take("Claude", System.currentTimeMillis())))?.let { why ->
            MissionRunner.Report(mission, false, why, listOf("⏸ $why"), emptyList(), 0)
        } ?: run {
            val wake = if (screenFree) null else wakeScreen(c)
            val base = io(c, gh, id) { line -> notify(c, "🛠 Claude's mission: ${mission.title}", line) }
            val io = object : MissionRunner.Io by base {
                override suspend fun state(app: String) = stateText(c, "Claude", id, app)
                override suspend fun release() = if (drive.release("Claude")) "the phone is free: the other assistant may drive it now" else "Claude wasn't holding the phone"
            }
            try {
                MissionRunner(LocalPhone(c, phone, MAX_ELEMENTS), io).run(mission)
            } finally {
                runCatching { wake?.release() }
                if (!screenFree) drive.keep("Claude", System.currentTimeMillis())
            }
        }

        for (l in report.looks) {
            l.jpeg?.let { runCatching { gh.put("reports/$id/shot-${l.n}.jpg", it, "Mission $id: screenshot ${l.n}", fresh = true) } }
        }
        gh.put("reports/$id/report.md", MissionRunner.markdown(report, id, phone, BuildConfig.VERSION_NAME, at).toByteArray(), "Mission $id: ${if (report.finished) "done" else "stopped"}", sha = runningSha)
        lastMission = System.currentTimeMillis()
        val line = "${if (report.finished) "🏁" else "⏹"} Mission $id: ${report.summary}"
        log(c, line)
        notify(c, "🛠 Claude's mission: ${mission.title}", "${report.summary}. The report is on GitHub for Claude.", done = true)
    }

    private fun io(c: Context, gh: BridgeRepo?, id: String, onProgress: (String) -> Unit) = object : MissionRunner.Io {
        override suspend fun pause(ms: Long) = delay(ms)
        override fun now() = System.currentTimeMillis()
        override fun progress(line: String) {
            _status.value = line
            onProgress(line)
        }
        override suspend fun crashes() = CrashLog.read(c)
        override suspend fun learn(mission: Mission): String = learnSkill(c, mission, "Claude")
        override suspend fun unlink(name: String): String = (c as XarvisApp).core.unlinkPeer(name)
        override suspend fun keep(name: String, value: String): String {
            if (name != "ably") throw IllegalStateException("I only keep the Ably key")
            prefs(c).edit().putString("ablyKey", value).apply()
            startAbly(c)
            CodexBridge.ablyChanged(c)
            gh?.let { g -> runCatching { shareLive(c, g) } }
            return "kept the Ably key inside XARVIS (not shown here); the live line now uses Ably too"
        }
        override suspend fun download(path: String): String =
            withContext(Dispatchers.IO) { saveFromRepo(c, gh ?: throw IllegalStateException("no bridge repo"), path) }
        override suspend fun upload(what: String, nth: Int): String =
            withContext(Dispatchers.IO) { MediaUpload.upload(c, gh ?: throw IllegalStateException("no bridge repo"), id, what, nth) }
        // Rex's Codex switch without touching the screen he may be using (only when he asks Claude to).
        override suspend fun codex(on: Boolean): String {
            CodexBridge.setOn(c, on)
            return if (on) "Codex may use this phone now (its own key, written to ${CodexBridge.repo(c)})"
            else "Codex switched off on this phone: it can't reach it until the switch is on again"
        }
    }

    // ---- the live line (LiveLine) ----

    private val guard = LiveLine.Guard()
    @Volatile private var liveGh: BridgeRepo? = null
    @Volatile private var pausedUntil = 0L
    private var liveLock: PowerManager.WakeLock? = null

    private fun liveKey(c: Context): ByteArray {
        prefs(c).getString("liveKey", null)?.let { return android.util.Base64.decode(it, android.util.Base64.NO_WRAP) }
        val k = LiveLine.newKey()
        prefs(c).edit().putString("liveKey", android.util.Base64.encodeToString(k, android.util.Base64.NO_WRAP)).apply()
        return k
    }

    /** XARVIS's relay, given by XarvisCore as it starts (never ask XarvisApp.core for it from start-up). */
    @Volatile private var relay: com.xarvis.ai.net.Relay? = null

    private fun relay(c: Context): com.xarvis.ai.net.Relay = relay ?: (c as XarvisApp).core.relay.also { relay = it }

    @Volatile private var ntfy: LiveNtfy? = null

    private fun topic(c: Context, name: String): String =
        prefs(c).getString(name, null) ?: LiveNtfy.newTopic().also { prefs(c).edit().putString(name, it).apply() }

    private fun startLive(c: Context) {
        // Road 1: the relay (phones and computers that can reach EMQX's ports).
        relay?.let { r ->
            r.onLive = { sealed -> scope.launch { runCatching { live(c, sealed) { out -> r.publishRaw(r.liveOut, out) } } } }
        }
        // Road 2: ntfy.sh on 443 (Claude in Anthropic's cloud, which can't reach EMQX's ports).
        val n = ntfy ?: LiveNtfy(topic(c, "ntfyIn"), topic(c, "ntfyOut")) { sealed -> live(c, sealed) { out -> ntfy?.answer(out) } }
            .also { ntfy = it }
        n.start(scope) { on(c) }
        startAbly(c)
    }

    @Volatile private var ably: LiveAbly? = null

    /** The Ably key from the other phone (XarvisCore "ably_cfg"): keep it and start that road. */
    fun takeAblyKey(context: Context, key: String) {
        val c = context.applicationContext
        prefs(c).edit().putString("ablyKey", key).putBoolean("ablyShared", true).remove("liveHash").apply()
        ably?.stop(); ably = null
        if (on(c)) startAbly(c)
        CodexBridge.ablyChanged(c)
    }

    /** Whenever this phone has a new set of brain keys: hand them to the linked phones (they fill in what they lack). */
    private suspend fun shareBrainKeysOnce(c: Context) {
        val core = (c as XarvisApp).core
        val names = core.brainKeyNames().joinToString(",")
        if (names.isEmpty() || prefs(c).getString("brainShared", "") == names) return
        val now = System.currentTimeMillis()
        if (now - prefs(c).getLong("brainTry", 0) < 10 * 60_000L) return
        prefs(c).edit().putLong("brainTry", now).apply()
        if (core.shareBrainKeys()) prefs(c).edit().putString("brainShared", names).apply()
    }

    /** Once: this phone's Ably key goes to the linked phones too (so Claude reaches both through Ably). */
    private suspend fun shareAblyOnce(c: Context) {
        val key = prefs(c).getString("ablyKey", null) ?: return
        if (prefs(c).getBoolean("ablyShared", false)) return
        val now = System.currentTimeMillis()
        if (now - prefs(c).getLong("ablyTry", 0) < 10 * 60_000L) return // an offline phone mustn't slow every check
        prefs(c).edit().putLong("ablyTry", now).apply()
        if ((c as XarvisApp).core.shareAbly(key)) prefs(c).edit().putBoolean("ablyShared", true).apply()
    }

    /** Road 3: Ably on 443, once its key is kept (`keep ably`). */
    private fun startAbly(c: Context) {
        val key = prefs(c).getString("ablyKey", null) ?: return
        if (ably != null) return
        val a = LiveAbly(key, "live-" + topic(c, "ntfyIn"), "live-" + topic(c, "ntfyOut")) { sealed -> live(c, sealed) { out -> ably?.answer(out) } }
        ably = a
        a.start(scope) { on(c) }
    }

    /** `live/<build>.json` in the private bridge repo: how Claude reaches this phone live. Rewritten when it changes. */
    private fun shareLive(c: Context, gh: BridgeRepo) {
        val o = org.json.JSONObject()
            .put("phone", phoneName(c)).put("build", BuildConfig.FLAVOR).put("version", BuildConfig.VERSION_NAME)
            .put("key", android.util.Base64.encodeToString(liveKey(c), android.util.Base64.NO_WRAP))
            .put("ntfy", org.json.JSONObject().put("base", LiveNtfy.BASE).put("in", topic(c, "ntfyIn")).put("out", topic(c, "ntfyOut")))
        prefs(c).getString("ablyKey", null)?.let { k ->
            o.put("ably", org.json.JSONObject().put("key", k).put("in", "live-" + topic(c, "ntfyIn")).put("out", "live-" + topic(c, "ntfyOut")))
        }
        val relay = relay(c)
        relay.login()?.let { login ->
            o.put("host", login.host).put("port", login.port).put("user", login.user).put("pass", login.pass)
                .put("in", relay.liveIn).put("out", relay.liveOut)
        }
        val text = o.toString(1)
        val hash = text.hashCode().toString()
        if (prefs(c).getString("liveHash", "") == hash) return
        gh.put("live/${BuildConfig.FLAVOR}.json", text.toByteArray(), "XARVIS on ${phoneName(c)}: live line")
        prefs(c).edit().putString("liveHash", hash).apply()
        liveGh = gh
    }

    /** One live command on Claude's line: run its steps now and answer with the outcome and the screen after. */
    private suspend fun live(c: Context, sealed: ByteArray, reply: (ByteArray) -> Unit) {
        if (!on(c)) return
        runLive(
            c, sealed, liveKey(c), guard, who = "Claude", banner = "XARVIS", statusPrefix = "⚡ Live: ",
            lineRepo = { liveGh ?: bridgeRepo(c) }, lineIo = { gh, id -> io(c, gh, id) {} },
            busy = { lastMission = System.currentTimeMillis() }, reply = reply,
        )
    }

    /**
     * One live command sealed with [key]: run its steps now and answer with the outcome and the screen after, sealed
     * with the same key. Claude's line and Codex's own ([CodexBridge], 18 Dec 2026) both come here and take turns
     * ([running]); [banner] is the name on the red banner, [lineRepo] the line's own private repo (downloads, uploads).
     * [who] ("Claude" / "Codex") takes the phone for its line while its screen commands run ([drive], 20 Dec 2026);
     * a command that doesn't need the screen ([MissionRunner.screenFree]) never waits for that, runs even while the
     * phone is locked, and its answer carries no screen listing, nor does one that asked for none ([LiveLine.Command]).
     * Null when the command wasn't for this key, or was a copy or too old ([LiveLine.Guard]); else its summary.
     */
    internal suspend fun runLive(
        c: Context,
        sealed: ByteArray,
        key: ByteArray,
        guard: LiveLine.Guard,
        who: String,
        banner: String,
        statusPrefix: String,
        lineRepo: () -> BridgeRepo?,
        lineIo: (BridgeRepo?, String) -> MissionRunner.Io,
        busy: () -> Unit,
        reply: (ByteArray) -> Unit,
    ): String? {
        val cmd = LiveLine.open(key, sealed)?.let { guard.accept(it, System.currentTimeMillis()) } ?: return null
        val started = System.currentTimeMillis()
        busy()
        val answer = org.json.JSONObject().put("id", cmd.id).put("v", BuildConfig.VERSION_NAME)
        try {
            running.withLock {
                val mission = Mission.parse(cmd.steps)
                val screenFree = MissionRunner.screenFree(mission)
                val why = liveReady(c, screenFree) ?: if (screenFree) null else drive.take(who, System.currentTimeMillis())
                if (why != null) {
                    answer.put("ok", false).put("summary", why)
                } else {
                    if (!screenFree) keepAwake(c)
                    val gh = lineRepo()
                    val phone = LocalPhone(c, phoneName(c), MAX_ELEMENTS, banner)
                    val base = lineIo(gh, "live-${cmd.id}")
                    val io = object : MissionRunner.Io by base {
                        override suspend fun state(app: String) = stateText(c, who, cmd.id, app)
                        override suspend fun release() =
                            if (drive.release(who)) "the phone is free: the other assistant may drive it now"
                            else "$who wasn't holding the phone (nothing to give back)"
                    }
                    val report = MissionRunner(phone, io).run(mission)
                    if (phone.stopped()) {
                        pausedUntil = System.currentTimeMillis() + PAUSE_AFTER_STOP_MS
                        drive.clear()
                    } else if (!screenFree) {
                        drive.keep(who, System.currentTimeMillis())
                    }
                    answer.put("ok", report.finished).put("summary", report.summary)
                        .put("lines", org.json.JSONArray(report.lines))
                    if (cmd.shots) {
                        val shots = org.json.JSONArray()
                        report.looks.forEach { l -> l.jpeg?.let { shots.put(android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)) } }
                        if (shots.length() > 0) answer.put("shots", shots)
                    }
                    if (cmd.screen && !screenFree) {
                        answer.put("screen", runCatching { MissionRunner.layout(phone.screen()) }.getOrDefault("(couldn't read the screen)"))
                    }
                    _status.value = statusPrefix + report.summary
                }
            }
        } catch (e: Exception) {
            answer.put("ok", false).put("summary", "⚠ ${e.message ?: e.javaClass.simpleName}")
        }
        answer.put("ms", System.currentTimeMillis() - started)
        var out = answer.toString()
        if (out.length > LIVE_MAX_CHARS) { answer.remove("shots"); answer.put("note", "screenshots left out: too big for the relay"); out = answer.toString() }
        withContext(Dispatchers.IO) { reply(LiveLine.seal(key, out)) }
        busy()
        return answer.optString("summary")
    }

    /** Keeps a mission as one of Rex's skills, so XARVIS can do it without whoever wrote it (25 Dec 2026). */
    internal fun learnSkill(c: Context, mission: Mission, by: String): String {
        if (!com.xarvis.ai.hands.HandsBridge.builtIn) throw IllegalStateException("skills live on the S22 (send it there)")
        val made = com.xarvis.ai.task.SkillScript.from(mission, by, System.currentTimeMillis())
        val skill = made.skill ?: throw IllegalStateException(made.problems.joinToString("; "))
        val book = com.xarvis.ai.task.TaskManager.skills(c)
        if (book.exact(skill.name)?.by == "") throw IllegalStateException("Rex taught a skill called \"${skill.name}\" himself; choose another name")
        book.save(skill)
        return "XARVIS knows \"${skill.name}\" now (${skill.steps.size} steps): \"do my ${skill.name}" +
            (if (skill.variables.isNotEmpty()) ": " + skill.variables.joinToString(" | ") { "<$it>" } else "") + "\""
    }

    private fun bridgeRepo(c: Context): BridgeRepo? {
        val token = (c as XarvisApp).core.githubKey() ?: return null
        val (owner, name) = Mission.split(repo(c)) ?: return null
        return BridgeRepo(token, owner, name).also { liveGh = it }
    }

    /**
     * Null when a live command can run now; else why not (answered at once — Claude doesn't wait 10 minutes). Rex's
     * STOP holds every command; one that doesn't need the screen ([screenFree]) runs whatever else is going on.
     */
    private fun liveReady(c: Context, screenFree: Boolean): String? {
        if (System.currentTimeMillis() < pausedUntil) return "Rex pressed STOP a moment ago: the live line is paused for a few minutes"
        if (screenFree) return null
        if (HandsBridge.service == null && runCatching { com.xarvis.ai.hands.ExternalHands.get(c) }.getOrNull() == null) {
            return "XARVIS Hands is off on this phone"
        }
        if (com.xarvis.ai.task.TaskManager.busy()) return "XARVIS is busy with a task"
        if (c.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) {
            keepAwake(c)
            return "the phone is locked (I never enter the pattern)"
        }
        return null
    }

    /**
     * `state` (Rex, 20 Dec 2026: "a quiet status check that shows battery, heat and version, and nothing from your
     * screen"): which phone, its XARVIS, screen on/locked, the app in front (its name only), battery, heat, network,
     * Hands, and who is driving; a line per thing.
     */
    private fun stateText(c: Context, who: String, id: String, app: String): String {
        val now = System.currentTimeMillis()
        val power = c.getSystemService(PowerManager::class.java)
        val locked = c.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        val battery = c.getSystemService(android.os.BatteryManager::class.java)
        val pct = battery?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = battery?.isCharging == true
        val heat = if (android.os.Build.VERSION.SDK_INT >= 29 && power != null) {
            HEAT.getOrElse(power.currentThermalStatus) { "level ${power.currentThermalStatus}" }
        } else "not reported"
        val hands = when {
            HandsBridge.service != null -> "on (built in)"
            runCatching { com.xarvis.ai.hands.ExternalHands.get(c) }.getOrNull() != null -> "on (XARVIS Hands app)"
            else -> "OFF (screen steps fail until it's on)"
        }
        val paused = if (now < pausedUntil) " · Rex pressed STOP: lines paused for ${(pausedUntil - now) / 1000} s more" else ""
        return listOf(
            "phone: ${phoneName(c)} (${BuildConfig.FLAVOR} build) · XARVIS ${BuildConfig.VERSION_NAME}",
            "screen: ${if (power?.isInteractive == true) "on" else "off"}, ${if (locked) "locked" else "unlocked"} · in front: $app",
            if (locked) "lock screen: ${lockScreen(c)}" else "",
            "battery: ${if (pct >= 0) "$pct %" else "unknown"}${if (charging) ", charging" else ", not charging"} · heat: $heat",
            "network: ${network(c)}",
            "XARVIS Hands: $hands",
            "direct line: " + runCatching { (c as XarvisApp).core.deviceLink.directNote }.getOrDefault("unknown"),
            "brains: " + runCatching { (c as XarvisApp).core.brains.report() }.getOrDefault("unknown"),
            "answers without a brain: ${com.xarvis.ai.agent.Speed.report()}",
            "everyday check: ${com.xarvis.ai.agent.ExamRunner.line(c)}",
            "automatic brightness: ${BrightnessWatch.report(c)}",
            "driving: ${drive.who(now)}$paused",
            "asked by: $who (command $id)",
        ).filter { it.isNotEmpty() }.joinToString("\n")
    }

    /** Whether the pattern's dots can be read for Rex's other phone (never what he draws). */
    private fun lockScreen(c: Context): String = runCatching {
        val (w, h) = com.xarvis.ai.hands.ScreenVideo.realSize(c)
        (HandsBridge.service ?: com.xarvis.ai.hands.ExternalHands.get(c))?.lockParts(w, h)
    }.getOrNull() ?: "not read"

    /** "online over Wi-Fi" / "online over mobile data" / "offline", from Android's active network. */
    internal fun dashboard(c: Context): AssistantDashboard {
        val now = System.currentTimeMillis()
        return AssistantDashboard(
            drive.who(now), ((pausedUntil - now + 999) / 1000).coerceAtLeast(0L),
            c.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true,
            network(c),
        )
    }

    private fun network(c: Context): String = runCatching {
        val cm = c.getSystemService(android.net.ConnectivityManager::class.java) ?: return@runCatching "unknown"
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return@runCatching "offline"
        val via = when {
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile data"
            caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "a VPN"
            else -> "another network"
        }
        val checked = caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        "online over $via" + if (checked) "" else " (internet not confirmed)"
    }.getOrDefault("unknown")

    /** Android's thermal status names (PowerManager.THERMAL_STATUS_*), 0 to 6. */
    private val HEAT = listOf("none", "light", "moderate", "severe", "critical", "emergency", "shutdown")

    /** Keeps the screen on for a few minutes after each live command, so the next one finds it awake. */
    @Suppress("DEPRECATION")
    internal fun keepAwake(c: Context, ms: Long = LIVE_AWAKE_MS) {
        runCatching {
            val lock = liveLock ?: c.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "xarvis:live")
                .apply { setReferenceCounted(false) }
                .also { liveLock = it }
            lock.acquire(ms)
        }.onFailure {
            // The benco build may not (no WAKE_LOCK), so the G-Tab kept locking itself during work: its Hands app does it.
            runCatching { com.xarvis.ai.hands.ExternalHands.get(c)?.wake(ms) }
        }
    }

    private const val PAUSE_AFTER_STOP_MS = 5 * 60_000L
    private const val LIVE_AWAKE_MS = 3 * 60_000L
    /** EMQX takes at most 1 MB a message. */
    private const val LIVE_MAX_CHARS = 900_000

    /**
     * A file from the bridge repo onto the phone: pictures into the Gallery (Pictures/XARVIS/Missions, so a
     * "choose a picture" screen finds them), anything else into Downloads/XARVIS/Missions.
     */
    internal suspend fun saveFromRepo(c: Context, gh: BridgeRepo, path: String): String {
        val bytes = gh.bytes(path)
        val name = path.substringAfterLast('/')
        val ext = name.substringAfterLast('.', "").lowercase()
        val mime = when (ext) {
            "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "webp" -> "image/webp"; "gif" -> "image/gif"
            "mp4" -> "video/mp4"; "txt", "md" -> "text/plain"; "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
        if (mime.startsWith("image/") || mime.startsWith("video/")) {
            val folder = (if (mime.startsWith("image/")) android.os.Environment.DIRECTORY_PICTURES else android.os.Environment.DIRECTORY_MOVIES) + "/XARVIS/Missions"
            val values = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, mime)
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, folder)
                put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val collection = if (mime.startsWith("image/")) android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI else android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            val uri = c.contentResolver.insert(collection, values) ?: throw IllegalStateException("Android wouldn't make the file")
            c.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: throw IllegalStateException("couldn't write the file")
            c.contentResolver.update(uri, android.content.ContentValues().apply { put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            return "saved $name (${bytes.size / 1024} KB) to $folder"
        }
        val saved = com.xarvis.ai.files.FileStore(c).saveBytes(name, mime, bytes, subfolder = "Missions")
        return "saved ${saved.name} (${bytes.size / 1024} KB) to Downloads/XARVIS/Missions"
    }

    /** Null when the phone is ready; else why the mission can't run (Hands off, still locked after 10 min). */
    private suspend fun prepare(c: Context): String? {
        if (HandsBridge.service == null && runCatching { com.xarvis.ai.hands.ExternalHands.get(c) }.getOrNull() == null) {
            return "XARVIS Hands is off on this phone, so I can't tap anything. Switch it on in ☰ → XARVIS Hands."
        }
        // Wait for a busy XARVIS (a task or skill running) rather than fight it for the screen.
        var waited = 0L
        while (com.xarvis.ai.task.TaskManager.busy() && waited < UNLOCK_WAIT_MS) { delay(5_000); waited += 5_000 }
        if (com.xarvis.ai.task.TaskManager.busy()) return "XARVIS was busy with a task for 10 minutes; try the mission again later."
        val keyguard = c.getSystemService(KeyguardManager::class.java)
        if (keyguard?.isKeyguardLocked == true) {
            wakeScreen(c)?.let { w -> delay(1_500); runCatching { w.release() } }
            notify(c, "🔒 Unlock your phone for Claude's mission", "A mission is waiting. Unlock the phone and it starts by itself (I never enter your pattern).", high = true)
            val until = System.currentTimeMillis() + UNLOCK_WAIT_MS
            while (keyguard.isKeyguardLocked && System.currentTimeMillis() < until) delay(2_000)
            if (keyguard.isKeyguardLocked) return "The phone stayed locked for 10 minutes (I never enter the pattern)."
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen(c: Context): PowerManager.WakeLock? = runCatching {
        c.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "xarvis:mission")
            .apply { acquire(MissionRunner.MAX_MS + 60_000) }
    }.getOrNull() // the benco build has no WAKE_LOCK: its screen must already be on

    private fun notify(c: Context, title: String, text: String, done: Boolean = false, high: Boolean = false) {
        val nm = c.getSystemService(NotificationManager::class.java) ?: return
        val channel = if (high) "${CHANNEL}_ask" else CHANNEL
        nm.createNotificationChannel(
            NotificationChannel(channel, if (high) "Claude's missions: needs you" else "Claude's missions", if (high) NotificationManager.IMPORTANCE_HIGH else NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            c, NOTE_ID, Intent(c, MissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        runCatching {
            nm.notify(
                if (high) NOTE_ID + 1 else NOTE_ID,
                NotificationCompat.Builder(c, channel)
                    .setSmallIcon(R.drawable.ic_stat_xarvis)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(open)
                    .setOngoing(!done && !high)
                    .setAutoCancel(done || high)
                    .setPriority(if (high) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_LOW)
                    .build(),
            )
        }
    }
}
