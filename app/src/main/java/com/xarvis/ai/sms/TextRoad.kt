package com.xarvis.ai.sms

import android.app.KeyguardManager
import android.app.Notification
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.xarvis.ai.agent.RemindCommands
import com.xarvis.ai.hands.HandsBridge
import com.xarvis.ai.remind.Reminders
import com.xarvis.ai.rescue.OnlineKeeper
import com.xarvis.ai.tools.LocationTool
import com.xarvis.ai.workflow.Step
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * The road that needs no internet: Rex texts this phone, XARVIS Hands sees the message's notification, [TextCommands]
 * checks number and secret word, the job runs here, and the answer goes out through that notification's own Reply button
 * (so XARVIS needs no permission to read or send messages). On the G-Tab the separate Hands app passes such messages on.
 */
object TextRoad {
    private const val RING_MS = 60_000L
    private const val SAME_MS = 2 * 60_000L
    @Volatile private var scope: CoroutineScope? = null
    @Volatile private var app: Context? = null
    private var say: (String) -> Unit = {}
    private var ring: Job? = null
    private var last = ""
    private var lastAt = 0L

    private fun prefs(c: Context) = c.getSharedPreferences("sms_road", Context.MODE_PRIVATE)

    fun number(c: Context): String = prefs(c).getString("mine", "").orEmpty()
    fun isSet(c: Context): Boolean = number(c).isNotBlank() && prefs(c).getString("word", "").orEmpty().isNotBlank()
    fun isOn(c: Context): Boolean = prefs(c).getBoolean("on", false) && isSet(c)

    /** [word] blank keeps the old one. Only its fingerprint is stored. */
    fun save(c: Context, on: Boolean, mine: String, word: String) {
        prefs(c).edit().putBoolean("on", on).putString("mine", mine.trim()).apply {
            if (word.isNotBlank()) putString("word", TextCommands.hash(word)).remove("count")
        }.apply()
    }

