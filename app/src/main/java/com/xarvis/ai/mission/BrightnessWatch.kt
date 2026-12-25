package com.xarvis.ai.mission

import android.content.Context
import android.database.ContentObserver
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Notes when the phone's adaptive (automatic) brightness is switched on or off, and what was going on then
 * (26 Dec 2026, Rex: "check why g-tab screen auto brightness always start without changing"). It only reads; it never
 * changes the setting. Android doesn't say who changed it, so the app in front, the time since the screen came on and
 * since the phone started are kept as clues. The live line's `state` shows the last few.
 */
object BrightnessWatch {
    private const val KEEP = 12
    @Volatile private var watching = false
    @Volatile private var screenOnAt = 0L

    private fun mode(c: Context) =
        runCatching { Settings.System.getInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE) }.getOrDefault(-1)

    /** [front] names the app on the screen now, or null. */
    fun start(c: Context, front: () -> String?) {
        if (watching) return
        watching = true
        val app = c.applicationContext
        val prefs = app.getSharedPreferences("brightness_watch", Context.MODE_PRIVATE)
        fun look(startup: Boolean) {
            val now = mode(app)
            val before = prefs.getInt("mode", -1)
            if (now < 0 || now == before) return
            prefs.edit().putInt("mode", now).apply()
            if (before < 0) return
            val screen = when {
                app.getSystemService(PowerManager::class.java)?.isInteractive != true -> "screen off"
                screenOnAt > 0 -> "screen on for ${(SystemClock.elapsedRealtime() - screenOnAt) / 1000} s"
                else -> "screen on"
            }
            val how = if (startup) "changed while XARVIS wasn't running" else "in front: ${runCatching { front() }.getOrNull() ?: "unknown"}"
            val stamp = SimpleDateFormat("d MMM HH:mm:ss", Locale.US).format(Date())
            val line = "$stamp auto ${if (now == 1) "ON" else "off"} ($how, $screen, phone started ${SystemClock.elapsedRealtime() / 60_000} min ago)"
            prefs.edit().putString("log", (lines(app) + line).takeLast(KEEP).joinToString("\n")).apply()
        }
        runCatching {
            app.registerReceiver(object : android.content.BroadcastReceiver() {
                override fun onReceive(ctx: Context, i: android.content.Intent) { screenOnAt = SystemClock.elapsedRealtime() }
            }, android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON))
        }
        look(startup = true)
        // Asking the Hands app what's in front may take a moment: never on the main thread.
        val thread = HandlerThread("brightness-watch").apply { start() }
        runCatching {
            app.contentResolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS_MODE), false,
                object : ContentObserver(Handler(thread.looper)) {
                    override fun onChange(selfChange: Boolean) = look(startup = false)
                },
            )
        }
    }

    private fun lines(c: Context): List<String> =
        c.getSharedPreferences("brightness_watch", Context.MODE_PRIVATE).getString("log", "").orEmpty().lines().filter { it.isNotBlank() }

    /** "off now; 26 Dec 02:10:03 auto ON (in front: …)", for `state`. */
    fun report(c: Context): String {
        val now = when (mode(c)) { 1 -> "ON"; 0 -> "off"; else -> "unknown" }
        val log = lines(c)
        return "$now now" + if (log.isEmpty()) ", no change seen yet" else "; " + log.takeLast(4).joinToString("; ")
    }
}
