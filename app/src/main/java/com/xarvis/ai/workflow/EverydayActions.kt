package com.xarvis.ai.workflow

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.view.KeyEvent
import com.xarvis.ai.hands.HandsBridge
import kotlinx.coroutines.delay
import java.util.Locale

/** The phone side of the everyday commands that need no brain (agent/EverydayCommands). Each one looks at its result. */
internal class EverydayActions(private val app: Context) {
    private val audio get() = app.getSystemService(AudioManager::class.java)

    fun storage(): StepResult {
        val s = StatFs(Environment.getDataDirectory().path)
        val free = s.availableBytes / 1e9
        val total = s.totalBytes / 1e9
        return StepResult(true, String.format(Locale.US, "Free space: %.1f GB of %.0f GB (%.0f%% used).", free, total, 100 - free * 100 / total))
    }

    /** The music and video volume; read back afterwards. */
    suspend fun volume(step: Step.Volume): StepResult {
        val a = audio ?: return StepResult(false, "This phone doesn't let me reach its volume.")
        if (a.isVolumeFixed) return StepResult(false, "This phone's volume can't be changed by an app.")
        val stream = AudioManager.STREAM_MUSIC
        val max = a.getStreamMaxVolume(stream)
        val before = a.getStreamVolume(stream)
        val wanted = when (step.how) {
            Step.Volume.How.SET -> Math.round(step.percent * max / 100f).coerceAtLeast(if (step.percent > 0) 1 else 0)
            Step.Volume.How.UP -> before + maxOf(1, max / 7)
            Step.Volume.How.DOWN -> before - maxOf(1, max / 7)
        }.coerceIn(0, max)
        runCatching { a.setStreamVolume(stream, wanted, AudioManager.FLAG_SHOW_UI) }
        delay(150)
        val now = a.getStreamVolume(stream)
        val shown = "${Math.round(now * 100f / max)}%"
        return when {
            now != wanted -> StepResult(false, "The phone kept the music volume at $shown.")
            now == before -> StepResult(true, "The music volume is already $shown.")
            now == 0 -> StepResult(true, "Music and videos are muted. Calls and alarms still ring.")
            else -> StepResult(true, "Music volume $shown.")
        }
    }

    /** Presses a media button, like the one on a headset, and looks whether sound started or stopped. */
    suspend fun music(key: Step.Music.Key): StepResult {
        val a = audio ?: return StepResult(false, "This phone doesn't let me reach its music.")
        val playing = a.isMusicActive
        if (key == Step.Music.Key.PAUSE && !playing) return StepResult(true, "Nothing is playing.")
        if (key == Step.Music.Key.PLAY && playing) return StepResult(true, "It's already playing.")
        if ((key == Step.Music.Key.NEXT || key == Step.Music.Key.PREVIOUS) && !playing) {
            return StepResult(false, "Nothing is playing, so there's no song to change. Start some music first.")
        }
        val code = when (key) {
            Step.Music.Key.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
            Step.Music.Key.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
            Step.Music.Key.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
            Step.Music.Key.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        }
        a.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        a.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        if (key == Step.Music.Key.NEXT || key == Step.Music.Key.PREVIOUS) {
            return StepResult(true, "I pressed ${if (key == Step.Music.Key.NEXT) "next" else "previous"}. I can't see which song it is.", unseen = true)
        }
        val want = key == Step.Music.Key.PLAY
        for (i in 1..12) {
            delay(250)
            if (a.isMusicActive == want) return StepResult(true, if (want) "Playing." else "Paused.")
        }
        return StepResult(false, if (want) "I pressed play, but nothing started. Open your music app once, then ask me again." else "I pressed pause, but it's still playing.")
    }

    /** Home, recent apps or the notifications, through XARVIS Hands (home also works without it). */
    fun show(what: String, hands: HandsBridge.Hands?): StepResult {
        val done = when (what) {
            "home" -> "Here's the home screen."
            "recents" -> "Here are your recent apps."
            else -> "Here are your notifications."
        }
        if (hands != null) return if (hands.globalAction(what)) StepResult(true, done) else StepResult(false, "The phone didn't do that.")
        if (what != "home") return StepResult(false, "I need XARVIS Hands for that: ☰ → XARVIS Hands → switch it on.")
        return open(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), done)
    }

    fun settingsIntent(name: String): Intent = Intent(
        when (name) {
            "Wi-Fi" -> Settings.ACTION_WIFI_SETTINGS
            "Bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "Display" -> Settings.ACTION_DISPLAY_SETTINGS
            "Sound" -> Settings.ACTION_SOUND_SETTINGS
            "Battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
            "Storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
            "Location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "Date and time" -> Settings.ACTION_DATE_SETTINGS
            "Language" -> Settings.ACTION_LOCALE_SETTINGS
            else -> Settings.ACTION_SETTINGS
        },
    )

    fun open(intent: Intent, done: String): StepResult = runCatching {
        app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        StepResult(true, done)
    }.getOrElse { StepResult(false, "This phone has no such page.") }
}
