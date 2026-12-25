package com.xarvis.ai.mission

import android.content.Context
import com.xarvis.ai.BuildConfig
import com.xarvis.ai.XarvisApp
import com.xarvis.ai.hands.HandsBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Codex's own bridge (Rex, 18 Dec 2026: "just connect it in same way as you but on its own bridge (its own key)").
 * Rex asks either Claude or OpenAI's Codex to work his phones, his choice each time. Codex's line is built like
 * Claude's live line — [LiveLine] sealing, the [LiveAbly] and [LiveNtfy] roads, the same [MissionRunner] steps through
 * [MissionBridge.runLive] — but all it holds is its own: a random key, its own Ably channels and ntfy topics, and its
 * own private repo (`<owner>/xarvis-codex` unless Rex saves another), where this phone writes `live/<build>.json` (how
 * Codex reaches it) and `status/<build>.md`. Nothing of Claude's line (its key, the bridge repo, the relay login)
 * goes there.
 *
 * Rex's switch (☰ → 📱 My devices → 🛠 Claude's missions → "Let Codex use this phone"; off until he turns it on): off, XARVIS doesn't
 * listen for Codex at all and Claude's line carries on; on again, the same key works again (Rex: "use a month or few
 * month or off any time than use again anytime"). "New Codex key" makes a new key and channels, so the old ones stop
 * at once. XARVIS's locked rules hold on Codex's line, the same as on Claude's: [MissionRunner]'s checks (no
 * banking/payment apps, no money/password/code buttons, no password boxes, no typed codes, keys hidden) and the
 * "phone is locked" refusal. Codex's line ran without them from 18 Dec 2026 ("No locked rules in Xarvis for codex")
 * until Rex said, on 19 Dec: "you was right about locked rules inbuilt in xarvis for code's line. I want you to put it
 * back". Don't take them off again unless Rex asks. His other rules for Codex are in CODEX.md; his STOP on the banner
 * pauses it, and his switch turns it off.
 */
object CodexBridge {
    private const val PREFS = "codex"
    const val DEFAULT_REPO_NAME = "xarvis-codex"
    /** The name on the red "… is controlling this phone · STOP" banner while Codex drives. */
    const val BANNER = "Codex"

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status

    internal val connected: Boolean get() = ably?.connected == true || ntfy?.connected == true

    fun on(c: Context) = prefs(c).getBoolean("on", false)

    /** Codex's private repo (owner/name): the one Rex saved, else <owner of Claude's bridge repo>/xarvis-codex. */
    fun repo(c: Context): String {
        prefs(c).getString("repo", null)?.takeIf { it.isNotBlank() }?.let { return it }
        val owner = Mission.split(MissionBridge.repo(c))?.first ?: return ""
        return "$owner/$DEFAULT_REPO_NAME"
    }

    fun setRepo(c: Context, full: String) {
        val ctx = c.applicationContext
        prefs(ctx).edit().putString("repo", full.trim()).remove("hash").apply()
        gh = null
        if (on(ctx)) publishSoon(ctx)
    }

    fun setOn(c: Context, value: Boolean) {
        val ctx = c.applicationContext
        if (value != on(ctx)) {
            prefs(ctx).edit().putBoolean("on", value).remove("hash").apply()
            if (value) listen(ctx) else stopListening()
            MissionBridge.note(ctx, if (value) "🤖 Codex may use this phone now (its own key)" else "🤖 Codex switched off on this phone")
        }
        publishSoon(ctx)
    }

    /** A new key, new channels and topics: whatever Codex held before stops working at once. */
    fun newKey(c: Context) {
        val ctx = c.applicationContext
        prefs(ctx).edit().remove("key").remove("in").remove("out").remove("hash").apply()
        stopListening()
        if (on(ctx)) listen(ctx)
        MissionBridge.note(ctx, "🤖 New Codex key: the old one no longer works")
        publishSoon(ctx)
    }

