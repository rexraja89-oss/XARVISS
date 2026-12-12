package com.xarvis.ai.calls

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.RingtoneManager
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import androidx.core.app.NotificationCompat
import com.xarvis.ai.R
import com.xarvis.ai.hands.HandsBridge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Call Keeper (11 Dec 2026): when a watched person calls a third time within ten minutes, XARVIS answers (Hands taps
 * or swipes the app's own Answer), turns the speaker on, speaks through the loudspeaker (the call's microphone carries
 * it), listens through the microphone (Android lets an accessibility service capture alongside a call), and lets
 * Gemini understand her. Message → saved + notification; emergency, silence or any failure → Rex's wake alarm.
 * See KeeperLogic for the pure rules. Every step is written to a short log ("keeper log" mission step).
 */
object CallKeeper {
    private const val PREFS = "callkeeper"
    private const val CHANNEL_ALARM = "xarvis_keeper_alarm"
    private const val CHANNEL_MSG = "xarvis_keeper_msg"
    private const val NOTE_ALARM = 7701
    private const val NOTE_MSG = 7702
    const val THRESHOLD = 3
    private const val GRACE_MS = 6_000L // Rex may still pick up himself
    private const val MAX_TURNS = 4

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val counter = KeeperLogic.Counter()
    @Volatile private var busy = false
    @Volatile private var player: MediaPlayer? = null

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun people(c: Context): List<KeeperLogic.Person> =
        if (!prefs(c).getBoolean("on", false)) emptyList() else KeeperLogic.people(prefs(c).getString("people", "").orEmpty())

    // ---- commands ----

    fun handle(c: Context, cmd: KeeperLogic.Cmd): String = when (cmd) {
        is KeeperLogic.Cmd.Watch -> {
            val list = KeeperLogic.people(cmd.spec)
            if (list.isEmpty()) "Tell me whose calls, sir — for example: answer calls from Mum and Sara."
            else {
                prefs(c).edit().putString("people", list.joinToString(", ") { if (it.address == it.name) it.name else "${it.name}=${it.address}" })
                    .putBoolean("on", true).apply()
                val hands = if (HandsBridge.isRunning()) "" else " ⚠ XARVIS Hands is off: switch it on, or I can't pick up."
                "📞 Call Keeper is on for ${list.joinToString(" and ") { it.name }}. If one of them calls $THRESHOLD times within 10 minutes " +
                    "(imo, WhatsApp or a normal call) and you don't pick up, I'll answer, talk with them, and either take a message " +
                    "or wake you with the emergency alarm.$hands"
            }
        }
        KeeperLogic.Cmd.Off -> { prefs(c).edit().putBoolean("on", false).apply(); "📞 Call Keeper is off. I won't answer anyone's calls." }
        KeeperLogic.Cmd.Status -> people(c).let { p ->
            if (p.isEmpty()) "📞 Call Keeper is off. Say \"answer calls from …\" with the names as they appear on imo/WhatsApp."
            else "📞 Call Keeper is on for ${p.joinToString(" and ") { it.name }} ($THRESHOLD calls in 10 minutes)."
        }
        KeeperLogic.Cmd.Messages -> prefs(c).getString("messages", "").orEmpty().ifBlank { "No messages from calls, sir." }
    }

    // ---- watching ----

    /** Every notification Hands sees (call notifications are "ongoing", so this runs before Board's filter). */
    fun onNotice(c: Context, pkg: String, title: String, text: String, category: String?, actions: List<Pair<String, PendingIntent>> = emptyList()) {
        if (pkg !in KeeperLogic.CALL_APPS && category != "call") return
        val list = people(c)
        if (list.isEmpty()) return
        val ring = KeeperLogic.ring(pkg, title, text, category, list.map { it.name }) ?: return
        if (!ring.missed) actions.firstOrNull { KeeperLogic.isAnswerAction(it.first) }?.let {
            answerButton = Triple(ring.name, System.currentTimeMillis(), it.second)
        }
        onRing(c, ring, list)
    }

    /** The newest ringing notification's own Answer button (who, when, what it does): the surest way to pick up. */
    @Volatile private var answerButton: Triple<String, Long, PendingIntent>? = null

    /** A call screen came to the front (Samsung rings in a full-screen window, not a notification). */
    @Volatile private var lastScreenCheck = 0L

