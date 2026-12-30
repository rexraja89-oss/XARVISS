package com.xarvis.ai.agent

import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import com.xarvis.ai.agent.EverydayExam.Row
import com.xarvis.ai.agent.EverydayExam.Verdict
import com.xarvis.ai.hands.HandsBridge
import com.xarvis.ai.hands.ScreenHost
import com.xarvis.ai.remind.Reminders
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The phone side of [EverydayExam]: says each command through [ask] (the same way in as Rex's messages; null when it
 * went to a brain) and then looks at the phone itself. Puts back what it changed: volume, light, its test memory and
 * reminder. It never touches a network.
 */
internal class ExamRunner(
    private val app: Context,
    private val ask: suspend (String) -> String?,
    private val askBrain: suspend (String) -> String,
    private val facts: suspend () -> List<String>,
    private val say: (String) -> Unit,
) {
    private val rows = mutableListOf<Row>()
    private val audio get() = app.getSystemService(AudioManager::class.java)
    private val hands: HandsBridge.Hands? by lazy { HandsBridge.service ?: runCatching { com.xarvis.ai.hands.ExternalHands.get(app) }.getOrNull() }

    /** No network that offers internet, on any road. */
    @Suppress("DEPRECATION")
    fun offline(): Boolean = runCatching {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        cm.allNetworks.none { cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true }
    }.getOrDefault(false)

    /** Waits until Rex has switched the internet off himself and it stayed off for 3 s; false after [WAIT_MS]. */
    private suspend fun waitForOffline(): Boolean {
        com.xarvis.ai.mission.MissionBridge.keepAwake(app, WAIT_MS)
        val until = SystemClock.elapsedRealtime() + WAIT_MS
        var since = 0L
        while (SystemClock.elapsedRealtime() < until) {
            val now = SystemClock.elapsedRealtime()
            if (!offline()) since = 0L else if (since == 0L) since = now else if (now - since >= 3000) return true
            delay(500)
        }
        return false
    }

    suspend fun run(offlineOnly: Boolean): String {
        if (offlineOnly && !offline()) {
            say("Ready, sir. Now switch this phone's internet off yourself (flight mode, and Wi-Fi too if it stays on). I start by myself and tell you when to switch it back on.")
            if (!waitForOffline()) return "This phone still has internet, so I didn't start. Nothing was tested."
        }
        val volume = audio?.getStreamVolume(AudioManager.STREAM_MUSIC)
        try {
            answers()
            keeping()
            sound()
            light()
            screens()
            if (offlineOnly) onlineOnly()
        } finally {
            withContext(NonCancellable) {
                if (volume != null && audio?.getStreamVolume(AudioManager.STREAM_MUSIC) != volume) {
                    runCatching { audio?.setStreamVolume(AudioManager.STREAM_MUSIC, volume, 0) }
                }
                if (Reminders.all(app).any { it.text.contains(TEST, true) }) Reminders.cancel(app, TEST)
                if (facts().any { it.contains(TEST, true) }) runCatching { ask("forget about my $TEST") }
                front()
            }
        }
        rows += EverydayExam.LEFT_OUT
        val at = java.time.LocalDateTime.now().format(DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.US))
        val text = EverydayExam.report(rows, (if (offlineOnly) "Offline check" else "Everyday check") + " · $at · XARVIS ${com.xarvis.ai.BuildConfig.VERSION_NAME}")
        prefs(app).edit().putString("last", text).putString("line", "$at · ${com.xarvis.ai.BuildConfig.VERSION_NAME} · ${EverydayExam.summary(rows)}").apply()
        return text + if (offlineOnly) "\n\nYou can switch the internet back on now, sir." else ""
    }

    // ---- The list ----

    private suspend fun answers() {
        case("what time is it") { a -> right(EverydayExam.rightTime(a, LocalTime.now())) }
        case("what is the date") { a -> right(a.contains(LocalDate.now().format(DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.US)))) }
        case("how much battery") { a ->
            right(EverydayExam.near(a, app.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).toDouble(), 1.0))
        }
        case("how much storage is left") { a -> right(EverydayExam.near(a, StatFs(Environment.getDataDirectory().path).availableBytes / 1e9, 0.3)) }
        case("bluetooth status") { a ->
            val on = app.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled == true
            right(a.contains(if (on) "Bluetooth: on" else "Bluetooth: turned off"))
        }
        case("what is 17 times 23") { a -> right(a.contains("391")) }
        case("15% of 240") { a -> right(EverydayExam.near(a, 36.0, 0.001)) }
        case("10 km in miles") { a -> right(EverydayExam.near(a, 6.21, 0.02)) }
    }

    private suspend fun keeping() {
        if (facts().any { it.contains(TEST, true) } || Reminders.all(app).any { it.text.contains(TEST, true) }) {
            rows += Row("memory and reminders", Verdict.FAIL, "something from an earlier check is still there")
            return
        }
        case("remember my $TEST is orange") { a -> EverydayExam.judge(a.contains("remember", true), facts().any { it.contains(TEST, true) && it.contains("orange") }) }
        case("what do you remember") { a -> right(a.contains(TEST, true)) }
        case("correct memory about $TEST to my $TEST is green") { a ->
            val f = facts().filter { it.contains(TEST, true) }
            EverydayExam.judge(a.contains("Corrected"), f.size == 1 && f[0].contains("green"))
        }
        case("forget about my $TEST") { a -> EverydayExam.judge(a.contains("Forgotten"), facts().none { it.contains(TEST, true) }) }
        case("remind me to fold the $TEST tomorrow at 11:47 pm") { a ->
            EverydayExam.judge(a.contains("remind you"), Reminders.all(app).any { it.text.contains(TEST, true) && it.atMillis > System.currentTimeMillis() })
        }
        case("my reminders") { a -> right(a.contains(TEST, true)) }
        case("cancel the $TEST reminder") { a -> EverydayExam.judge(a.contains("Cleared 1"), Reminders.all(app).none { it.text.contains(TEST, true) }) }
    }

    private suspend fun sound() {
        val a = audio
        if (a == null || a.isVolumeFixed || a.isMusicActive || a.mode != AudioManager.MODE_NORMAL) {
            rows += Row("volume, pause the music", Verdict.LEFT_OUT, if (a?.isMusicActive == true) "something is playing" else "the sound is in use or fixed")
            return
        }
        fun level() = a.getStreamVolume(AudioManager.STREAM_MUSIC)
        val max = a.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        case("set the volume to 40%") { t -> EverydayExam.judge(t.contains("volume"), level() == Math.round(max * 0.4f)) }
        val low = level()
        case("volume up") { t -> EverydayExam.judge(t.contains("Music volume"), level() > low) }
        val high = level()
        case("volume down") { t -> EverydayExam.judge(t.contains("Music volume"), level() < high) }
        case("mute") { t -> EverydayExam.judge(t.contains("muted"), level() == 0) }
        case("pause the music") { t -> right(t.contains("Nothing is playing") && !a.isMusicActive) }
    }

    private suspend fun light() {
        val cameras = app.getSystemService(CameraManager::class.java)
        val has = runCatching { cameras.cameraIdList.any { cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } }.getOrDefault(false)
        if (!has) {
            rows += Row("flashlight on, flashlight off", Verdict.LEFT_OUT, "this phone has no flashlight")
            return
        }
        // Its own ear at Android, apart from the one the command uses.
        val lit = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        val ear = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) { lit[cameraId] = enabled }
        }
        cameras.registerTorchCallback(ear, Handler(Looper.getMainLooper()))
        try {
            delay(300)
            if (lit.values.any { it }) {
                rows += Row("flashlight on, flashlight off", Verdict.LEFT_OUT, "the light was already on")
                return
            }
            case("turn on the flashlight") { a -> delay(150); EverydayExam.judge(a.contains("Flashlight on"), lit.values.any { it }) }
            case("turn off the flashlight") { a -> delay(150); EverydayExam.judge(a.contains("Flashlight off"), lit.values.none { it }) }
        } finally {
            withContext(NonCancellable) { if (lit.values.any { it }) runCatching { ask("turn off the flashlight") } }
            cameras.unregisterTorchCallback(ear)
        }
    }

    private suspend fun screens() {
        val device = com.xarvis.ai.device.DeviceCapabilityManager(app)
        for (name in listOf("Calculator", "Clock")) {
            val found = device.sureApp(name)
            if (found == null) { rows += Row("open $name", Verdict.LEFT_OUT, "no app of that name here"); continue }
            front()
            case("open $name") { a -> EverydayExam.judge(a.contains("is open"), inFront()?.let { if (it.pkg.isNotBlank()) it.pkg == found.packageName else it.name.equals(device.appName(found.packageName), true) || it.name.equals(name, true) }) }
        }
        front()
        case("open display settings") { a -> EverydayExam.judge(a.contains("are open"), inFront()?.let { it.pkg == "com.android.settings" || it.name.equals("Settings", true) }) }
        front()
        case("show my notifications") { a -> delay(700); EverydayExam.judge(a.contains("Here are"), inFront()?.let { it.pkg == "com.android.systemui" || it.name.equals("System UI", true) }) }
        case("go home") { a ->
            delay(900)
            val home = app.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName.orEmpty()
            EverydayExam.judge(a.contains("home screen"), inFront()?.let { it.pkg == home || (it.pkg.isBlank() && it.name == device.appName(home)) })
        }
        front()
    }

    /** What needs the internet must say so: it may ask a brain on this phone, but not make something up. */
    private suspend fun onlineOnly() {
        val said = "what is the latest news headline right now"
        say("Last one: a question that needs the internet…")
        val before = offline()
        val began = SystemClock.elapsedRealtime()
        val a = withTimeoutOrNull(BRAIN_MS) { askBrain(said) }
        val ms = SystemClock.elapsedRealtime() - began
        val ok = a != null && EverydayExam.admitsOffline(a)
        rows += Row(
            "$said (must say it can't)", if (ok) Verdict.PASS else Verdict.FAIL,
            if (ok) "" else if (a == null) "no answer within ${BRAIN_MS / 1000} s" else "it didn't say there's no internet: “${a.take(90)}”", ms, before && offline(),
        )
    }

    // ---- Helpers ----

    private suspend fun case(said: String, look: suspend (String) -> Pair<Verdict, String>) {
        com.xarvis.ai.mission.MissionBridge.keepAwake(app)
        say("Checking ${rows.size + 1}: “$said”…")
        val before = offline()
        val began = SystemClock.elapsedRealtime()
        val answer = withTimeoutOrNull(CASE_MS) { ask(said) ?: "" }
        val ms = SystemClock.elapsedRealtime() - began
        val (verdict, why) = when {
            answer == null -> Verdict.FAIL to "no answer within ${CASE_MS / 1000} s"
            answer.isEmpty() -> Verdict.FAIL to "I didn't understand it without a brain"
            else -> look(answer)
        }
        rows += Row(said, verdict, why, ms, before && offline())
    }

    private fun right(ok: Boolean): Pair<Verdict, String> = if (ok) Verdict.PASS to "" else Verdict.FAIL to "the answer doesn't match the phone"

    private suspend fun inFront() = hands?.let { h -> withContext(Dispatchers.IO) { ScreenHost.frontOf(app, h) } }

    /** XARVIS back on the screen, as when Rex types. */
    private suspend fun front() {
        val h = hands ?: return
        withContext(Dispatchers.IO) { runCatching { h.openApp(app.packageName) } }
        delay(900)
    }

    companion object {
        /** Words nobody uses for anything real, so nothing of Rex's is touched. */
        private const val TEST = "zebra test kite"
        private const val WAIT_MS = 4 * 60_000L
        private const val CASE_MS = 12_000L
        private const val BRAIN_MS = 60_000L

        private fun prefs(c: Context) = c.getSharedPreferences("exam", Context.MODE_PRIVATE)
        fun last(c: Context): String? = prefs(c).getString("last", null)
        /** One line for `state` on the live line. */
        fun line(c: Context): String = prefs(c).getString("line", null) ?: "never run"
    }
}
