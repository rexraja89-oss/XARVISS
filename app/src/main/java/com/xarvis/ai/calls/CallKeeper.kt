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
import kotlinx.coroutines.async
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
        micSafety(c)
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
    @Volatile private var lastRingLine = ""

    private fun onRing(c: Context, ring: KeeperLogic.Ring, list: List<KeeperLogic.Person>) {
        val now = System.currentTimeMillis()
        val n = counter.add(ring.name, now, ring.missed)
        val line = "${if (ring.missed) "missed" else "ring"} #$n from ${ring.name} on ${ring.app}"
        if (line != lastRingLine) { lastRingLine = line; log(c, line) }
        // Safety net: the 3rd missed call means I didn't manage to answer — wake Rex now.
        if (ring.missed && n >= THRESHOLD && !busy && now - lastAnswered > 3 * 60_000L) {
            wakeRex(c.applicationContext, ring.name, "${ring.name} called $n times on ${ring.app} and I couldn't answer — please call back.")
            counter.clear(ring.name)
            return
        }
        if (!ring.missed && n < THRESHOLD) list.firstOrNull { it.name.equals(ring.name, true) }?.let { p ->
            scope.launch { runCatching { prepareGreeting(c.applicationContext, p) } }
            // The line's shell helper takes a second or two to start: start it on her earlier rings.
            if (ShellLink.allowed()) scope.launch { runCatching { ShellLink.connect(c.applicationContext) } }
        }
        if (ring.missed || n < THRESHOLD || busy) return
        // Rex's alarm already went off for her: let her calls ring through to him for 10 minutes.
        if (now - (lastWake[ring.name.lowercase()] ?: 0L) < 10 * 60_000L) return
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
        // 12 Dec (four sound tests): nothing XARVIS plays has reached a phone (SIM) call's caller yet — picking up would
        // give her silence and a hang-up. Until "calls way phone on" (once a test proves the voice), the alarm instead.
        if (app == "phone" && !prefs(c).getBoolean("phoneLine", false) && way(c) != "test") {
            log(c, "phone call: XARVIS's voice doesn't reach phone calls yet — waking Rex instead of answering")
            wakeRex(c, p.name, "${p.name} called $THRESHOLD times (phone call) — please pick up or call her back.")
            counter.clear(p.name)
            return
        }
        val before = hands.screenElements(60)
        log(c, "screen before answering: ${before.take(3000)}")
        // 12 Dec: with Shizuku's shell helper XARVIS has its own line into the call — its Hindi voice goes in, her voice
        // comes out — so it's the first choice wherever Shizuku runs; the ways below are for a phone without it.
        if (ShellLink.allowed() && way(c) != "bixby") {
            if (lineCall(c, hands, p, app)) return
            log(c, "line: not used — trying the other ways")
        } else if (ShellLink.allowed()) log(c, "line: skipped — \"calls way bixby\" puts Bixby text call first")
        else if (ShellLink.installed(c)) log(c, "line: ${ShellLink.state(c)}")
        // 12 Dec, test 7: XARVIS answered and spoke, but only the S22's own loudspeaker played it — the call's echo
        // canceller removes whatever the phone itself plays, so the caller heard nothing. Samsung's "Bixby text call"
        // speaks typed words into the call: on a phone call that offers it, XARVIS answers with it and types.
        if (app == "phone" || app == "test") KeeperLogic.textCallButton(KeeperLogic.elements(before))?.let { button ->
            if (textCall(c, hands, p, button)) return
            log(c, "text call didn't pick up — trying the other ways")
        }
        // While it still rings: the voice, the greeting's sound file and the brain's model list, so she hears XARVIS at once.
        val (engine, found) = pickVoice(c)
        val roman = engine.isEmpty()
        log(c, "voice engine: ${engine.ifEmpty { "none speaks Hindi — Roman letters" }} (${found.take(500)})")
        val lines = KeeperLogic.Lines(p.address, roman)
        val greeting = lines.greeting
        val voice = prefs(c).getString("voiceName", null)
        val tts = Tts(c, engine.ifEmpty { null }, roman, voice) // the engine starts up in the background
        val brain = com.xarvis.ai.llm.CloudLlm(c)
        scope.launch { brain.warmUp() }
        // 12 Dec: making the greeting here took 6-8 s of extra ringing. It's made ahead (on her earlier rings) and kept.
        val cached = greetingCache(c, greeting, engine, voice).takeIf { it.length() > 2_000 }
        log(c, if (cached != null) "greeting: ready-made" else "greeting: making it now")
        val greetingFile = cached ?: tts.prepare(greeting)
        val answered = try { answer(c, hands, p.name, app) } catch (e: Exception) { tts.close(); throw e }
        if (answered == null) {
            tts.close()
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
        val am = c.getSystemService(AudioManager::class.java)
        @Suppress("DEPRECATION")
        runCatching { am.isSpeakerphoneOn = true }
        // Her voice as loud as it goes from the speaker, so the microphone hears her well.
        runCatching { am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL), 0) }
        @Suppress("DEPRECATION")
        log(c, "audio: mode ${am.mode}, speaker ${am.isSpeakerphoneOn}, call volume ${am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)}/${am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)}")
        log(c, "screen in call: ${hands.screenElements(25).take(600)}")

        goodSource = null
        try {
            tts.play(greetingFile, greeting, keep = cached != null)
            val history = StringBuilder("XARVIS: $greeting\n")
            var unclear = 0
            for (turn in 1..MAX_TURNS) {
                if (!inCall(c)) { hungUp(c, p); return }
                val heard = listen(c)
                if (!inCall(c)) { hungUp(c, p); return }
                log(c, "turn $turn: heard ${heard.ms} ms, peak ${heard.peak}, silenced=${heard.silenced}, mic ${heard.source}")
                if (heard.deaf || heard.peak < 300) {
                    unclear++
                    if (unclear >= 2) { tts.say(lines.unheard); hangUp(c); wakeRex(c, p.name, "${p.name} called $THRESHOLD times. I answered but couldn't hear her."); return }
                    tts.say(lines.sorry)
                    continue
                }
                val q = runCatching {
                    brain.quickWithAudio(
                        KeeperLogic.systemPrompt(p.name, p.address, roman),
                        "The call so far:\n$history\nThe attached audio is what she just said. Answer with the JSON only.",
                        Base64.encodeToString(heard.wav, Base64.NO_WRAP), "audio/wav", 400,
                    )
                }.getOrElse { e -> com.xarvis.ai.llm.CloudLlm.QuickAnswer(null, "", "error: ${e.message}") }
                log(c, "brain: ${q.model.ifEmpty { "no answer" }} — ${q.notes.take(400)}")
                val t = q.text?.let { KeeperLogic.parseTurn(it) }
                if (!inCall(c)) { hungUp(c, p); return }
                if (t == null || t.say.isBlank()) {
                    tts.say(lines.unheard); hangUp(c)
                    wakeRex(c, p.name, "${p.name} called $THRESHOLD times. I answered but my brain couldn't understand (no internet or Gemini limit).")
                    return
                }
                log(c, "turn $turn: she said \"${t.heard.take(150)}\" → ${t.intent} ${t.message.take(120)}")
                history.append("Caller: ${t.heard.ifBlank { "(spoke)" }}\nXARVIS: ${t.say}\n")
                tts.say(t.say)
                when (t.intent) {
                    "emergency" -> { hangUp(c); wakeRex(c, p.name, "🚨 ${p.name} says it's urgent: ${t.message.ifBlank { "please call her now" }}"); return }
                    "message" -> { hangUp(c); keepMessage(c, p.name, t.message.ifBlank { "she asked you to call back" }); return }
                    "bye" -> { hangUp(c); keepMessage(c, p.name, t.message.ifBlank { "she called $THRESHOLD times; no message" }); return }
                }
            }
            tts.say(lines.bye)
            hangUp(c)
            keepMessage(c, p.name, "she called $THRESHOLD times and talked with me; please call her back")
        } finally {
            tts.close()
        }
    }


    /** The app in front (from Hands' screen listing); "" if unknown. */
    private fun frontPkg(hands: HandsBridge.Hands): String =
        runCatching { org.json.JSONObject(hands.screenElements(1)).optString("pkg") }.getOrDefault("")

    /**
     * Where pressing "Answer" or dragging the green circle is safe: a call screen (or a calling app's own) that shows
     * a ringing call — Answer / Decline / Incoming — while no call is connected. (12 Dec: the audio mode is no sign of
     * ringing: on a silent phone Android never switches it to RINGTONE, so that check stopped a real pick-up.)
     */
    private fun ringingScreenInFront(c: Context, hands: HandsBridge.Hands): Boolean {
        if (inCall(c)) return false
        val pkg = frontPkg(hands)
        if (pkg !in KeeperLogic.CALL_SCREENS && pkg !in KeeperLogic.CALL_APPS) return false
        return KeeperLogic.looksRinging(runCatching { hands.allText() }.getOrDefault(""))
    }

    /**
     * Is a call (phone or app) connected? Before answering the mode is RINGTONE. Modes 4-6 (call screening, call
     * redirect, communication redirect) are calls too: 12 Dec, the audio-mode test stopped after asking for mode 5,
     * taking the call for ended.
     */
    private fun inCall(c: Context): Boolean = c.getSystemService(AudioManager::class.java).mode in AudioManager.MODE_IN_CALL..6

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
        // 12 Dec: on a 4th call that had already stopped ringing, the fallbacks below dragged across the lock screen and
        // opened Samsung's search. So screen presses and drags happen only on a call screen, and only while it rings.
        if (!ringingScreenInFront(c, hands)) delay(1_000) // the ringing screen may still be drawing
        if (!ringingScreenInFront(c, hands)) { log(c, "no ringing call screen in front (${frontPkg(hands)}) — leaving the screen alone"); return null }
        // Samsung's ringing screen has no "Answer" label (12 Dec), so the label search is for other call screens and apps.
        if (frontPkg(hands) != "com.samsung.android.incallui") {
            val label = hands.pressAnywhere(listOf("Answer", "Accept", "Answer call", "Accept call", "Swipe to answer", "Pick up", "Receive"))
            if (label != null && connected()) return "'$label' on screen"
        }
        if (app == "phone" && ringingScreenInFront(c, hands)) {
            // Samsung's ringing screen: a green circle low on the left, picked up by dragging it out of its ring.
            val (w, h) = screenSize(c)
            for ((fx, fy) in listOf(0.22f to 0.85f, 0.25f to 0.80f, 0.20f to 0.88f)) {
                if (!ringingScreenInFront(c, hands) || frontPkg(hands) !in KeeperLogic.CALL_SCREENS) break
                hands.gesture("swipe", w * fx, h * fy, w * 0.6f, h * (fy - 0.25f), 400)
                if (connected()) return "swiped the green circle at ${(fx * 100).toInt()}%,${(fy * 100).toInt()}%"
            }
        }
        log(c, "screen when giving up: ${hands.screenElements(60).take(3000)}")
        return null
    }

    private fun screenSize(c: Context): Pair<Float, Float> = if (android.os.Build.VERSION.SDK_INT >= 30) {
        c.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds.let { it.width().toFloat() to it.height().toFloat() }
    } else c.resources.displayMetrics.let { it.widthPixels.toFloat() to it.heightPixels.toFloat() }

    private suspend fun waitInCall(c: Context, ms: Long): Boolean {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < ms) { if (inCall(c)) return true; delay(300) }
        return inCall(c)
    }

    // ---- XARVIS's own line into the call (12 Dec 2026, Shizuku's shell helper: ShellLink / ShellAudioService) ----

    /** "calls shell": Shizuku's state; asks for its permission when needed; then the helper's own report. */
    suspend fun shellCheck(c: Context): String {
        val s = ShellLink.state(c)
        if (!ShellLink.running()) return "🔌 $s."
        if (!ShellLink.allowed()) return if (ShellLink.askPermission()) "🔌 $s — Shizuku is asking now: tap Allow." else "🔌 $s (couldn't ask)."
        val screening = if (android.os.Build.VERSION.SDK_INT >= 30)
            runCatching { if (c.getSystemService(AudioManager::class.java).isCallScreeningModeSupported) "yes" else "no" }.getOrDefault("?")
        else "?"
        val phone = if (prefs(c).getBoolean("phoneLine", false)) "answered on the line" else "not answered (Rex's alarm)"
        return "🔌 $s. Android's call-screen audio mode supported: $screening. Answering way: ${way(c)}; phone calls: $phone.\n" + ShellLink.probe(c.applicationContext)
    }

    /**
     * Which way answers first where Shizuku runs: "line" (XARVIS's own voice line, through Android's in-call music output
     * as media), "linecall" (the same, as call sound) or "bixby" (Bixby text call); "test" makes the next call a sound test.
     */
    private fun way(c: Context): String = prefs(c).getString("way", "line") ?: "line"

    /** "calls way line|linecall|bixby|test" — "bixby" lets a test call show (in the saved reports) how Bixby's voice gets in. */
    fun setWay(c: Context, arg: String): String {
        val w = arg.trim().lowercase().replace(Regex("\\s+"), " ")
        if (w == "phone on" || w == "phone off") {
            prefs(c).edit().putBoolean("phoneLine", w == "phone on").apply()
            return if (w == "phone on") "Phone (SIM) calls: XARVIS answers them on its own line."
            else "Phone (SIM) calls: XARVIS doesn't pick up — her 3rd call wakes Rex with the alarm."
        }
        if (w !in setOf("line", "linecall", "bixby", "test")) return "Answering way is ${way(c)} — say \"calls way line\", \"calls way linecall\", \"calls way bixby\", \"calls way test\" or \"calls way phone on|off\"."
        prefs(c).edit().putString("way", w).apply()
        return when (w) {
            "bixby" -> "Next calls: Bixby text call first (XARVIS's own line stays ready; reports are saved during the call)."
            "test" -> "The next phone call XARVIS answers is a sound test: it says एक, दो, तीन, चार — each another way into the call — then hangs up. Once."
            "linecall" -> "Next calls: XARVIS's own line first, its voice sent as call sound."
            else -> "Next calls: XARVIS's own line first."
        }
    }

    /**
     * The phone's own microphone while XARVIS holds a phone call on its line: muted, as Samsung's Bixby text call has
     * Telecom do (12 Dec, its audio history) — the caller hears XARVIS, not the room. It is Android-wide (every app's
     * recording, the wake word too), so XARVIS always switches it back on, and [micSafety] does after a crash.
     */
    private fun micMute(c: Context, on: Boolean): String {
        val am = c.getSystemService(AudioManager::class.java)
        runCatching { am.isMicrophoneMute = on }
        val now = runCatching { am.isMicrophoneMute }.getOrDefault(!on)
        prefs(c).edit().putBoolean("micMuted", now).apply()
        return "mic ${if (now) "muted" else "on"}${if (now != on) " (Android refused)" else ""}"
    }

    @Volatile private var micChecked = false

    /** Once per start of XARVIS: a microphone an unfinished call left muted (see [micMute]) is switched back on. */
    private fun micSafety(c: Context) {
        if (micChecked) return
        micChecked = true
        if (!busy && prefs(c).getBoolean("micMuted", false)) log(c, "the mic was left muted by an unfinished call: ${micMute(c, false)}")
    }

    // ---- Android's audio reports through the shell helper (12 Dec, test 10: XARVIS's voice played to the telephony
    // device, Android said 100% played, the caller heard silence — the reports show which output and mode each sound
    // used, and how Samsung's Bixby text call does it) ----

    private val REPORTS = linkedMapOf("policy" to "media.audio_policy", "flinger" to "media.audio_flinger", "audio" to "audio",
        "log" to ShellAudioService.AUDIO_LOG, "telecom" to "telecom")

    private fun dumpDir(c: Context) = java.io.File(c.filesDir, "keeper-dumps").apply { mkdirs() }

    private fun savedDumps(c: Context): List<java.io.File> = dumpDir(c).listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()

    /** Saves the audio reports now (during a call); the newest 24 files are kept. */
    private suspend fun saveDumps(c: Context, tag: String) {
        if (!ShellLink.allowed()) return
        val stamp = java.text.SimpleDateFormat("HHmmss", Locale.US).format(java.util.Date())
        val saved = ArrayList<String>()
        for ((short, service) in REPORTS) {
            if (short == "telecom") continue
            val text = ShellLink.dump(c, service)
            val f = java.io.File(dumpDir(c), "$stamp-$tag-$short.txt")
            runCatching { f.writeText(text); saved += "$short ${text.length / 1024} KB" }
        }
        savedDumps(c).drop(32).forEach { it.delete() }
        log(c, "reports saved ($tag): ${saved.joinToString()}")
    }

    /** "calls dumps": the saved reports, newest first. */
    fun dumpsList(c: Context): String {
        val files = savedDumps(c)
        if (files.isEmpty()) return "No saved reports yet (XARVIS saves them a few seconds into each call it answers)."
        return files.mapIndexed { i, f -> "${i + 1}. ${f.name} (${f.length() / 1024} KB)" }.joinToString("\n")
    }

    /**
     * "calls dump policy|flinger|audio|log|telecom [filter]" reads a report now; "calls dump N [filter]" a saved one;
     * "calls dump apk <package> <regex>" the matching strings in an app's code (read on the phone by the helper).
     */
    suspend fun dumpCmd(c: Context, arg: String): String {
        val what = arg.trim().substringBefore(' ').lowercase()
        val filter = arg.trim().substringAfter(' ', "").trim()
        val n = what.toIntOrNull()
        return when {
            what == "apk" -> {
                if (!ShellLink.allowed()) return "🔌 ${ShellLink.state(c)} — reading an app's code needs the shell helper."
                if (filter.isBlank()) return "Which app? \"calls dump apk <package> <regex>\"."
                "📦 " + ShellLink.dump(c, "apk $filter").take(48_000)
            }
            n != null -> {
                val f = savedDumps(c).getOrNull(n - 1) ?: return "No saved report #$n — see \"calls dumps\"."
                "📄 ${f.name}: " + KeeperLogic.grep(f.readText(), filter)
            }
            what in REPORTS -> {
                if (!ShellLink.allowed()) return "🔌 ${ShellLink.state(c)} — the reports need the shell helper."
                "📄 ${REPORTS.getValue(what)} now: " + KeeperLogic.grep(ShellLink.dump(c, REPORTS.getValue(what)), filter)
            }
            else -> "Which report? policy, flinger, audio, log or telecom (read now), a saved one's number (see \"calls dumps\"), or apk <package> <regex>."
        }
    }

    /**
     * "calls route": where Android puts XARVIS's call voice when it's aimed at the telephony device — no call needed (the
     * helper tries it in normal and in call-redirect mode for a second or two, never plays a sound). Saved with the
     * audio processes' log lines from those seconds as a report ("route").
     */
    suspend fun routeTest(c: Context): String {
        if (!ShellLink.allowed()) return "🔌 ${ShellLink.state(c)} — the routing test needs the shell helper."
        if (inCall(c)) return "A call is on — the routing test runs with the phone idle."
        val text = ShellLink.routeTest(c)
        val stamp = java.text.SimpleDateFormat("HHmmss", Locale.US).format(java.util.Date())
        runCatching { java.io.File(dumpDir(c), "$stamp-route-log.txt").writeText(text) }
        savedDumps(c).drop(32).forEach { it.delete() }
        val head = text.substringBefore("--- audio log ---").trim()
        val log = text.substringAfter("--- audio log ---", "")
        return "🧭 $head\n(audio log ${log.length / 1024} KB, saved: \"calls dumps\", then \"calls dump 1 <word>\")\n" +
            KeeperLogic.grep(log, "AudioTrack|AudioFlinger|AudioPolicy|APM|denied|error|fail|TELEPHONY|INCALL|createTrack|getOutputForAttr|restore|== pid", around = 0, max = 24_000)
    }

    /** A WAV file (as TextToSpeech writes it) as samples at the line's rate; null if it isn't one. */
    private fun pcmOf(f: java.io.File): ShortArray? = runCatching {
        KeeperLogic.wavPcm(f.readBytes())?.let { (pcm, rate) -> KeeperLogic.resample(pcm, rate, ShellLink.RATE) }
    }.getOrNull()

    /**
     * Answers and holds the call on XARVIS's own line: its Hindi voice straight into the call, her voice straight off
     * it — no loudspeaker, no Bixby. true once the call was picked up (whatever came after); false if the call wasn't
     * touched, so the other ways get their turn.
     */
    private suspend fun lineCall(c: Context, hands: HandsBridge.Hands, p: KeeperLogic.Person, app: String): Boolean {
        val voip = app != "phone" && app != "test"
        val mode = if (voip) ShellAudioService.VOIP else ShellAudioService.PSTN
        if (ShellLink.connect(c) == null) { log(c, "line: the shell helper didn't start (${ShellLink.state(c)})"); return false }
        val (engine, _) = pickVoice(c)
        val roman = engine.isEmpty()
        val voice = prefs(c).getString("voiceName", null)
        val lines = KeeperLogic.Lines(p.address, roman)
        val tts = Tts(c, engine.ifEmpty { null }, roman, voice, loud = false)
        try {
            val greeting = greetingCache(c, lines.greeting, engine, voice).takeIf { it.length() > 2_000 }?.let { pcmOf(it) }
                ?: tts.prepare(lines.greeting)?.let { f -> pcmOf(f).also { f.delete() } }
            if (greeting == null) { log(c, "line: no voice to greet her with"); return false }
            // An app call's microphone must start on XARVIS's line, so that line opens before the call is picked up.
            if (voip) {
                val opened = ShellLink.open(c, mode)
                log(c, "line (app call), before answering: $opened")
                if (!opened.startsWith("voice in: ok")) return false
            }
            val how = when {
                !voip && ShellLink.answer(c).startsWith("ok") && waitInCall(c, 6_000) -> "Android's call service (shell)"
                inCall(c) -> "Android's call service (shell, slowly)"
                else -> answer(c, hands, p.name, app)
            }
            if (how == null) {
                log(c, "couldn't pick up — waking Rex")
                wakeRex(c, p.name, "${p.name} called $THRESHOLD times and I couldn't pick up — please call back.")
                counter.clear(p.name)
                return true
            }
            log(c, "answered: $how")
            lastAnswered = System.currentTimeMillis()
            if (voip) {
                // Which microphone source the app records with decides whether XARVIS's voice reaches her (it must be
                // "voice communication", 7): logged for the first real app call.
                delay(1_500)
                log(c, "recording now: ${runCatching { c.getSystemService(AudioManager::class.java).activeRecordingConfigurations.joinToString { "source ${it.clientAudioSource}" } }.getOrDefault("?")}")
                scope.launch { delay(1_500); saveDumps(c, "app") }
            } else {
                delay(500)
                if (way(c) == "test") { soundTest(c, tts); endLine(c, voip); return true }
                // 12 Dec: the call-redirection track ([mode]) played unheard; Android's in-call music output reaches her.
                val music = if (way(c) == "linecall") ShellAudioService.MUSIC_CALL else ShellAudioService.MUSIC
                val opened = ShellLink.open(c, music)
                log(c, "line (phone call): $opened")
                if (!opened.startsWith("voice in: ok")) {
                    endLine(c, voip)
                    wakeRex(c, p.name, "${p.name} called $THRESHOLD times. I picked up but couldn't speak into the call ($opened) — please call her.")
                    return true
                }
                log(c, "line: ${micMute(c, true)}")
                scope.launch { delay(2_000); saveDumps(c, "line") } // while the greeting plays
            }
            lineTalk(c, p, lines, tts, greeting, voip)
            return true
        } finally {
            if (prefs(c).getBoolean("micMuted", false)) log(c, "line: ${micMute(c, false)}")
            log(c, "line: ${ShellLink.close(c)}")
            tts.close()
        }
    }

    /**
     * "calls way test" (once): which way gets XARVIS's voice into a phone call — the caller says which words came
     * through. एक: Android's in-call music output as media (Bixby text call's way), the phone's mic on; दो: the same with
     * the mic muted (as Bixby's call has it); तीन: the same output asked for as call sound, mic muted; चार: Android's
     * call-screen mode with the call-redirection track (12 Dec: in IN_CALL and in call-redirect mode it was unheard).
     * Audio reports are saved during each word, and how loud the caller's side was is logged (whether XARVIS hears her
     * that way); the call's own mode and the mic come back at the end.
     */
    private suspend fun soundTest(c: Context, tts: Tts) {
        prefs(c).edit().putString("way", "line").apply()
        suspend fun phase(n: Int, word: String, line: Int, mute: Boolean, mode: Int? = null) {
            if (!inCall(c)) return
            if (mode != null) log(c, "test $n: ${ShellLink.setMode(c, mode)}")
            log(c, "test $n line: ${ShellLink.open(c, line)}; ${micMute(c, mute)}")
            val pcm = tts.prepare("$word। $word। $word।")?.let { f -> pcmOf(f).also { f.delete() } }
            if (pcm == null) { log(c, "test $n: no voice for \"$word\""); return }
            scope.launch { delay(800); saveDumps(c, "t$n") }
            log(c, "test $n said \"$word\": ${ShellLink.speak(c, pcm)}")
            delay(2_500)
            val heard = ShellLink.hear(c, ShellLink.RATE * 8)
            log(c, "test $n heard ${heard.size * 1000 / ShellLink.RATE} ms of her side, peak ${KeeperLogic.peak(heard)}")
        }
        try {
            phase(1, "एक", ShellAudioService.MUSIC, mute = false)
            phase(2, "दो", ShellAudioService.MUSIC, mute = true)
            phase(3, "तीन", ShellAudioService.MUSIC_CALL, mute = true)
            phase(4, "चार", ShellAudioService.PSTN, mute = false, mode = ShellAudioService.MODE_CALL_SCREENING)
        } finally {
            log(c, "test end: ${micMute(c, false)}; ${ShellLink.setMode(c, ShellAudioService.MODE_NORMAL)}")
        }
    }

    private suspend fun endLine(c: Context, voip: Boolean) {
        if (!inCall(c)) return
        if (!voip) { val r = ShellLink.endCall(c); log(c, "hang up: $r"); delay(800) }
        if (inCall(c)) hangUp(c)
    }

    private class LineHeard(val pcm: ShortArray, val ear: KeeperLogic.Ear, val ended: Boolean)

    /** Her next turn, read off the line every 100 ms until KeeperLogic.Ear says she's done (or the call ended). */
    private suspend fun hearTurn(c: Context): LineHeard {
        val ear = KeeperLogic.Ear()
        val parts = ArrayList<ShortArray>()
        var last = System.currentTimeMillis()
        while (true) {
            delay(100)
            val chunk = ShellLink.hear(c)
            parts += chunk
            val now = System.currentTimeMillis()
            val done = ear.add(KeeperLogic.peak(chunk), (now - last).toInt())
            last = now
            if (!inCall(c)) return LineHeard(join(parts), ear, ended = true)
            if (done) return LineHeard(join(parts), ear, ended = false)
        }
    }

    private fun join(parts: List<ShortArray>): ShortArray {
        val out = ShortArray(parts.sumOf { it.size })
        var at = 0
        parts.forEach { it.copyInto(out, at); at += it.size }
        return out
    }

    /** The conversation on the line: greeting, then up to MAX_TURNS of hers, the brain if online, else the script. */
    private suspend fun lineTalk(c: Context, p: KeeperLogic.Person, lines: KeeperLogic.Lines, tts: Tts, greeting: ShortArray, voip: Boolean) {
        val brain = com.xarvis.ai.llm.CloudLlm(c)
        suspend fun sayPcm(pcm: ShortArray, what: String) {
            log(c, "said \"${what.take(40)}…\": ${ShellLink.speak(c, pcm)}")
            ShellLink.flush(c) // what came in while XARVIS spoke
        }
        suspend fun say(text: String) {
            val pcm = tts.prepare(text)?.let { f -> pcmOf(f).also { f.delete() } }
            if (pcm == null) log(c, "voice: couldn't make \"${text.take(40)}\"") else sayPcm(pcm, text)
        }
        val clips = ArrayList<ShortArray>()
        val history = StringBuilder("XARVIS: ${lines.greeting}\n")
        sayPcm(greeting, lines.greeting)
        var unclear = 0
        var answered = 0
        for (turn in 1..MAX_TURNS) {
            val heard = hearTurn(c)
            log(c, "turn $turn: heard ${heard.ear.ms} ms, peak ${heard.ear.peak}, spoke ${heard.ear.spoke}${if (heard.ended) ", call ended" else ""}")
            if (heard.ear.spoke) clips += heard.pcm
            if (heard.ended) {
                if (clips.isEmpty()) hungUp(c, p) else afterCall(c, p, clips, brain)
                return
            }
            if (!heard.ear.spoke) {
                unclear++
                if (unclear >= 2) {
                    say(lines.unheard)
                    endLine(c, voip)
                    wakeRex(c, p.name, "${p.name} called $THRESHOLD times. I answered on my own line but couldn't hear her.")
                    return
                }
                say(lines.sorry)
                continue
            }
            answered++
            val t = if (online(c)) withTimeoutOrNull(9_000) {
                val wav = wav(KeeperLogic.pcmBytes(KeeperLogic.halve(heard.pcm)), ShellLink.RATE / 2)
                scope.async {
                    runCatching {
                        brain.quickWithAudio(
                            KeeperLogic.systemPrompt(p.name, p.address, lines.roman),
                            "The call so far:\n$history\nThe attached audio is what she just said. Answer with the JSON only.",
                            Base64.encodeToString(wav, Base64.NO_WRAP), "audio/wav", 400,
                        )
                    }.getOrNull()
                }.await()
            }?.text?.let { KeeperLogic.parseTurn(it) }?.takeIf { it.say.isNotBlank() } else null
            if (t == null) {
                // No brain (a phone call cuts the S22's mobile data): the script now, her recording understood after the call.
                val s = KeeperLogic.lineScript(answered, lines)
                log(c, "turn $turn: no brain (${if (online(c)) "too slow" else "offline"}) — script: ${s.intent}")
                say(s.say)
                if (s.intent == "message") { endLine(c, voip); afterCall(c, p, clips, brain); return }
                continue
            }
            log(c, "turn $turn: she said \"${t.heard.take(150)}\" → ${t.intent} ${t.message.take(120)}")
            history.append("Caller: ${t.heard.ifBlank { "(spoke)" }}\nXARVIS: ${t.say}\n")
            say(t.say)
            when (t.intent) {
                "emergency" -> { endLine(c, voip); wakeRex(c, p.name, "🚨 ${p.name} says it's urgent: ${t.message.ifBlank { "please call her now" }}"); return }
                "message" -> { endLine(c, voip); keepMessage(c, p.name, t.message.ifBlank { "she asked you to call back" }); return }
                "bye" -> { endLine(c, voip); keepMessage(c, p.name, t.message.ifBlank { "she called $THRESHOLD times; no message" }); return }
            }
        }
        say(lines.bye)
        endLine(c, voip)
        afterCall(c, p, clips, brain)
    }

    /**
     * After a call the brain couldn't follow live: everything she said goes to the brain as soon as the phone is online
     * again (a phone call's end gives the S22 its data back within seconds), and decides between Rex's alarm and a
     * message. No answer within ~2 minutes → the alarm (when in doubt, wake Rex). Her voice is kept on the phone too.
     */
    private fun afterCall(c: Context, p: KeeperLogic.Person, clips: List<ShortArray>, brain: com.xarvis.ai.llm.CloudLlm) {
        val wav = wav(KeeperLogic.pcmBytes(KeeperLogic.halve(KeeperLogic.joinClips(clips, ShellLink.RATE))), ShellLink.RATE / 2)
        runCatching {
            val dir = java.io.File(c.filesDir, "keeper-voice").apply { mkdirs() }
            java.io.File(dir, "${System.currentTimeMillis()}-${p.name.filter { it.isLetterOrDigit() }}.wav").writeBytes(wav)
            dir.listFiles()?.sortedByDescending { it.name }?.drop(5)?.forEach { it.delete() }
        }
        log(c, "after the call: her ${clips.sumOf { it.size } / ShellLink.RATE} s of voice goes to the brain when online")
        scope.launch {
            val t0 = System.currentTimeMillis()
            while (!online(c) && System.currentTimeMillis() - t0 < 90_000) delay(1_000)
            val q = if (!online(c)) null else withTimeoutOrNull(40_000) {
                runCatching {
                    brain.quickWithAudio(KeeperLogic.afterCallPrompt(p.name), "Her recording is attached. Answer with the JSON only.",
                        Base64.encodeToString(wav, Base64.NO_WRAP), "audio/wav", 400)
                }.getOrNull()
            }
            val t = q?.text?.let { KeeperLogic.parseTurn(it) }
            log(c, "after the call: ${q?.model?.ifEmpty { null } ?: "no brain"} → ${t?.intent} \"${t?.heard?.take(150)}\" ${t?.message?.take(120)}")
            when {
                t == null -> wakeRex(c, p.name, "${p.name} called $THRESHOLD times and left a voice message I couldn't understand (no internet) — please call her.")
                t.intent == "emergency" -> wakeRex(c, p.name, "🚨 ${p.name}: ${t.message.ifBlank { t.heard }.ifBlank { "she sounded urgent — please call her now" }}")
                else -> keepMessage(c, p.name, t.message.ifBlank { t.heard }.ifBlank { "she called $THRESHOLD times; no clear message" })
            }
        }
    }

    // ---- Bixby text call: XARVIS types, Bixby's voice says it into the call, her words come up as text ----

    /**
     * Answers with Samsung's Bixby text call and holds the conversation by typing; true once the call was picked up
     * (whatever came after), false if it never was — then the other ways of answering get their turn.
     */
    private suspend fun textCall(c: Context, hands: HandsBridge.Hands, p: KeeperLogic.Person, button: KeeperLogic.El): Boolean {
        val brain = com.xarvis.ai.llm.CloudLlm(c)
        scope.launch { runCatching { brain.warmUp() } }
        if (!ringingScreenInFront(c, hands)) delay(1_000)
        if (!ringingScreenInFront(c, hands)) { log(c, "text call: no ringing call screen in front (${frontPkg(hands)})"); return false }
        log(c, "text call: pressed '${button.t}' (${hands.pressExact(button.t, false)})")
        if (!waitInCall(c, 1_500)) {
            // 12 Dec test 8: the screen then says "The call will be answered automatically to ask the reason for the
            // call" and Bixby's own circle, in the middle, wants a swipe ("Swipe to continue").
            val s = hands.screenElements(60)
            log(c, "text call: not picked up yet — screen: ${s.take(2500)}")
            val (w, h) = screenSize(c)
            for ((tx, ty) in listOf(0.92f to -0.12f, 0.5f to -0.3f)) { // to the right (as its label says), then up
                val circle = KeeperLogic.answerCircle(KeeperLogic.elements(hands.screenElements(60))) ?: break
                if (inCall(c) || !ringingScreenInFront(c, hands) || frontPkg(hands) !in KeeperLogic.CALL_SCREENS) break
                hands.gesture("swipe", circle.x.toFloat(), circle.y.toFloat(), w * tx, circle.y + h * ty, 400)
                log(c, "text call: swiped '${circle.t.substringBefore(',')}' at ${circle.x},${circle.y} towards ${(tx * 100).toInt()}%")
                if (waitInCall(c, 2_000)) break
            }
            if (!waitInCall(c, 1_000)) return false
        }
        lastAnswered = System.currentTimeMillis()
        log(c, "answered: Bixby text call")
        // While Bixby speaks its opening words and XARVIS's first message: how its voice gets into the call.
        if (ShellLink.allowed()) scope.launch { delay(2_500); saveDumps(c, "bixby"); delay(6_000); saveDumps(c, "bixby2") }
        var box = waitForBox(c, hands, 12_000)
        if (box == null && inCall(c)) {
            // Picked up as a plain call: switch it to a text call if the screen has that button.
            val sw = KeeperLogic.textCallButton(KeeperLogic.elements(hands.screenElements(120)))
            log(c, "text call: no text box — switching: ${sw?.let { "'${it.t}' (${hands.pressExact(it.t, false)})" } ?: "no such button"}")
            if (sw != null) box = waitForBox(c, hands, 8_000)
        }
        log(c, "text call screen: ${hands.screenElements(120).take(3000)}")
        if (box == null) {
            if (!inCall(c)) { hungUp(c, p); return true }
            hangUp(c)
            wakeRex(c, p.name, "${p.name} called $THRESHOLD times. I picked up, but Bixby text call didn't open — please call her.")
            return true
        }
        // Let Bixby's own opening words settle, then note what's on screen: only new words count as hers.
        delay(1_500)
        val seen = HashSet<String>()
        KeeperLogic.elements(hands.screenElements(150)).forEach { seen += KeeperLogic.norm(it.t) }
        val sent = ArrayList<String>()
        suspend fun type(text: String): Boolean {
            val b = KeeperLogic.replyBox(KeeperLogic.elements(hands.screenElements(150)))
                ?: return false.also { log(c, "text call: the text box is gone") }
            val put = hands.setField(b.x, b.y, text)
            delay(300)
            val btn = KeeperLogic.sendButton(KeeperLogic.elements(hands.screenElements(150)), b)
            var how = when {
                btn == null -> "no Send button"
                btn.t.isNotBlank() && hands.pressExact(btn.t, true) -> "pressed '${btn.t}'"
                else -> { hands.gesture("tap", btn.x.toFloat(), btn.y.toFloat(), 0f, 0f, 60); "tapped ${btn.x},${btn.y}" }
            }
            // 12 Dec test 9: the first message stayed in the box for 48 s while Bixby was still speaking its own words;
            // the next one went at once. So Send is pressed again (each second, up to 15 s) until the box is empty.
            var again = 0
            delay(700)
            while (inCall(c) && again < 15 && KeeperLogic.stillInBox(KeeperLogic.replyBox(KeeperLogic.elements(hands.screenElements(150))), text)) {
                again++
                KeeperLogic.sendButton(KeeperLogic.elements(hands.screenElements(150)), b)?.let { bt ->
                    if (bt.t.isNotBlank()) hands.pressExact(bt.t, true) else hands.gesture("tap", bt.x.toFloat(), bt.y.toFloat(), 0f, 0f, 60)
                }
                delay(1_000)
            }
            if (again > 0) how += "; pressed again ×$again"
            if (KeeperLogic.stillInBox(KeeperLogic.replyBox(KeeperLogic.elements(hands.screenElements(150))), text)) {
                how += "; STILL in the box, Enter (${hands.typeText("", true)})"
            }
            sent += text
            log(c, "text call: typed \"${text.take(50)}…\" (box $put, $how)")
            return put
        }
        suspend fun finish(last: String) {
            if (inCall(c)) { type(last); delay(KeeperLogic.speakMs(last)) }
            hangUp(c)
        }
        val parts = KeeperLogic.textGreeting(p.address)
        parts.forEach { type(it) }
        val greeting = parts.joinToString(" ")
        delay(1_000)
        log(c, "text call: screen after the greeting: ${hands.screenElements(120).take(2500)}")
        var speaking = KeeperLogic.speakMs(parts.last())
        val history = StringBuilder("XARVIS: $greeting\n")
        var unclear = 0
        val said = ArrayList<String>()
        log(c, "network: ${if (online(c)) "online" else "none (a phone call cuts the S22's mobile data) — the script answers"}")
        for (turn in 1..MAX_TURNS) {
            var words = awaitCaller(c, hands, seen, sent, speaking + 15_000)
            val first = words
            if (first != null && KeeperLogic.onlyHello(first) && inCall(c)) {
                log(c, "turn $turn: \"$first\" — only a hello, listening on")
                val more = awaitCaller(c, hands, seen, sent, 12_000)
                if (more != null) words = "$first $more"
            }
            if (!inCall(c)) {
                words?.let { log(c, "turn $turn: her last words on screen: \"${it.take(200)}\""); said += it }
                val all = said.joinToString(" / ")
                when {
                    said.isEmpty() || said.all { KeeperLogic.onlyHello(it) } -> hungUp(c, p)
                    KeeperLogic.soundsUrgent(all) -> wakeRex(c, p.name, "🚨 ${p.name} hung up after saying: \"${all.take(200)}\"")
                    else -> keepMessage(c, p.name, "her words (Bixby's speech-to-text): \"${all.take(300)}\"")
                }
                return true
            }
            if (words == null && said.any { !KeeperLogic.onlyHello(it) }) {
                // She gave her message and said nothing more when asked: goodbye.
                log(c, "turn $turn: nothing more from her")
                finish(KeeperLogic.TEXT_BYE)
                keepMessage(c, p.name, "her words (Bixby's speech-to-text): \"${said.joinToString(" / ").take(300)}\"")
                return true
            }
            if (words == null) {
                unclear++
                log(c, "turn $turn: no words from her on screen: ${hands.screenElements(120).take(2000)}")
                if (unclear >= 2) {
                    finish(KeeperLogic.TEXT_UNCLEAR)
                    wakeRex(c, p.name, "${p.name} called $THRESHOLD times. I answered with Bixby text call but couldn't read her words — please call her.")
                    return true
                }
                type(KeeperLogic.TEXT_SORRY); speaking = KeeperLogic.speakMs(KeeperLogic.TEXT_SORRY)
                continue
            }
            val heard = words ?: ""
            said += heard
            log(c, "turn $turn: on screen \"${heard.take(200)}\"")
            // An urgent word needs no brain; otherwise the brain if the internet is there (7 s at most), else the script.
            val t = (if (KeeperLogic.soundsUrgent(heard) || !online(c)) null else {
                val ask = scope.async {
                    runCatching {
                        brain.quickWithAudio(
                            KeeperLogic.textCallPrompt(p.name, p.address),
                            "The call so far:\n$history\nHer words just now, from the call's speech-to-text: \"$heard\"\nAnswer with the JSON only.",
                            null, null, 400,
                        )
                    }.getOrNull()
                }
                val q = withTimeoutOrNull(7_000) { ask.await() }
                log(c, "brain: ${q?.model?.ifEmpty { "no answer" } ?: "no answer in 7 s"} — ${q?.notes?.take(300).orEmpty()}")
                q?.text?.let { KeeperLogic.parseTurn(it) }?.takeIf { it.say.isNotBlank() }
            }) ?: KeeperLogic.scriptedTurn(heard, said.size).also { log(c, "turn $turn: the script answers (${it.intent})") }
            log(c, "turn $turn: → ${t.intent} ${t.message.take(120)}")
            history.append("Caller: $heard\nXARVIS: ${t.say}\n")
            val all = said.joinToString(" / ")
            when (t.intent) {
                "emergency" -> { finish(t.say); wakeRex(c, p.name, "🚨 ${p.name} says it's urgent: \"${all.take(200)}\"${t.message.takeIf { it.isNotBlank() && it != heard }?.let { " ($it)" }.orEmpty()}"); return true }
                "message", "bye" -> { finish(t.say); keepMessage(c, p.name, "${t.message.takeIf { it.isNotBlank() && it != heard }?.let { "$it — " }.orEmpty()}her words (Bixby's speech-to-text): \"${all.take(300)}\""); return true }
                else -> { type(t.say); speaking = KeeperLogic.speakMs(t.say) }
            }
        }
        finish(KeeperLogic.TEXT_BYE)
        keepMessage(c, p.name, "she talked with me; her words (Bixby's speech-to-text): \"${said.joinToString(" / ").take(300)}\"")
        return true
    }

    /** Whether the phone has working internet now (12 Dec test 9: none during a phone call on the S22). */
    private fun online(c: Context): Boolean = runCatching {
        val cm = c.getSystemService(android.net.ConnectivityManager::class.java)
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)

    private suspend fun waitForBox(c: Context, hands: HandsBridge.Hands, ms: Long): KeeperLogic.El? {
        val t0 = System.currentTimeMillis()
        while (System.currentTimeMillis() - t0 < ms && inCall(c)) {
            KeeperLogic.replyBox(KeeperLogic.elements(hands.screenElements(120)))?.let { return it }
            delay(500)
        }
        return null
    }

    /**
     * Her words on the text-call screen once they stop changing for 2 s (Bixby may write them out as she speaks);
     * null if none came within [ms]. What's returned joins [seen], so it isn't read twice.
     */
    private suspend fun awaitCaller(c: Context, hands: HandsBridge.Hands, seen: MutableSet<String>, sent: List<String>, ms: Long): String? {
        val t0 = System.currentTimeMillis()
        var pending = emptyList<String>()
        var since = t0
        while (System.currentTimeMillis() - t0 < ms && inCall(c)) {
            val fresh = KeeperLogic.callerLines(KeeperLogic.elements(hands.screenElements(150)), seen, sent)
            val now = System.currentTimeMillis()
            if (fresh != pending) { pending = fresh; since = now }
            else if (fresh.isNotEmpty() && now - since >= 2_000) break
            delay(500)
        }
        if (pending.isEmpty()) return null
        pending.forEach { seen += KeeperLogic.norm(it) }
        return pending.joinToString(" ")
    }

    /** She ended the call before XARVIS had a clear message: when in doubt, wake Rex. */
    private fun hungUp(c: Context, p: KeeperLogic.Person) {
        log(c, "the call ended — she hung up")
        wakeRex(c, p.name, "${p.name} called $THRESHOLD times, spoke with me and hung up before leaving a clear message — please call her.")
    }

    /** Turns the screen on (the call screen's End button can't be pressed while it's dark). */
    @Suppress("DEPRECATION") // SCREEN_BRIGHT + ACQUIRE_CAUSES_WAKEUP still wake the screen on Android 13
    private fun wakeScreen(c: Context) = runCatching {
        val pm = c.getSystemService(android.os.PowerManager::class.java)
        if (!pm.isInteractive) {
            pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "xarvis:keeper")
                .acquire(5_000)
        }
    }

    private suspend fun hangUp(c: Context) {
        delay(600)
        if (!inCall(c)) { log(c, "hang up: the call had already ended"); return }
        wakeScreen(c)
        delay(600)
        val h = HandsBridge.service ?: return
        val r = h.pressAnywhere(listOf("End call", "End", "Hang up", "Leave"))
        log(c, "hang up: ${r ?: "button not found"}")
    }

    // ---- listening ----

    private class Heard(val wav: ByteArray, val ms: Int, val peak: Int, val silenced: Boolean, val source: String, val deaf: Boolean = false)

    /**
     * Which microphone "source" to ask for. On 12 Dec the plain MIC gave pure silence during the call
     * (isClientSilenced). Android lets an accessibility service capture during a call when its UI counts as on top
     * and it asks for VOICE_RECOGNITION (or HOTWORD), so that comes first; the rest are tried in turn if Android
     * silences one, and the one that works is kept for the rest of the call.
     */
    private val SOURCES = listOf(
        MediaRecorder.AudioSource.VOICE_RECOGNITION to "voice-recognition",
        MediaRecorder.AudioSource.UNPROCESSED to "unprocessed",
        MediaRecorder.AudioSource.MIC to "mic",
        MediaRecorder.AudioSource.CAMCORDER to "camcorder",
        MediaRecorder.AudioSource.VOICE_COMMUNICATION to "voice-communication",
    )
    @Volatile private var goodSource: Int? = null

    /** Records until 1.3 s of quiet after speech (or 10 s); 16 kHz mono WAV. */
    private suspend fun listen(c: Context): Heard {
        val order = SOURCES.sortedBy { if (it.first == goodSource) 0 else 1 }
        var last: Heard? = null
        for ((src, name) in order) {
            val h = capture(c, src, name)
            if (!h.deaf) { goodSource = src; return h }
            log(c, "mic $name: silenced by Android — trying the next")
            last = h
        }
        return last ?: Heard(ByteArray(0), 0, 0, true, "none")
    }

    @SuppressLint("MissingPermission")
    private suspend fun capture(c: Context, source: Int, name: String): Heard = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val rate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(3200)
        val rec = runCatching { AudioRecord(source, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf * 2) }.getOrNull()
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec?.release() }
            return@withContext Heard(ByteArray(0), 0, 0, false, name, deaf = true)
        }
        var silenced = false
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
        var deaf = false
        try {
            rec.startRecording()
            while (ms < 10_000) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) break
                var loud = 0
                for (i in 0 until n) { val v = kotlin.math.abs(buf[i].toInt()); if (v > loud) loud = v; pcm.write(buf[i].toInt() and 0xff); pcm.write(buf[i].toInt() shr 8 and 0xff) }
                if (loud > peak) peak = loud
                ms += n * 1000 / rate
                // A real microphone in a room is never exactly zero; zeros (or Android's own flag) mean silenced.
                if (ms >= 700 && !spoke && (silenced || peak == 0)) { deaf = true; break }
                if (loud > 900) { spoke = true; quietMs = 0 } else quietMs += n * 1000 / rate
                if (spoke && quietMs >= 1_300) break
                if (!spoke && ms >= 7_000) break
            }
        } finally {
            runCatching { rec.stop() }
            if (cb != null && android.os.Build.VERSION.SDK_INT >= 29) runCatching { rec.unregisterAudioRecordingCallback(cb) }
            rec.release()
        }
        // Sent at 8 kHz: a phone call carries nothing above ~3.4 kHz, and the upload is half as big.
        val raw = pcm.toByteArray()
        val half = KeeperLogic.halve(ShortArray(raw.size / 2) { i -> ((raw[2 * i].toInt() and 0xff) or (raw[2 * i + 1].toInt() shl 8)).toShort() })
        val out = ByteArray(half.size * 2)
        half.forEachIndexed { i, v -> out[2 * i] = (v.toInt() and 0xff).toByte(); out[2 * i + 1] = (v.toInt() shr 8 and 0xff).toByte() }
        Heard(wav(out, rate / 2), ms, peak, silenced, name, deaf)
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
    private val HINDI = Locale("hi", "IN")

    /** Her greeting's sound file for this voice, kept on the phone so the 3rd call is picked up and greeted at once. */
    private fun greetingCache(c: Context, text: String, engine: String, voice: String?): java.io.File =
        java.io.File(c.filesDir, "keeper-greeting-${Integer.toHexString("$text|$engine|${voice.orEmpty()}".hashCode())}.wav")

    private val preparing = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Makes [p]'s greeting file ahead of time (on her 1st or 2nd ring, or after "calls voice"), quietly. */
    private suspend fun prepareGreeting(c: Context, p: KeeperLogic.Person) {
        val key = p.name.lowercase()
        val now = System.currentTimeMillis()
        if (now - (preparing[key] ?: 0L) < 60_000L) return
        preparing[key] = now
        val (engine, _) = pickVoice(c)
        val roman = engine.isEmpty()
        val voice = prefs(c).getString("voiceName", null)
        val lines = KeeperLogic.Lines(p.address, roman)
        val f = greetingCache(c, lines.greeting, engine, voice)
        if (f.length() > 2_000) return
        val tts = Tts(c, engine.ifEmpty { null }, roman, voice)
        try {
            val made = tts.prepare(lines.greeting) ?: return
            made.copyTo(f, overwrite = true)
            made.delete()
            log(c, "greeting ready for ${p.name} (${f.length() / 1000} kB)")
        } finally {
            tts.close()
        }
    }

    /** Opens a TextToSpeech on [engine] (null = the phone's default); null if it doesn't start in 6 s. */
    private suspend fun openEngine(c: Context, engine: String?): TextToSpeech? {
        var status: Int? = null
        val t = if (engine == null) TextToSpeech(c.applicationContext) { status = it }
            else TextToSpeech(c.applicationContext, { status = it }, engine)
        withTimeoutOrNull(6_000) { while (status == null) delay(100) }
        if (status != TextToSpeech.SUCCESS) { runCatching { t.shutdown() }; return null }
        return t
    }

    /** Writes [text] with [t] to a scratch file (nothing is played); the file's bytes, empty if the engine couldn't. */
    private suspend fun testWav(c: Context, t: TextToSpeech, text: String): ByteArray {
        val f = java.io.File(c.cacheDir, "keeper-test.wav")
        f.delete()
        val done = kotlinx.coroutines.CompletableDeferred<Boolean>()
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { done.complete(true) }
            @Deprecated("old API") override fun onError(id: String?) { done.complete(false) }
        })
        if (t.synthesizeToFile(text, Bundle(), f, "keeper-test") != TextToSpeech.SUCCESS) return ByteArray(0)
        withTimeoutOrNull(10_000) { done.await() }
        return (runCatching { f.readBytes() }.getOrNull() ?: ByteArray(0)).also { f.delete() }
    }

    /**
     * XARVIS speaks as a man ("bol raha hoon"), and Android doesn't say which voices are male. So each installed
     * Hindi voice of [engine] writes the same sentence, its pitch is measured, and the deepest one is kept
     * (prefs "voiceName"). Returns what was measured.
     */
    private suspend fun pickDeepVoice(c: Context, engine: String): String {
        val t = openEngine(c, engine) ?: return "voices: engine doesn't start"
        try {
            t.language = HINDI
            val voices = runCatching { t.voices?.toList() }.getOrNull().orEmpty().filter {
                it.locale.language == "hi" && !it.isNetworkConnectionRequired && "notInstalled" !in it.features.orEmpty()
            }
            val heard = voices.mapNotNull { v ->
                runCatching { t.setVoice(v) }
                val pcm = KeeperLogic.wavPcm(testWav(c, t, "नमस्ते, मैं रेक्स का असिस्टेंट ज़ार्विस बोल रहा हूँ।")) ?: return@mapNotNull null
                val hz = KeeperLogic.pitch(pcm.first, pcm.second)
                if (hz > 0) v.name to hz else null
            }
            val deepest = heard.minByOrNull { it.second }
            prefs(c).edit().putString("voiceName", deepest?.first.orEmpty()).apply()
            return "voices ${heard.joinToString { "${it.first} ${it.second} Hz" }} → ${deepest?.first ?: "default"}"
        } finally {
            runCatching { t.shutdown() }
        }
    }

    /**
     * The voice engine that really speaks Hindi on this phone — Google's first, then the default, then any other —
     * tested by writing a short Hindi sentence to a file. Remembered in prefs ("" = none: calls speak Roman letters,
     * and the next call tests again). Returns the engine and what was found.
     */
    private suspend fun pickVoice(c: Context, force: Boolean = false): Pair<String, String> {
        val saved = prefs(c).getString("voiceEngine", null)
        if (!force && !saved.isNullOrEmpty()) return saved to "remembered"
        val first = openEngine(c, null) ?: return "" to "no voice engine starts"
        val engines = runCatching { first.engines.map { it.name } }.getOrDefault(emptyList())
        val default = runCatching { first.defaultEngine }.getOrNull()
        runCatching { first.shutdown() }
        val order = (listOf("com.google.android.tts") + listOfNotNull(default) + engines).distinct().filter { it in engines }
        val report = StringBuilder("engines ${engines.joinToString()}; ")
        var chosen = ""
        for (e in order) {
            val t = openEngine(c, e)
            if (t == null) { report.append("$e doesn't start; "); continue }
            try {
                val lang = runCatching { t.isLanguageAvailable(HINDI) }.getOrDefault(-99)
                val voices = runCatching { t.voices?.filter { it.locale.language == "hi" }?.map { it.name } }.getOrNull().orEmpty()
                val size = if (lang >= 0) { t.language = HINDI; testWav(c, t, "नमस्ते, मैं ज़ार्विस हूँ।").size.toLong() } else 0L
                report.append("$e: hi-IN=$lang, Hindi voices ${voices.take(8)}, test ${size / 1000} kB; ")
                if (chosen.isEmpty() && size > 8_000) chosen = e
            } finally {
                runCatching { t.shutdown() }
            }
        }
        prefs(c).edit().putString("voiceEngine", chosen).apply()
        return chosen to report.toString()
    }

    /** For a mission ("calls voice"): which engine speaks Hindi here, tested quietly (nothing is played). */
    suspend fun voiceCheck(c: Context): String {
        val (engine, report) = pickVoice(c.applicationContext, force = true)
        val deep = if (engine.isEmpty()) "" else pickDeepVoice(c.applicationContext, engine)
        c.filesDir.listFiles { f -> f.name.startsWith("keeper-greeting-") }?.forEach { it.delete() }
        preparing.clear()
        people(c).forEach { prepareGreeting(c.applicationContext, it) }
        return "🗣 ${if (engine.isEmpty()) "No engine here speaks Hindi — calls use Roman letters with an English voice." else "Hindi voice: $engine."} $report $deep\n${callLine(c)}"
    }

    /**
     * Does this phone have the hidden line that plays sound straight INTO a call (and hears it)? 12 Dec: a call's echo
     * canceller removes XARVIS's voice from the loudspeaker, and Bixby text call speaks only Korean on One UI 5.0.
     * Android's own developer tools (shell, e.g. through Shizuku) may play into the call through a "telephony" device
     * when the phone's audio setup has one: this lists the audio devices and says whether Shizuku is installed.
     */
    fun callLine(c: Context): String = runCatching {
        val am = c.getSystemService(AudioManager::class.java)
        fun list(flag: Int) = am.getDevices(flag).joinToString(", ") { "${it.type}${it.productName?.let { n -> " $n" }.orEmpty()}" }
        val tel = android.media.AudioDeviceInfo.TYPE_TELEPHONY
        val outTel = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type == tel }
        val inTel = am.getDevices(AudioManager.GET_DEVICES_INPUTS).any { it.type == tel }
        val shizuku = runCatching { c.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0).versionName }.getOrNull()
        "📞 Call line: into a call (telephony out) ${if (outTel) "YES" else "no"}, from a call (telephony in) ${if (inTel) "YES" else "no"}; " +
            "Shizuku ${shizuku?.let { "installed ($it)" } ?: "not installed"}.\nOutputs: ${list(AudioManager.GET_DEVICES_OUTPUTS)}\nInputs: ${list(AudioManager.GET_DEVICES_INPUTS)}"
    }.getOrElse { "📞 Call line: couldn't check (${it.message})" }

    /**
     * XARVIS's voice in a call. On 12 Dec, TextToSpeech speaking straight out stopped after about a second once the
     * call was connected (the greeting "took" 1 s instead of 12). So each sentence is first written to a WAV file,
     * then played by our own MediaPlayer (accessibility usage, no audio focus asked), and the log says how much of
     * it played. If making the file fails, the engine speaks the old way.
     */
    private class Tts(private val c: Context, engine: String?, private val roman: Boolean, private val voiceName: String? = null, loud: Boolean = true) {
        @Volatile private var ok: Boolean? = null
        private val tts: TextToSpeech =
            if (engine.isNullOrEmpty()) TextToSpeech(c.applicationContext) { s -> ok = s == TextToSpeech.SUCCESS }
            else TextToSpeech(c.applicationContext, { s -> ok = s == TextToSpeech.SUCCESS }, engine)
        private var n = 0
        private val waiting = java.util.concurrent.ConcurrentHashMap<String, kotlinx.coroutines.CancellableContinuation<Boolean>>()
        private val speech = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

        init {
            // The loudspeaker ways need full volume; on XARVIS's own line nothing plays aloud, so the volumes stay.
            if (loud) runCatching {
                val am = c.getSystemService(AudioManager::class.java)
                am.setStreamVolume(AudioManager.STREAM_ACCESSIBILITY, am.getStreamMaxVolume(AudioManager.STREAM_ACCESSIBILITY), 0)
                am.setStreamVolume(AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0)
            }
        }

        private fun finish(id: String?, done: Boolean) {
            id ?: return
            waiting.remove(id)?.let { if (it.isActive) it.resume(done) }
        }

        private var configured = false

        suspend fun ready(): Boolean {
            if (configured) return true
            withTimeoutOrNull(4_000) { while (ok == null) delay(100) }
            if (ok != true) { CallKeeper.log(c, "voice: engine didn't start"); return false }
            configured = true
            val lang = runCatching {
                if (!roman) tts.setLanguage(CallKeeper.HINDI).also { _ ->
                    if (!voiceName.isNullOrEmpty()) tts.voices?.firstOrNull { it.name == voiceName }?.let { tts.setVoice(it) }
                }
                else tts.setLanguage(Locale("en", "IN")).takeIf { it >= 0 } ?: tts.setLanguage(Locale.US)
            }.getOrDefault(-99)
            CallKeeper.log(c, "voice: ${if (roman) "Roman letters" else "Hindi"}, language result $lang, voice ${runCatching { tts.voice?.name }.getOrNull()}")
            tts.setAudioAttributes(speech)
            tts.setSpeechRate(0.95f)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) = finish(id, true)
                @Deprecated("old API") override fun onError(id: String?) = finish(id, false)
                override fun onError(id: String?, errorCode: Int) { CallKeeper.log(c, "voice: engine error $errorCode"); finish(id, false) }
            })
            return true
        }

        /** Writes [text] to a WAV file; null if the engine couldn't. */
        suspend fun prepare(text: String): java.io.File? {
            if (!ready()) return null
            val id = "keeper-file-${n++}"
            val f = java.io.File(c.cacheDir, "$id.wav")
            val done = withTimeoutOrNull(15_000) {
                suspendCancellableCoroutine<Boolean> { k ->
                    waiting[id] = k
                    if (tts.synthesizeToFile(text, Bundle(), f, id) != TextToSpeech.SUCCESS) finish(id, false)
                }
            } ?: false
            if (done && f.length() > 2_000) return f
            CallKeeper.log(c, "voice: couldn't make the sound file (${f.length()} bytes)")
            f.delete()
            return null
        }

        suspend fun say(text: String) = play(prepare(text), text)

        /** Plays a prepared file through our own player (falls back to the engine speaking [text] itself). */
        suspend fun play(f: java.io.File?, text: String, keep: Boolean = false) {
            if (f == null) { speakDirect(text); return }
            val mp = MediaPlayer()
            try {
                mp.setAudioAttributes(speech)
                mp.setDataSource(f.path)
                mp.prepare()
                val total = mp.duration
                val began = System.currentTimeMillis()
                var routed: Int? = null
                withTimeoutOrNull(total + 4_000L) {
                    suspendCancellableCoroutine<Unit> { k ->
                        mp.setOnCompletionListener { if (k.isActive) k.resume(Unit) }
                        mp.setOnErrorListener { _, what, extra -> CallKeeper.log(c, "voice: player error $what/$extra"); if (k.isActive) k.resume(Unit); true }
                        mp.start()
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            if (android.os.Build.VERSION.SDK_INT >= 28) routed = runCatching { mp.routedDevice?.type }.getOrNull()
                        }, 400)
                    }
                }
                CallKeeper.log(c, "voice: played ${System.currentTimeMillis() - began} of $total ms (output device type $routed)")
            } catch (e: Exception) {
                CallKeeper.log(c, "voice: player failed (${e.message}); the engine speaks instead")
                speakDirect(text)
            } finally {
                runCatching { mp.release() }
                if (!keep) f.delete()
            }
            delay(250)
        }

        private suspend fun speakDirect(text: String) {
            if (!ready()) return
            val id = "keeper-say-${n++}"
            val began = System.currentTimeMillis()
            withTimeoutOrNull(30_000) {
                suspendCancellableCoroutine<Boolean> { k ->
                    waiting[id] = k
                    if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), id) != TextToSpeech.SUCCESS) finish(id, false)
                }
            }
            CallKeeper.log(c, "voice: engine spoke for ${System.currentTimeMillis() - began} ms")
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
    /** When Rex's alarm last went off for each person (her calls then ring through to him for 10 minutes). */
    private val lastWake = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun wakeRex(c: Context, who: String, why: String) {
        lastWake[who.lowercase()] = System.currentTimeMillis()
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
        prefs(c).edit().putString("log", (old + "$stamp $line").takeLast(80).joinToString("\n")).apply()
        HandsBridge.log("Call Keeper: $line")
    }

    fun logText(c: Context): String = prefs(c).getString("log", "").orEmpty().ifBlank { "(empty)" }
}