    fun onScreen(c: Context, pkg: String, screen: () -> String) {
        if (pkg !in KeeperLogic.CALL_SCREENS || busy) return
        val now = System.currentTimeMillis()
        if (now - lastScreenCheck < 1_500) return // content changes come in bursts
        lastScreenCheck = now
        val list = people(c)
        if (list.isEmpty()) return
        val ring = KeeperLogic.ringingScreen(pkg, screen(), list.map { it.name }) ?: return
        onRing(c, ring, list)
    }

    @Volatile private var lastAnswered = 0L

    private fun onRing(c: Context, ring: KeeperLogic.Ring, list: List<KeeperLogic.Person>) {
        val now = System.currentTimeMillis()
        val n = counter.add(ring.name, now, ring.missed)
        log(c, "${if (ring.missed) "missed" else "ring"} #$n from ${ring.name} on ${ring.app}")
        // Safety net: the 3rd missed call means I didn't manage to answer — wake Rex now.
        if (ring.missed && n >= THRESHOLD && !busy && now - lastAnswered > 3 * 60_000L) {
            wakeRex(c.applicationContext, ring.name, "${ring.name} called $n times on ${ring.app} and I couldn't answer — please call back.")
            counter.clear(ring.name)
            return
        }
        if (ring.missed || n < THRESHOLD || busy) return
        val person = list.first { it.name.equals(ring.name, true) }
        busy = true
        scope.launch {
            try {
                delay(GRACE_MS)
                converse(c.applicationContext, person, ring.app)
            } catch (e: Exception) {
                log(c, "failed: ${e.message}")
                wakeRex(c.applicationContext, person.name, "${person.name} called $THRESHOLD times (I couldn't finish the call: ${e.message})")
            } finally {
                busy = false
            }
        }
    }

    /** For a test from a mission: answer whatever is ringing now as if [name] were calling. */
    fun answerNow(c: Context, name: String): String {
        if (busy) return "already on a call"
        busy = true
        scope.launch {
            try { converse(c.applicationContext, KeeperLogic.Person(name, name), "test") }
            catch (e: Exception) { log(c, "failed: ${e.message}") }
            finally { busy = false }
        }
        return "answering the ringing call as \"$name\" (see keeper log)"
    }

    // ---- the call ----

    private suspend fun converse(c: Context, p: KeeperLogic.Person, app: String) {
        val hands = HandsBridge.service ?: run {
            log(c, "Hands is off: can't answer")
            wakeRex(c, p.name, "${p.name} called $THRESHOLD times. Hands was off, so I couldn't answer.")
            return
        }
        if (inCall(c)) { log(c, "a call is already connected (Rex picked up?) — staying out"); return }
        log(c, "screen before answering: ${hands.screenElements(60).take(3000)}")
        val answered = answer(c, hands, p.name, app)
        if (answered == null) {
            log(c, "couldn't pick up — waking Rex")
            wakeRex(c, p.name, "${p.name} called $THRESHOLD times and I couldn't pick up — please call back.")
            counter.clear(p.name)
            return
        }
        log(c, "answered: $answered")
        lastAnswered = System.currentTimeMillis()
        delay(2_000)
        val speaker = hands.pressAnywhere(listOf("Speaker", "Speaker on", "Speakerphone", "Loudspeaker", "Handsfree", "Turn on speaker", "Audio"))
        log(c, "speaker: ${speaker ?: "not found"}")
        @Suppress("DEPRECATION")
        runCatching { c.getSystemService(AudioManager::class.java).isSpeakerphoneOn = true }
        log(c, "screen in call: ${hands.screenElements(25).take(600)}")

        val tts = Tts(c)
        try {
            if (!tts.ready()) log(c, "Hindi voice not ready; speaking anyway")
            tts.say(KeeperLogic.greeting(p.address))
            val brain = com.xarvis.ai.llm.CloudLlm(c)
            val history = StringBuilder("XARVIS: ${KeeperLogic.greeting(p.address)}\n")
            var unclear = 0
            for (turn in 1..MAX_TURNS) {
                val heard = listen(c)
                log(c, "turn $turn: heard ${heard.ms} ms, peak ${heard.peak}, silenced=${heard.silenced}")
                if (heard.silenced || heard.peak < 300) {
                    unclear++
                    if (unclear >= 2) { tts.say(KeeperLogic.UNHEARD); hangUp(c); wakeRex(c, p.name, "${p.name} called $THRESHOLD times. I answered but couldn't hear her."); return }
                    tts.say("माफ़ कीजिए, आवाज़ नहीं आई। क्या आप फिर से बोलेंगी?")
                    continue
                }
                val t = runCatching {
                    KeeperLogic.parseTurn(
                        brain.chatWithImage(
                            KeeperLogic.systemPrompt(p.name, p.address),
                            "The call so far:\n$history\nThe attached audio is what she just said. Answer with the JSON only.",
                            Base64.encodeToString(heard.wav, Base64.NO_WRAP), "audio/wav", 400,
                        ),
                    )
                }.getOrElse { e -> log(c, "brain failed: ${e.message}"); null }
                if (t == null || t.say.isBlank()) {
                    tts.say(KeeperLogic.UNHEARD); hangUp(c)
                    wakeRex(c, p.name, "${p.name} called $THRESHOLD times. I answered but my brain couldn't understand (no internet or Gemini limit).")
                    return
                }
                log(c, "turn $turn: ${t.intent} — ${t.message.take(120)}")
                history.append("Caller: (spoke)\nXARVIS: ${t.say}\n")
                tts.say(t.say)
                when (t.intent) {
                    "emergency" -> { hangUp(c); wakeRex(c, p.name, "🚨 ${p.name} says it's urgent: ${t.message.ifBlank { "please call her now" }}"); return }
                    "message" -> { hangUp(c); keepMessage(c, p.name, t.message.ifBlank { "she asked you to call back" }); return }
                    "bye" -> { hangUp(c); keepMessage(c, p.name, t.message.ifBlank { "she called $THRESHOLD times; no message" }); return }
                }
            }
            tts.say("ठीक है, मैं रेक्स को बता दूँगा। अल्लाह हाफ़िज़।")
            hangUp(c)
            keepMessage(c, p.name, "she called $THRESHOLD times and talked with me; please call her back")
        } finally {
            tts.close()
        }
    }