    /** At XARVIS's start (from [MissionBridge.start]): listen again when Rex left Codex on, and tell Codex the version. */
    fun start(c: Context) {
        val ctx = c.applicationContext
        if (!on(ctx)) return
        listen(ctx)
        publishSoon(ctx)
    }

    /** XARVIS has a new Ably key for the live line: Codex's line moves to it too (unless Codex kept one of its own). */
    fun ablyChanged(c: Context) {
        val ctx = c.applicationContext
        if (prefs(ctx).getString("ablyKey", null) != null) return
        synchronized(this) { ably?.stop(); ably = null }
        if (on(ctx)) {
            listen(ctx)
            publishSoon(ctx)
        }
    }

    // ---- its key and its roads ----

    private fun key(c: Context): ByteArray {
        prefs(c).getString("key", null)?.let { return android.util.Base64.decode(it, android.util.Base64.NO_WRAP) }
        val k = LiveLine.newKey()
        prefs(c).edit().putString("key", android.util.Base64.encodeToString(k, android.util.Base64.NO_WRAP)).apply()
        return k
    }

    private fun topic(c: Context, name: String): String =
        prefs(c).getString(name, null) ?: LiveNtfy.newTopic().also { prefs(c).edit().putString(name, it).apply() }

    /** Codex's own Ably key when it kept one (`keep ably` on its line), else the one XARVIS has for the live line. */
    private fun ablyKey(c: Context): String? = prefs(c).getString("ablyKey", null) ?: MissionBridge.ablyKey(c)

    private val guard = LiveLine.Guard()
    @Volatile private var ntfy: LiveNtfy? = null
    @Volatile private var ably: LiveAbly? = null
    @Volatile private var gh: BridgeRepo? = null

    @Synchronized private fun listen(c: Context) {
        val n = ntfy ?: LiveNtfy(topic(c, "in"), topic(c, "out")) { sealed -> live(c, sealed) { out -> ntfy?.answer(out) } }
            .also { ntfy = it }
        n.start(MissionBridge.scope) { on(c) }
        if (ably != null) return
        val k = ablyKey(c) ?: return
        val a = LiveAbly(k, "codex-" + topic(c, "in"), "codex-" + topic(c, "out")) { sealed -> live(c, sealed) { out -> ably?.answer(out) } }
        ably = a
        a.start(MissionBridge.scope) { on(c) }
    }

    @Synchronized private fun stopListening() {
        ntfy?.stop(); ntfy = null
        ably?.stop(); ably = null
    }

    /** One command on Codex's line (only while Rex has it on): the same steps and checks as Claude's line. */
    private suspend fun live(c: Context, sealed: ByteArray, reply: (ByteArray) -> Unit) {
        if (!on(c)) return
        val summary = MissionBridge.runLive(
            c, sealed, key(c), guard, who = "Codex", banner = BANNER, statusPrefix = "🤖 Codex: ",
            lineRepo = { repoNow(c) }, lineIo = { g, id -> io(c, g, id) }, busy = {}, reply = reply,
        ) ?: return
        _status.value = "Last Codex command ${SimpleDateFormat("HH:mm", Locale.US).format(Date())}: $summary"
    }

    private fun repoNow(c: Context): BridgeRepo? {
        gh?.let { return it }
        val token = (c as XarvisApp).core.githubKey() ?: return null
        val (owner, name) = Mission.split(repo(c)) ?: return null
        return BridgeRepo(token, owner, name).also { gh = it }
    }