    fun start(context: Context, scope: CoroutineScope, say: (String) -> Unit) {
        app = context.applicationContext
        this.scope = scope
        this.say = say
        HandsBridge.textMessage = ::onMessage
        if (!HandsBridge.builtIn) {
            // The G-Tab: its separate Hands app passes on the text messages that start with "XARVIS".
            ContextCompat.registerReceiver(context.applicationContext, object : BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val text = i.getStringExtra("sms") ?: return
                    @Suppress("DEPRECATION")
                    val answer = i.getParcelableExtra<Notification.Action>("answer")
                    onMessage(i.getStringExtra("pkg").orEmpty(), i.getStringExtra("from").orEmpty(), text, answer)
                }
            }, IntentFilter("com.xarvis.ai.action.HANDS_RESULT"), "com.xarvis.ai.permission.EYES", null, ContextCompat.RECEIVER_EXPORTED)
        }
    }

    /**
     * Rex's numbers plus the names this phone's contacts give them: a saved number shows as its name in the notification
     * (28 Dec 2026: the G-Tab had the S22 as "My Etisalat Uae", so his first command was taken for a stranger's).
     */
    private fun withNames(c: Context, mine: String): String {
        val names = mine.split(',', ';').map { it.trim() }.filter { n -> n.count { it.isDigit() } >= 7 && n.none { it.isLetter() } }.flatMap { n ->
            runCatching {
                val uri = android.net.Uri.withAppendedPath(android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI, android.net.Uri.encode(n))
                c.contentResolver.query(uri, arrayOf(android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { q ->
                    generateSequence { if (q.moveToNext()) q.getString(0).orEmpty() else null }.filter { it.isNotBlank() }.map { it.replace(',', ' ').replace(';', ' ') }.toList()
                }
            }.getOrNull().orEmpty()
        }
        return (listOf(mine) + names).joinToString(",")
    }

    /** True when the notification was a command: then nothing else may note it down or show it (the secret word is in it). */
    private fun onMessage(pkg: String, title: String, text: String, n: Notification.Action?): Boolean {
        val c = app ?: return false
        if (OnlineKeeper.onNotification(pkg, text)) return true
        if (!isOn(c)) return false
        if (!text.trim().startsWith("xarvis", ignoreCase = true)) return false
        val read = TextCommands.read(pkg, title, text, withNames(c, number(c)), prefs(c).getString("word", "").orEmpty())
        if (read == TextCommands.Read.NotForMe) return false
        val now = System.currentTimeMillis()
        synchronized(this) { // Android reports the same message again when its notification changes
            if (text == last && now - lastAt < SAME_MS) return true
            last = text
            lastAt = now
        }
        scope?.launch {
            val cpu = runCatching {
                c.getSystemService(PowerManager::class.java)?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xarvis:sms")?.apply { acquire(3 * 60_000L) }
            }.getOrNull()
            try {
                handle(c, read, n)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reply(c, n, "That failed: ${e.javaClass.simpleName}")
            } finally {
                runCatching { cpu?.takeIf { it.isHeld }?.release() }
            }
        }
        return true
    }

    private suspend fun handle(c: Context, read: TextCommands.Read, n: Notification.Action?) {
        val count = count(c)
        if (count.blocked) return
        when (read) {
            TextCommands.Read.NotForMe -> Unit
            TextCommands.Read.WrongWord -> {
                val now = count.copy(wrong = count.wrong + 1)
                store(c, now)
                if (now.blocked) say("✉ ${now.wrong} text commands with a wrong secret word today, so I've stopped listening to them until tomorrow.")
            }
            TextCommands.Read.Unknown -> reply(c, n, "I can do: wifi on, where are you, battery, ring, stop ringing, remind me ... at ...")
            is TextCommands.Read.Do -> {
                val answer = run(c, read)
                say("✉ By text message (${read.job.name.lowercase().replace('_', ' ')}): $answer" + if (reply(c, n, answer)) "" else " (I couldn't text the answer back.)")
            }
        }
    }

    private suspend fun run(c: Context, d: TextCommands.Read.Do): String = when (d.job) {
        TextCommands.Job.BATTERY -> battery(c)
        TextCommands.Job.WHERE -> where(c)
        TextCommands.Job.RING -> { ring(c); "Ringing loudly for 1 minute. Text \"stop ringing\" the same way to end it." }
        TextCommands.Job.RING_STOP -> { ring?.cancel(); "Ringing stopped." }
        TextCommands.Job.WIFI_ON -> {
            val was = OnlineKeeper.wifiOn(c)
            if (!was) HandsBridge.log("By text message: " + OnlineKeeper.wifiOnByHands(c))
            when {
                was -> "Wi-Fi is already on."
                OnlineKeeper.wifiOn(c) -> "Wi-Fi is on again."
                locked(c) -> "I couldn't switch Wi-Fi on: the phone is locked and didn't let me."
                else -> "I couldn't switch Wi-Fi on."
            }
        }
        TextCommands.Job.REMIND -> when (val s = RemindCommands.parse(d.text)) {
            is Step.Remind -> { Reminders.add(c, s.atMillis, s.text); "Reminder set ${s.whenLabel}: ${s.text}" }
            else -> "I need a time, like: remind me to call home at 6 pm"
        }
    }

    private fun locked(c: Context) = c.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false

    private fun battery(c: Context): String {
        val b = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = (b?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1) * 100 / (b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100).coerceAtLeast(1)
        val plugged = (b?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        return "Battery $level percent, ${if (plugged) "charging" else "not charging"}. Wi-Fi ${if (OnlineKeeper.wifiOn(c)) "on" else "off"}, ${if (locked(c)) "locked" else "unlocked"}."
    }

    /** GPS needs no internet, but indoors it can take long or fail: then the last known place, with its age. */
    private suspend fun where(c: Context): String {
        val l = withTimeoutOrNull(70_000) { LocationTool(c).position(45_000) }
            ?: return "I can't get my place now: location is off, not allowed in the background, or no GPS signal."
        val min = (System.currentTimeMillis() - l.time) / 60_000
        val age = if (min < 3) "now" else if (min < 120) "$min min ago" else "${min / 60} hours ago"
        return String.format(Locale.US, "I was here %s (within %d m): https://maps.google.com/?q=%.5f,%.5f", age, l.accuracy.toInt(), l.latitude, l.longitude)
    }

    /** The ringtone at full alarm volume for a minute; the volume goes back afterwards. Do not disturb isn't touched. */
    private fun ring(c: Context) {
        ring?.cancel()
        ring = scope?.launch {
            val audio = c.getSystemService(AudioManager::class.java) ?: return@launch
            val before = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            var player: MediaPlayer? = null
            try {
                audio.setStreamVolume(AudioManager.STREAM_ALARM, audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
                val tone = RingtoneManager.getActualDefaultRingtoneUri(c, RingtoneManager.TYPE_RINGTONE)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                player = MediaPlayer().apply {
                    setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    setDataSource(c, tone)
                    isLooping = true
                    prepare()
                    start()
                }
                delay(RING_MS)
            } finally {
                runCatching { player?.stop() }
                runCatching { player?.release() }
                runCatching { audio.setStreamVolume(AudioManager.STREAM_ALARM, before, 0) }
            }
        }
    }

    /** Presses the message notification's own Reply; false when there is none, the day's limit is reached or Android refused. */
    private fun reply(c: Context, action: Notification.Action?, text: String): Boolean {
        val count = count(c)
        if (!count.mayReply) return false
        if (action == null) return false
        if (Build.VERSION.SDK_INT >= 31 && action.isAuthenticationRequired && locked(c)) return false
        val box = action.remoteInputs.first { it.allowFreeFormInput }
        return runCatching {
            val fill = Intent()
            RemoteInput.addResultsToIntent(action.remoteInputs, fill, Bundle().apply { putCharSequence(box.resultKey, TextCommands.reply(text)) })
            action.actionIntent.send(c, 0, fill)
            store(c, count.copy(replies = count.replies + 1))
        }.isSuccess
    }

    private fun today() = java.time.LocalDate.now().toEpochDay()

    fun count(c: Context): TextCommands.Count {
        val p = prefs(c).getString("count", null)?.split(",")?.mapNotNull { it.toLongOrNull() }
        return (if (p?.size == 3) TextCommands.Count(p[0], p[1].toInt(), p[2].toInt()) else TextCommands.Count()).on(today())
    }

    private fun store(c: Context, n: TextCommands.Count) = prefs(c).edit().putString("count", "${n.day},${n.replies},${n.wrong}").apply()
}
