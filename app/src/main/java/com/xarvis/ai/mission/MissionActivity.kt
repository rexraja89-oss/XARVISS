package com.xarvis.ai.mission

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import com.xarvis.ai.XarvisApp
import com.xarvis.ai.code.XarvisCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** ☰ → 📱 My devices → 🛠 Claude's missions: connect the private bridge repo, switch missions on, see what ran. */
class MissionActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var dashboard: TextView
    private var refresh: Job? = null
    private lateinit var state: TextView
    private lateinit var history: TextView
    private lateinit var repoBox: EditText
    private lateinit var codexState: TextView
    private lateinit var codexRepoBox: EditText
    private lateinit var codexSwitch: Switch
    /** Set while [showCodex] moves the switch to match XARVIS (e.g. after Claude's `codex on`): not a tap. */
    private var syncing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        intent.getStringExtra(EXTRA_ASK)?.let { perm ->
            // A mission's `upload` step needs this; Android shows its own box (a mission or Rex taps Allow).
            if (android.os.Build.VERSION.SDK_INT >= 23) requestPermissions(arrayOf(perm), 7)
        }
        super.onCreate(savedInstanceState)
        val core = (application as XarvisApp).core
        val pad = dp(16)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        root.addView(text("Claude & Codex", 24f, bold = true))
        dashboard = text("", 16f, Color.WHITE).apply {
            setBackgroundColor(Color.rgb(19, 48, 63))
            setPadding(pad, pad, pad, pad)
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        root.addView(dashboard)
        root.addView(text("Claude's missions", 18f, bold = true).apply { setPadding(0, pad, 0, 0) })
        root.addView(
            text(
                "Claude (the AI that builds XARVIS) can send this phone a list of exact steps — open Settings, tap this, " +
                    "take a screenshot — through your own private GitHub repo. XARVIS does them with its Hands and writes " +
                    "a report back with screenshots, so you don't have to follow step-by-step guides.\n\n" +
                    "Your rules still hold: never your pattern, PIN, fingerprint or passwords, nothing with money or banking. " +
                    "The ✱ shows while it works and its STOP ends a mission.",
                14f, Color.DKGRAY,
            ).apply { setPadding(0, dp(6), 0, dp(12)) },
        )

        val hasKey = core.githubKey() != null
        root.addView(
            text(
                if (hasKey) "✓ GitHub key: the one XARVIS Code uses." else "⚠ No GitHub key yet. Open ☰ → XARVIS Code and connect GitHub first.",
                15f, if (hasKey) Color.rgb(0, 120, 60) else Color.rgb(190, 60, 0),
            ),
        )

        root.addView(text("Bridge repo (owner/name)", 15f, bold = true).apply { setPadding(0, dp(14), 0, 0) })
        repoBox = EditText(this).apply {
            setText(MissionBridge.repo(this@MissionActivity))
            hint = "empty = <your GitHub name>/${BridgeRepo.DEFAULT_NAME}"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
        }
        root.addView(repoBox)
        root.addView(button("💾 Save repo name") { saveRepo() })
        root.addView(button("➕ Create my private bridge repo") { createRepo() }.apply { isEnabled = hasKey })

        root.addView(Switch(this).apply {
            text = "Accept Claude's missions on this phone"
            textSize = 16f
            isChecked = MissionBridge.on(this@MissionActivity)
            setPadding(0, dp(16), 0, dp(8))
            setOnCheckedChangeListener { _, on ->
                saveRepo()
                MissionBridge.setOn(this@MissionActivity, on)
                if (on) checkNow()
            }
        })
        root.addView(button("🔄 Check for missions now") { checkNow() })
        root.addView(button("📲 Send missions to my other phones") {
            state.text = "Sending…"
            scope.launch {
                val core = (application as XarvisApp).core
                state.text = withContext(Dispatchers.IO) { runCatching { core.shareMissions() }.getOrElse { "⚠ ${it.message}" } }
            }
        })
        state = text("", 15f).apply { setTextIsSelectable(true); setPadding(0, dp(10), 0, dp(10)) }
        root.addView(state)

        // Codex's own bridge (Rex, 18 Dec 2026): its own key and private repo, its own switch.
        root.addView(text("🤖 Codex (ChatGPT)", 18f, bold = true).apply { setPadding(0, dp(18), 0, 0) })
        root.addView(
            text(
                "Codex can work this phone too, on its own bridge: its own private repo and its own key, separate from " +
                    "Claude's. Off: XARVIS doesn't listen for Codex at all, and Claude's line keeps working. On again: the " +
                    "same key works again. A new key stops the old one at once. Your rules for Codex are in its notes (CODEX.md).",
                14f, Color.DKGRAY,
            ).apply { setPadding(0, dp(6), 0, dp(8)) },
        )
        root.addView(text("Codex's repo (owner/name)", 15f, bold = true))
        codexRepoBox = EditText(this).apply {
            setText(CodexBridge.repo(this@MissionActivity))
            hint = "owner/${CodexBridge.DEFAULT_REPO_NAME}"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
        }
        root.addView(codexRepoBox)
        root.addView(button("💾 Save Codex's repo") { saveCodexRepo() })
        codexSwitch = Switch(this).apply {
            text = "Let Codex use this phone"
            textSize = 16f
            isChecked = CodexBridge.on(this@MissionActivity)
            setPadding(0, dp(12), 0, dp(8))
            setOnCheckedChangeListener { _, on ->
                if (syncing) return@setOnCheckedChangeListener
                CodexBridge.setOn(this@MissionActivity, on)
                saveCodexRepo()
                showCodex()
            }
        }
        root.addView(codexSwitch)
        root.addView(button("🔁 New Codex key (the old one stops working)") {
            CodexBridge.newKey(this@MissionActivity)
            showCodex()
        })
        codexState = text("", 15f).apply { setTextIsSelectable(true); setPadding(0, dp(10), 0, dp(10)) }
        root.addView(codexState)

        root.addView(text("Recent", 18f, bold = true))
        history = text("", 14f, Color.DKGRAY).apply { setTextIsSelectable(true) }
        root.addView(history)

        setContentView(ScrollView(this).apply { setBackgroundColor(Color.WHITE); addView(root) })
        scope.launch { MissionBridge.status.collectLatest { show() } }
        scope.launch { CodexBridge.status.collectLatest { showCodex() } }
        show()
        showCodex()
    }

    private fun show() {
        val on = MissionBridge.on(this)
        state.text = (if (on) "🟢 On — looking every 30 s. " else "⚪ Off. ") + MissionBridge.status.value
        history.text = MissionBridge.history(this).joinToString("\n").ifBlank { "Nothing yet." }
    }

    private fun showCodex() {
        val on = CodexBridge.on(this)
        if (::codexSwitch.isInitialized && codexSwitch.isChecked != on) {
            syncing = true
            codexSwitch.isChecked = on
            syncing = false
        }
        codexState.text = (if (on) "🟢 Codex may use this phone. " else "⚪ Codex is off on this phone. ") + CodexBridge.status.value
    }

    private fun saveCodexRepo() {
        val full = codexRepoBox.text.toString().trim()
        if (full.isBlank()) return
        if (Mission.split(full) == null) { codexState.text = "⚠ Write it as owner/name, e.g. owner/${CodexBridge.DEFAULT_REPO_NAME}"; return }
        if (full != CodexBridge.repo(this)) CodexBridge.setRepo(this, full)
        showCodex()
    }

    private fun saveRepo() {
        val full = repoBox.text.toString().trim()
        if (full.isBlank()) return
        if (Mission.split(full) == null) { state.text = "⚠ Write it as owner/name, e.g. rexraja89-oss/${BridgeRepo.DEFAULT_NAME}"; return }
        if (full != MissionBridge.repo(this)) MissionBridge.setRepo(this, full)
        show()
    }

    private fun createRepo() {
        val token = (application as XarvisApp).core.githubKey() ?: return
        state.text = "Creating your private repo…"
        scope.launch {
            val (msg, full) = withContext(Dispatchers.IO) {
                val who = XarvisCode.verify(token)
                if (!who.ok || who.data.isNullOrBlank()) return@withContext "⚠ ${who.message}" to null
                val made = XarvisCode.createRepo(token, BridgeRepo.DEFAULT_NAME, "XARVIS ⇄ Claude missions (private)", private = true)
                val full = "${who.data}/${BridgeRepo.DEFAULT_NAME}"
                when {
                    made.ok -> "✓ Created $full (private)." to full
                    made.message.contains("already exists", true) -> "✓ $full already exists; using it." to full
                    else -> "⚠ ${made.message}" to null
                }
            }
            if (full != null) { repoBox.setText(full); MissionBridge.setRepo(this@MissionActivity, full) }
            state.text = msg + if (full != null) "\nNow switch on \"Accept Claude's missions\" and tell Claude the repo name." else ""
        }
    }

    private fun checkNow() {
        state.text = "Checking…"
        MissionBridge.checkInBackground(this)
    }

    override fun onStart() {
        super.onStart()
        refresh = scope.launch {
            val phone = this@MissionActivity
            while (true) {
                val info = MissionBridge.dashboard(phone)
                val claude = info.line(MissionBridge.on(phone), MissionBridge.connected)
                val codex = info.line(CodexBridge.on(phone), CodexBridge.connected)
                val summary = "${info.heading}\nClaude  ·  $claude\nCodex  ·  $codex\nNetwork  ·  ${info.network}"
                if (dashboard.text.toString() != summary) dashboard.text = summary
                delay(1000)
            }
        }
    }

    override fun onStop() {
        refresh?.cancel()
        refresh = null
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply { text = label; isAllCaps = false; setOnClickListener { onClick() } }

    private fun text(s: String, size: Float, color: Int = Color.BLACK, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_ASK = "ask"
    }
}