    /** What Codex's steps may use besides the screen, like Claude's line: files go to and from Codex's own repo. */
    private fun io(c: Context, g: BridgeRepo?, id: String) = object : MissionRunner.Io {
        override suspend fun pause(ms: Long) = delay(ms)
        override fun now() = System.currentTimeMillis()
        override fun progress(line: String) {
            _status.value = line
        }
        override suspend fun crashes() = CrashLog.read(c)
        override suspend fun learn(mission: Mission): String = MissionBridge.learnSkill(c, mission, "Codex")
        override suspend fun unlink(name: String): String = (c as XarvisApp).core.unlinkPeer(name)
        override suspend fun keep(name: String, value: String): String {
            if (name != "ably") throw IllegalStateException("I only keep the Ably key")
            prefs(c).edit().putString("ablyKey", value).remove("hash").apply()
            synchronized(this@CodexBridge) { ably?.stop(); ably = null }
            if (on(c)) listen(c)
            publishSoon(c)
            return "kept Codex's own Ably key inside XARVIS (not shown here); Codex's line uses it now"
        }
        override suspend fun download(path: String): String =
            withContext(Dispatchers.IO) { MissionBridge.saveFromRepo(c, g ?: throw IllegalStateException("no Codex repo yet"), path) }
        override suspend fun upload(what: String, nth: Int): String =
            withContext(Dispatchers.IO) { MediaUpload.upload(c, g ?: throw IllegalStateException("no Codex repo yet"), id, what, nth) }
    }

    // ---- telling Codex how to reach this phone ----

    private val publishing = Mutex()

    private fun publishSoon(c: Context) {
        MissionBridge.scope.launch {
            runCatching { publishing.withLock { publish(c) } }
                .onSuccess { _status.value = it }
                .onFailure { _status.value = "⚠ ${it.message ?: it.javaClass.simpleName}" }
        }
    }

    /**
     * `live/<build>.json` (Codex's key, channels and topics, and whether Rex has it on) and `status/<build>.md` in
     * Codex's own private repo, rewritten only when they change. A line saying how it went.
     */
    private fun publish(c: Context): String {
        val token = (c as XarvisApp).core.githubKey() ?: return "⚠ No GitHub key yet: connect GitHub in ☰ → XARVIS Code first."
        val full = repo(c)
        val (owner, name) = Mission.split(full) ?: return "⚠ Save Codex's repo first (owner/name)."
        val o = org.json.JSONObject()
            .put("phone", MissionBridge.phoneName(c)).put("build", BuildConfig.FLAVOR).put("version", BuildConfig.VERSION_NAME)
            .put("on", on(c))
            .put("key", android.util.Base64.encodeToString(key(c), android.util.Base64.NO_WRAP))
            .put("ntfy", org.json.JSONObject().put("base", LiveNtfy.BASE).put("in", topic(c, "in")).put("out", topic(c, "out")))
        ablyKey(c)?.let { k ->
            o.put("ably", org.json.JSONObject().put("key", k).put("in", "codex-" + topic(c, "in")).put("out", "codex-" + topic(c, "out")))
        }
        val text = o.toString(1)
        val hash = (full + text).hashCode().toString()
        val state = if (on(c)) "on" else "off"
        if (prefs(c).getString("hash", "") == hash) return "Codex's line is $state; its key is in $full."
        val g = BridgeRepo(token, owner, name)
        g.checkRepo()?.let { return "⚠ $it" }
        val phone = MissionBridge.phoneName(c)
        g.put("live/${BuildConfig.FLAVOR}.json", text.toByteArray(), "XARVIS on $phone: Codex's line ($state)")
        g.put("status/${BuildConfig.FLAVOR}.md", statusText(c).toByteArray(), "XARVIS on $phone: status")
        prefs(c).edit().putString("hash", hash).apply()
        gh = g
        return "Codex's line is $state; its key is in $full."
    }

    private fun statusText(c: Context): String {
        val at = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val hands = when {
            HandsBridge.service != null -> "on (built in)"
            runCatching { com.xarvis.ai.hands.ExternalHands.get(c) }.getOrNull() != null -> "on (XARVIS Hands app)"
            else -> "OFF (steps that use the screen fail until it's on)"
        }
        val line = if (on(c)) "ON" else "OFF (Rex's switch: ☰ → 📱 My devices → 🛠 Claude's missions → Let Codex use this phone)"
        return "# ${MissionBridge.phoneName(c)}\n\n- XARVIS ${BuildConfig.VERSION_NAME} (${BuildConfig.FLAVOR} build)\n" +
            "- Codex's line: $line (written $at)\n- XARVIS Hands: $hands\n"
    }
}