    /** Is a call (phone or app) connected? Before answering the mode is RINGTONE. */
    private fun inCall(c: Context): Boolean = c.getSystemService(AudioManager::class.java).mode.let {
        it == AudioManager.MODE_IN_CALL || it == AudioManager.MODE_IN_COMMUNICATION
    }

    /**
     * Picks the ringing call up; returns how, or null. Tries, in order: the call notification's own Answer button
     * (imo, WhatsApp, a heads-up call), any Answer/Accept on screen, the headset button (phone calls), and last
     * Samsung's green circle, dragged up the way a finger does. After each, it checks that a call is connected.
     */
    private suspend fun answer(c: Context, hands: HandsBridge.Hands, name: String, app: String): String? {
        suspend fun connected(): Boolean { repeat(6) { if (inCall(c)) return true; delay(300) }; return inCall(c) }
        answerButton?.takeIf { it.first.equals(name, true) && System.currentTimeMillis() - it.second < 120_000 }?.let { (_, _, pi) ->
            val sent = runCatching { pi.send(); true }.getOrElse { log(c, "answer button failed: ${it.message}"); false }
            if (sent && connected()) return "notification's Answer button"
        }
        repeat(2) { attempt ->
            val label = hands.pressAnywhere(listOf("Answer", "Accept", "Answer call", "Accept call", "Swipe to answer", "Pick up", "Receive"))
            if (label != null && connected()) return "'$label' on screen"
            if (label == null && attempt == 0) delay(1_000) // the ringing screen may still be drawing
        }
        if (app == "phone") {
            val am = c.getSystemService(AudioManager::class.java)
            runCatching {
                for (action in listOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP))
                    am.dispatchMediaKeyEvent(android.view.KeyEvent(action, android.view.KeyEvent.KEYCODE_HEADSETHOOK))
            }
            if (connected()) return "headset button"
            // Samsung's ringing screen: a green circle low on the left, picked up by dragging it out of its ring.
            val (w, h) = if (android.os.Build.VERSION.SDK_INT >= 30) {
                c.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds.let { it.width().toFloat() to it.height().toFloat() }
            } else c.resources.displayMetrics.let { it.widthPixels.toFloat() to it.heightPixels.toFloat() }
            for ((fx, fy) in listOf(0.22f to 0.85f, 0.25f to 0.80f, 0.20f to 0.88f)) {
                hands.gesture("swipe", w * fx, h * fy, w * 0.6f, h * (fy - 0.25f), 400)
                if (connected()) return "swiped the green circle at ${(fx * 100).toInt()}%,${(fy * 100).toInt()}%"
            }
        }
        log(c, "screen when giving up: ${hands.screenElements(60).take(3000)}")
        return null
    }

    private suspend fun hangUp(c: Context) {
        delay(600)
        val h = HandsBridge.service ?: return
        val r = h.pressAnywhere(listOf("End call", "End", "Hang up", "Leave"))
        log(c, "hang up: ${r ?: "button not found"}")
    }

    // ---- listening ----

    private class Heard(val wav: ByteArray, val ms: Int, val peak: Int, val silenced: Boolean)

    /** Records until 1.3 s of quiet after speech (or 10 s); 16 kHz mono WAV. */
    @SuppressLint("MissingPermission")
    private suspend fun listen(c: Context): Heard = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val rate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(3200)
        val rec = AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2)
        var silenced = false
        // Android 10+ tells whether the call's capture policy silences us (it shouldn't, for an accessibility service).
        val cb = if (android.os.Build.VERSION.SDK_INT >= 29) object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<android.media.AudioRecordingConfiguration>?) {
                configs?.firstOrNull { it.clientAudioSessionId == rec.audioSessionId }?.let { if (it.isClientSilenced) silenced = true }
            }
        }.also { runCatching { rec.registerAudioRecordingCallback(c.mainExecutor, it) } } else null
        val pcm = ByteArrayOutputStream()
        val buf = ShortArray(rate / 10) // 100 ms
        var peak = 0
        var spoke = false
        var quietMs = 0
        var ms = 0
        try {
            rec.startRecording()
            while (ms < 10_000) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) break
                var loud = 0
                for (i in 0 until n) { val v = kotlin.math.abs(buf[i].toInt()); if (v > loud) loud = v; pcm.write(buf[i].toInt() and 0xff); pcm.write(buf[i].toInt() shr 8 and 0xff) }
                if (loud > peak) peak = loud
                ms += n * 1000 / rate
                if (loud > 900) { spoke = true; quietMs = 0 } else quietMs += n * 1000 / rate
                if (spoke && quietMs >= 1_300) break
                if (!spoke && ms >= 7_000) break
            }
        } finally {
            runCatching { rec.stop() }
            if (cb != null && android.os.Build.VERSION.SDK_INT >= 29) runCatching { rec.unregisterAudioRecordingCallback(cb) }
            rec.release()
        }
        Heard(wav(pcm.toByteArray(), rate), ms, peak, silenced)
    }

    private fun wav(pcm: ByteArray, rate: Int): ByteArray {
        val out = ByteArrayOutputStream()
        fun i32(v: Int) { out.write(v and 0xff); out.write(v shr 8 and 0xff); out.write(v shr 16 and 0xff); out.write(v shr 24 and 0xff) }
        fun i16(v: Int) { out.write(v and 0xff); out.write(v shr 8 and 0xff) }
        out.write("RIFF".toByteArray()); i32(36 + pcm.size); out.write("WAVEfmt ".toByteArray())
        i32(16); i16(1); i16(1); i32(rate); i32(rate * 2); i16(2); i16(16)
        out.write("data".toByteArray()); i32(pcm.size); out.write(pcm)
        return out.toByteArray()
    }

    // ---- speaking ----

    /** A Hindi voice that plays where a call can be heard: the accessibility stream (TalkBack's), at full volume. */
    private class Tts(c: Context) {
        private var ok: Boolean? = null
        private val tts: TextToSpeech = TextToSpeech(c.applicationContext) { s -> ok = s == TextToSpeech.SUCCESS }

        init {
            runCatching {
                val am = c.getSystemService(AudioManager::class.java)
                am.setStreamVolume(AudioManager.STREAM_ACCESSIBILITY, am.getStreamMaxVolume(AudioManager.STREAM_ACCESSIBILITY), 0)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0)
            }
        }

        suspend fun ready(): Boolean {
            withTimeoutOrNull(4_000) { while (ok == null) delay(100) }
            if (ok != true) return false
            tts.language = Locale("hi", "IN")
            tts.setAudioAttributes(
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            )
            tts.setSpeechRate(0.95f)
            return true
        }

        suspend fun say(text: String) {
            if (ok == null) ready()
            withTimeoutOrNull(30_000) {
                suspendCancellableCoroutine { cont ->
                    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {}
                        override fun onDone(id: String?) { if (cont.isActive) cont.resume(Unit) }
                        @Deprecated("old API") override fun onError(id: String?) { if (cont.isActive) cont.resume(Unit) }
                    })
                    tts.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "keeper")
                }
            }
            delay(250)
        }

        fun close() = runCatching { tts.stop(); tts.shutdown() }
    }

    // ---- outcomes ----

    private fun keepMessage(c: Context, who: String, message: String) {
        val stamp = java.text.SimpleDateFormat("d MMM HH:mm", Locale.US).format(java.util.Date())
        val line = "📩 $stamp — $who: $message"
        val old = prefs(c).getString("messages", "").orEmpty()
        prefs(c).edit().putString("messages", (listOf(line) + old.lines().filter { it.isNotBlank() }).take(20).joinToString("\n")).apply()
        log(c, "message kept")
        channels(c)
        val n = NotificationCompat.Builder(c, CHANNEL_MSG)
            .setSmallIcon(R.drawable.ic_stat_xarvis)
            .setContentTitle("📞 $who called — XARVIS answered")
            .setContentText(message.take(80))
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()
        runCatching { c.getSystemService(NotificationManager::class.java).notify(NOTE_MSG, n) }
    }

    /** The emergency alarm: alarm sound on the alarm stream (plays on silent), vibration, until Stop or 5 minutes. */
    fun wakeRex(c: Context, who: String, why: String) {
        log(c, "WAKE: $why")
        prefs(c).edit().putString("messages", ("🚨 " + why + "\n" + prefs(c).getString("messages", "").orEmpty()).take(4000)).apply()
        channels(c)
        val stop = PendingIntent.getBroadcast(c, 0, Intent(c, StopReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(c, CHANNEL_ALARM)
            .setSmallIcon(R.drawable.ic_stat_xarvis)
            .setContentTitle("🚨 $who needs you — call her now")
            .setContentText(why.take(90))
            .setStyle(NotificationCompat.BigTextStyle().bigText(why))
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .addAction(0, "Stop alarm", stop)
            .setDeleteIntent(stop)
            .setOngoing(true)
            .build()
        runCatching { c.getSystemService(NotificationManager::class.java).notify(NOTE_ALARM, n) }
        runCatching {
            val am = c.getSystemService(AudioManager::class.java)
            am.setStreamVolume(AudioManager.STREAM_ALARM, am.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0)
            stopAlarm(c, cancelNote = false)
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM) ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            player = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                setDataSource(c, uri)
                isLooping = true
                prepare()
                start()
            }
            c.getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 400), 0),
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build())
        }.onFailure { log(c, "alarm sound failed: ${it.message}") }
        scope.launch { delay(5 * 60_000L); stopAlarm(c, cancelNote = false) }
    }

    fun stopAlarm(c: Context, cancelNote: Boolean = true) {
        player?.let { runCatching { it.stop(); it.release() } }
        player = null
        runCatching { c.getSystemService(Vibrator::class.java)?.cancel() }
        if (cancelNote) runCatching { c.getSystemService(NotificationManager::class.java).cancel(NOTE_ALARM) }
    }

    class StopReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) = stopAlarm(context)
    }

    private fun channels(c: Context) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ALARM, "Call Keeper alarm", NotificationManager.IMPORTANCE_HIGH).apply {
            setSound(null, null); setBypassDnd(true); description = "Wakes you when family needs you"
        })
        nm.createNotificationChannel(NotificationChannel(CHANNEL_MSG, "Call Keeper messages", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Messages XARVIS took on calls"
        })
    }

    // ---- log (for Claude's "keeper log" step) ----

    fun log(c: Context, line: String) {
        val stamp = java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date())
        val old = prefs(c).getString("log", "").orEmpty().lines().filter { it.isNotBlank() }
        prefs(c).edit().putString("log", (old + "$stamp $line").takeLast(40).joinToString("\n")).apply()
        HandsBridge.log("Call Keeper: $line")
    }

    fun logText(c: Context): String = prefs(c).getString("log", "").orEmpty().ifBlank { "(empty)" }
}
