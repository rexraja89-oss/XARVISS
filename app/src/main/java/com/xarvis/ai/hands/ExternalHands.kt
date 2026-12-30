package com.xarvis.ai.hands

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The benco's hands for remote control: the separate XARVIS Hands app (its Accessibility service; the
 * benco build has none inside XARVIS — it refused such builds before). Commands go to it as broadcasts
 * ("com.xarvis.hands.action.REMOTE", signature-protected); answers (screen pictures, read text) come back
 * as broadcasts only same-key apps may send. Same interface as the S22's built-in Hands, so ScreenHost
 * works the same either way. No smooth video here: screen pictures, a few a second.
 */
class ExternalHands private constructor(private val context: Context) : HandsBridge.Hands {
    private val thread = HandlerThread("xarvis-hands-answers").apply { start() }
    private val handler = Handler(thread.looper)
    private val waiting = ConcurrentHashMap<Long, (Intent?) -> Unit>()
    private val ids = AtomicLong(1)
    @Volatile private var onStop: (() -> Unit)? = null

    private val answers = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.getBooleanExtra("stop", false)) {
                onStop?.invoke()
                return
            }
            waiting.remove(intent.getLongExtra("id", 0L))?.invoke(intent)
        }
    }

    init {
        // Answers arrive on our own thread, so XARVIS may wait for one on the main thread.
        ContextCompat.registerReceiver(context, answers, IntentFilter(RESULT_ACTION), PERMISSION, handler, ContextCompat.RECEIVER_EXPORTED)
    }

    private fun send(op: String, fill: Intent.() -> Unit = {}) {
        // In the foreground queue: Android holds the ordinary one back while it is busy, e.g. starting an app.
        context.sendBroadcast(Intent(ACTION).setPackage(HANDS_PKG).addFlags(Intent.FLAG_RECEIVER_FOREGROUND).putExtra("op", op).apply(fill))
    }

    /** Send [op] and wait (up to [timeoutMs]) for its answer. */
    private fun ask(op: String, timeoutMs: Long, fill: Intent.() -> Unit = {}): Intent? {
        val id = ids.getAndIncrement()
        val latch = CountDownLatch(1)
        var answer: Intent? = null
        waiting[id] = { answer = it; latch.countDown() }
        send(op) { putExtra("id", id); fill() }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        waiting.remove(id)
        return answer
    }

    override fun screenshot(onFrame: (Bitmap?) -> Unit) = screenshot(1000, onFrame)

    override fun screenshot(side: Int, onFrame: (Bitmap?) -> Unit) {
        val id = ids.getAndIncrement()
        waiting[id] = { answer -> onFrame(answer?.getByteArrayExtra("jpg")?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }) }
        handler.postDelayed({ waiting.remove(id)?.invoke(null) }, 5_000)
        send("shot") { putExtra("id", id); putExtra("max", side); putExtra("q", 85) }
    }

    override fun gesture(kind: String, x: Float, y: Float, x2: Float, y2: Float, ms: Long): Boolean {
        send("gesture") { putExtra("kind", kind); putExtra("x", x); putExtra("y", y); putExtra("x2", x2); putExtra("y2", y2); putExtra("ms", ms) }
        return true
    }

    /** The whole path: as a straight swipe (the default) a pattern drawn on the S22 could never be right here. */
    override fun stroke(points: List<Triple<Float, Float, Long>>): Boolean {
        send("stroke") {
            putExtra("pts", FloatArray(points.size * 2) { i -> points[i / 2].let { if (i % 2 == 0) it.first else it.second } })
            putExtra("ms", points.last().third.coerceIn(60L, 10_000L))
        }
        return true
    }

    override fun wake(ms: Long) = send("wake") { putExtra("ms", ms) }

    /** Hands apps before 27 Dec 2026 don't answer "tree": then not again for a minute. */
    @Volatile private var noTreeUntil = 0L

    private fun tree(w: Int, h: Int): LockPad.Node? {
        if (System.currentTimeMillis() < noTreeUntil) return null
        val answer = ask("tree", 2_000)
        if (answer == null) { noTreeUntil = System.currentTimeMillis() + 60_000L; return null }
        return answer.getStringExtra("text")?.takeIf { it.isNotEmpty() }?.let { runCatching { LockPad.tree(it, w, h) }.getOrNull() }
    }

    override fun lockPad(w: Int, h: Int): String? = tree(w, h)?.let { LockPad.find(it, w, h) }?.let { LockPad.toJson(it).toString() }

    override fun lockParts(w: Int, h: Int): String? = tree(w, h)?.let { LockPad.describe(it, w, h) }

    override fun globalAction(name: String): Boolean {
        send("key") { putExtra("name", name) }
        return true
    }

    override fun typeText(text: String, enter: Boolean): Boolean =
        ask("text", 3_000) { putExtra("text", text); putExtra("enter", enter) }?.getBooleanExtra("ok", false) ?: false

    override fun controlBanner(by: String?, onStop: () -> Unit) {
        this.onStop = if (by != null) onStop else null
        send("banner") { putExtra("by", by) }
    }

    override fun touchDown(x: Float, y: Float) = send("down") { putExtra("x", x); putExtra("y", y) }
    override fun touchMove(x: Float, y: Float) = send("move") { putExtra("x", x); putExtra("y", y) }
    override fun touchUp(x: Float, y: Float) = send("up") { putExtra("x", x); putExtra("y", y) }

    override fun screenText(): String = ask("read", 4_000)?.getStringExtra("text").orEmpty()

    override fun tapText(label: String): Boolean =
        ask("tap", 3_000) { putExtra("label", label) }?.getBooleanExtra("ok", false) ?: false

    override fun selectedText(): String? = ask("selected", 3_000)?.getStringExtra("text")

    /** Older Hands apps don't know "front": null, so the whole screen is asked for instead. */
    override fun frontPackage(): String? {
        if (version() < FRONT_SINCE) return null
        return ask("front", 3_000)?.getStringExtra("text").orEmpty()
    }

    private fun version(): Long = runCatching {
        androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(HANDS_PKG, 0))
    }.getOrDefault(0L)

    /** One question instead of many: each took 200 ms and more on the G-Tab while an app was starting (30 Dec 2026). */
    override fun awaitFront(packages: List<String>, ms: Long): String? {
        if (version() < AWAIT_SINCE) return null
        return ask("await", ms + 2_000) { putExtra("pkgs", packages.toTypedArray()); putExtra("ms", ms) }?.getStringExtra("text").orEmpty()
    }

    override fun screenElements(): String = screenElements(60)

    override fun screenElements(max: Int): String =
        ask("elements", 4_000) { putExtra("max", max) }?.getStringExtra("text") ?: """{"app":"","w":0,"h":0,"els":[]}"""

    /**
     * Hands apps before Dec 2026 don't know "field": after an unanswered try, don't ask again for 5 minutes (not for
     * good: the G-Tab's Hands app was updated while XARVIS kept running, and "type … into" kept appending).
     */
    @Volatile private var noFieldUntil = 0L

    override fun setField(x: Int, y: Int, text: String): Boolean {
        if (System.currentTimeMillis() < noFieldUntil) return false
        val answer = ask("field", 2_000) { putExtra("x", x); putExtra("y", y); putExtra("text", text) }
        if (answer == null) { noFieldUntil = System.currentTimeMillis() + 5 * 60_000L; return false }
        return answer.getBooleanExtra("ok", false)
    }

    override fun ask(question: String, onAnswer: (Boolean) -> Unit) {
        val id = ids.getAndIncrement()
        waiting[id] = { answer -> onAnswer(answer?.getBooleanExtra("yes", false) ?: false) }
        handler.postDelayed({ waiting.remove(id)?.invoke(null) }, 65_000)
        send("ask") { putExtra("id", id); putExtra("question", question) }
    }

    override fun openApp(packageName: String): Boolean =
        ask("open", 3_000) { putExtra("pkg", packageName) }?.getBooleanExtra("ok", false) ?: false

    // Calls go to the Hands app the usual way (WorkflowEngine.externalAppCall); not through here.
    /**
     * The Hands app can't open addresses, so until 26 Dec 2026 no link ever opened on the G-Tab. XARVIS opens them
     * itself; Android only allows that to the app in front, so XARVIS comes to the front first. Not on the main thread.
     */
    override fun openUrl(url: String): Boolean {
        if (!inFront()) {
            openApp(context.packageName)
            val until = System.currentTimeMillis() + 2_500
            while (!inFront() && System.currentTimeMillis() < until) Thread.sleep(100)
            Thread.sleep(200)
        }
        return Links.open(context, url)
    }

    private fun inFront(): Boolean {
        val me = android.app.ActivityManager.RunningAppProcessInfo().also { android.app.ActivityManager.getMyMemoryState(it) }
        return me.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    override fun startCallInApp(app: String, contact: String, video: Boolean) {}
    override fun cancelTask() {}

    companion object {
        private const val HANDS_PKG = "com.xarvis.hands"
        private const val FRONT_SINCE = 551L
        /** …and this one watches for an app by itself. */
        private const val AWAIT_SINCE = 556L
        private const val ACTION = "com.xarvis.hands.action.REMOTE"
        private const val RESULT_ACTION = "com.xarvis.ai.action.HANDS_RESULT"
        private const val PERMISSION = "com.xarvis.ai.permission.EYES"

        @Volatile private var instance: ExternalHands? = null

        /** The Hands app's hands, when it's installed and its Accessibility service is switched on; else null. */
        fun get(context: Context): ExternalHands? {
            val on = runCatching {
                context.packageManager.getPackageInfo(HANDS_PKG, 0)
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                    .orEmpty().contains("$HANDS_PKG/", ignoreCase = true)
            }.getOrDefault(false)
            if (!on) return null
            return instance ?: synchronized(this) {
                instance ?: ExternalHands(context.applicationContext).also { instance = it }
            }
        }
    }
}
