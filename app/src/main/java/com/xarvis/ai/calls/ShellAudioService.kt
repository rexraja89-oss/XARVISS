package com.xarvis.ai.calls

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.util.Log
import kotlin.system.exitProcess

/**
 * XARVIS's line into calls (12 Dec 2026). This runs in its own small process as Android's **shell user**, started by
 * Shizuku for [ShellLink], because only the shell user (or a system app) may play sound INTO a call and hear the far
 * side. On 12 Dec the S22 proved both needs: a call's echo canceller wipes XARVIS's voice off the loudspeaker, and
 * Bixby text call speaks only Korean on One UI 5.0 — while the S22 lists the hidden "telephony" audio device both
 * ways. Android 13's call redirection does the rest (CALL_AUDIO_INTERCEPTION, held by the shell user):
 *  - a phone call ([PSTN]): XARVIS's track goes to the telephony uplink, the downlink is recorded straight off the line;
 *  - an app call ([VOIP], imo / WhatsApp): a loop-back policy feeds the app's microphone with XARVIS's track and takes
 *    the app's call sound instead of the earpiece — opened before the call is picked up, so the app's mic starts on it.
 * On the S22 (12 Dec, test 10 and the audio-mode test) the call-redirection track played to the telephony device unheard,
 * in IN_CALL and in MODE_CALL_REDIRECT: Samsung's audio chip feeds that output ("voice_tx") to nobody in a normal call.
 * The second output to the telephony device, "incall_music_uplink", is mixed into the call's uplink — Bixby text call
 * speaks through it. Android gives a track that output when it is aimed straight at the telephony device with usage
 * MEDIA or VOICE_COMMUNICATION during a call ([MUSIC], [MUSIC_CALL]; AudioPolicyManager.getOutputForAttrInt, Android 13).
 * A plain Binder (no AIDL); [ShellLink] holds the matching client. Nothing here may touch XARVIS's app objects: this
 * process has only the framework, our classes, and the shell user's rights.
 *
 * Every call runs with the caller's identity cleared: Android 13's app-call builders make an AudioPolicy with no
 * Context, which checks its rights against Binder.getCallingUid() — inside a call from XARVIS that is XARVIS's app,
 * which lacks them ("Cannot create injection AudioTrack", seen on the S22 on 12 Dec). Cleared, it is this process.
 */
class ShellAudioService() : Binder() {

    /** Shizuku looks for a constructor with a Context first. */
    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : this()

    companion object {
        const val DESCRIPTOR = "com.xarvis.ai.calls.ShellAudio"
        const val PROBE = 1
        const val OPEN = 2
        const val SPEAK = 3
        const val HEAR = 4
        const val CLOSE = 5
        const val ANSWER = 6
        const val END_CALL = 7
        const val DUMP = 8
        const val SET_MODE = 9
        const val ROUTE_TEST = 10

        /** Android's audio modes (AudioManager): a phone call, its screening, its redirection to another device. */
        const val MODE_NORMAL = 0
        const val MODE_CALL_SCREENING = 4
        const val MODE_CALL_REDIRECT = 5

        /** Android's reports XARVIS may read through the helper (`dumpsys`): only the audio and call ones. */
        val DUMPABLE = setOf("media.audio_policy", "media.audio_flinger", "audio", "telecom")

        /** The system log's lines from the audio processes only ([audioLog]), read as a report. */
        const val AUDIO_LOG = "audiolog"

        /** Shizuku's "destroy" transaction (16777114 in AIDL terms). */
        const val DESTROY = 16777115

        /** As AudioManager's hidden CALL_REDIRECT_PSTN / CALL_REDIRECT_VOIP. */
        const val PSTN = 1
        const val VOIP = 2

        /**
         * A phone call through Android's in-call music output (see the class comment): the track has usage MEDIA, as
         * Bixby text call's does; [MUSIC_CALL] asks for the same output as call sound (usage VOICE_COMMUNICATION — Android
         * mutes MEDIA players when a call starts ringing, which this one isn't). The far side is read as for [PSTN].
         */
        const val MUSIC = 3
        const val MUSIC_CALL = 4

        private const val TAG = "XarvisCallLine"
        private const val USAGE_CALL_ASSISTANT = 17 // AudioAttributes' hidden system usage for call redirection
        private const val MAX_BUFFER_S = 60
        private const val MAX_REPLY = 256 * 1024 // 8 s at 16 kHz
        private const val MAX_DUMP = 4 * 1024 * 1024 // gzipped, a report this size is ~400 KB: under Binder's 1 MB
    }

    /**
     * Shizuku's starter gives this process an Application made from XARVIS's package, so Android's audio code would
     * name "com.xarvis.ai" — not the shell user's package — as who is playing and recording, and may refuse it. With
     * no Application, it names the shell user's own package ("com.android.shell"), which is right.
     */
    private val identity: String = runCatching {
        val at = Class.forName("android.app.ActivityThread")
        val current = at.getMethod("currentActivityThread").invoke(null)
        if (current != null) {
            val f = at.getDeclaredField("mInitialApplication")
            f.isAccessible = true
            f.set(current, null)
        }
        "shell"
    }.getOrElse { "app (${it.javaClass.simpleName})" }

    private val lock = Any()
    @Volatile private var track: AudioTrack? = null
    @Volatile private var record: AudioRecord? = null
    @Volatile private var reader: Thread? = null
    @Volatile private var lineRate = 16_000
    @Volatile private var lineMode = 0
    private val heard = java.io.ByteArrayOutputStream()

    /**
     * Android registers an app-call policy before it makes the track or recorder; when that step fails the policy stays
     * registered (it would catch app calls' sound with nobody listening). It goes when this process does, so a failure
     * ends the process right after the reply and XARVIS's next call starts a fresh helper.
     */
    @Volatile private var leftPolicy = false

    /** The audio mode XARVIS asked for is tied to this token: it lapses by itself if this process ends. */
    private val modeToken = Binder()
    @Volatile private var modeAsked = false

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == DESTROY) {
            runCatching { closeLine() }
            reply?.writeNoException()
            exitProcess(0)
        }
        if (code == IBinder.INTERFACE_TRANSACTION) { reply?.writeString(DESCRIPTOR); return true }
        if (code !in PROBE..ROUTE_TEST) return super.onTransact(code, data, reply, flags)
        data.enforceInterface(DESCRIPTOR)
        if (code == HEAR) {
            val max = data.readInt()
            val bytes = runCatching { take(max) }.getOrDefault(ByteArray(0))
            reply?.writeNoException()
            reply?.writeByteArray(bytes)
            return true
        }
        if (code == DUMP) {
            val service = data.readString().orEmpty()
            val bytes = runCatching { dump(service) }.getOrElse { gzip("error: ${why(it)}".toByteArray()) }
            reply?.writeNoException()
            reply?.writeByteArray(bytes)
            return true
        }
        val answer = try {
            // Speak as this process (the shell user), not as XARVIS's app that called — see the class comment.
            val caller = Binder.clearCallingIdentity()
            try {
                when (code) {
                    PROBE -> probe()
                    OPEN -> open(data.readInt(), data.readInt())
                    SPEAK -> speak(data.createByteArray() ?: ByteArray(0), data.readInt() != 0)
                    CLOSE -> closeLine().also { if (modeAsked) setMode(MODE_NORMAL) }
                    ANSWER -> answerCall()
                    SET_MODE -> setMode(data.readInt())
                    ROUTE_TEST -> routeTest()
                    else -> endCall()
                }
            } finally {
                Binder.restoreCallingIdentity(caller)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "call $code failed", t)
            "error: ${why(t)}"
        }
        reply?.writeNoException()
        reply?.writeString(if (leftPolicy) "$answer (helper restarts to drop a half-made app-call line)" else answer)
        if (leftPolicy) endSoon()
        return true
    }

    /** Ends this process a moment after the reply has gone (see [leftPolicy]). */
    private fun endSoon() {
        Thread({
            runCatching { closeLine() }
            Thread.sleep(300)
            Process.killProcess(Process.myPid())
        }, "xarvis-call-line-end").apply { isDaemon = true; start() }
    }

    /** A failure in words (reflection wraps the real one). */
    private fun why(t: Throwable): String {
        val e = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
        return "${e.javaClass.simpleName}: ${e.message}"
    }

    // ---- what the shell user may do here ----

    private fun probe(): String {
        val rights = listOf("CALL_AUDIO_INTERCEPTION", "CAPTURE_AUDIO_OUTPUT", "MODIFY_PHONE_STATE", "MODIFY_AUDIO_ROUTING").joinToString(", ") {
            "$it ${if (hasRight("android.permission.$it")) "yes" else "no"}"
        }
        val pstn = runCatching { audioCall("isPstnCallAudioInterceptable") as Boolean }.fold({ if (it) "yes" else "no" }, { "? (${why(it)})" })
        // An app-call line can be tried with no call: the loop-back policies register (that's the permission check) and
        // go. Never during a call (mode not normal): a policy steers app calls' sound while it is registered.
        val mode = runCatching { audioCall("getMode") as Int }.getOrDefault(-1)
        val voip = if (mode != 0) "not tried now — a call is on (audio mode $mode)" else {
            val voipOut = runCatching { injectTrack(VOIP, 16_000).release(); "ok" }.getOrElse { "error ${why(it)}" }
            val voipIn = runCatching { extractRecord(VOIP, 16_000).release(); "ok" }.getOrElse { "error ${why(it)}" }
            "voice in $voipOut, sound out $voipIn"
        }
        val tel = runCatching { telephonyOut()?.let { "device ${it.id}" } ?: "not listed" }.getOrElse { "? (${why(it)})" }
        return "🔌 Call line helper: uid ${Process.myUid()}, pid ${Process.myPid()}, speaks as $identity. Rights: $rights. " +
            "Phone-call line (PSTN): $pstn. Telephony output: $tel. App-call line: $voip. Audio mode now $mode."
    }

    /**
     * Android's own report of [service] (`dumpsys`, which the shell user may run and an app may not), gzipped. Shows
     * which output each sound goes to and with which flags, the audio mode and who set it — how Samsung's Bixby text
     * call gets its voice into a call where XARVIS's track (12 Dec, test 10) played to the telephony device unheard.
     */
    private fun dump(service: String): ByteArray {
        val raw = when {
            service == AUDIO_LOG -> audioLog(0).toByteArray()
            service.startsWith("apk ") -> apkStrings(service.removePrefix("apk ").trim()).toByteArray()
            else -> {
                require(service in DUMPABLE) { "not a report XARVIS reads: $service" }
                run(listOf("/system/bin/dumpsys", service))
            }
        }
        return gzip(if (raw.size > MAX_DUMP) raw.copyOf(MAX_DUMP) else raw)
    }

    /** Runs a system program as the shell user; what it printed (stdout and stderr), waiting at most [ms]. */
    private fun run(args: List<String>, ms: Long = 30_000): ByteArray {
        val p = ProcessBuilder(args).redirectErrorStream(true).start()
        val out = java.io.ByteArrayOutputStream()
        val reader = Thread({ runCatching { p.inputStream.use { it.copyTo(out) } } }, "xarvis-run").apply { isDaemon = true; start() }
        reader.join(ms)
        if (reader.isAlive) p.destroy()
        return out.toByteArray()
    }

    /**
     * The system log's lines from the processes that decide where sound goes — Android's audio server, the audio HAL —
     * and from this helper (Android's AudioTrack code logs here why a track couldn't move). 12 Dec, sound test: a track
     * aimed at the telephony device stayed on the earpiece and Android told the app nothing; its log says why. Lines
     * since [sinceMs] (epoch ms), or the newest 3000 of each process. Only these processes: other apps' lines stay out.
     */
    private fun audioLog(sinceMs: Long): String = buildString {
        val names = listOf("audioserver", "android.hardware.audio.service", "android.hardware.audio.service_64",
            "vendor.audio-hal", "vendor.audio-hal-2-0", "android.hardware.audio@2.0-service")
        val pids = (listOf(Process.myPid().toString()) + names.flatMap { n ->
            String(run(listOf("/system/bin/pidof", n), 5_000)).trim().split(Regex("\\s+")).filter { it.isNotEmpty() && it.all(Char::isDigit) }
        }).distinct()
        for (pid in pids) {
            val args = arrayListOf("/system/bin/logcat", "-d", "-v", "threadtime", "--pid=$pid")
            if (sinceMs > 0) { args += "-T"; args += String.format(java.util.Locale.US, "%.3f", sinceMs / 1000.0) } else { args += "-t"; args += "3000" }
            append("== pid $pid ==\n").append(String(run(args, 15_000)))
        }
    }

    /**
     * "apk <package> <regex>": the strings in an app's code (its DEX files' string tables) that match — read on the
     * phone, nothing copied off it. For how Samsung's in-call screen gets Bixby's voice into a call.
     */
    private fun apkStrings(spec: String): String {
        val pkg = spec.substringBefore(' ').trim()
        val re = Regex(spec.substringAfter(' ', "").trim().ifEmpty { "." }, RegexOption.IGNORE_CASE)
        val paths = String(run(listOf("/system/bin/pm", "path", pkg), 20_000)).lines()
            .filter { it.startsWith("package:") }.map { it.removePrefix("package:").trim() }
        if (paths.isEmpty()) return "no app $pkg on this phone"
        val hits = java.util.TreeSet<String>()
        var total = 0
        for (path in paths) java.util.zip.ZipFile(path).use { z ->
            for (e in z.entries()) {
                if (!e.name.matches(Regex("classes\\d*\\.dex"))) continue
                val strings = KeeperLogic.dexStrings(z.getInputStream(e).use { it.readBytes() })
                total += strings.size
                strings.filterTo(hits) { it.length < 300 && re.containsMatchIn(it) }
            }
        }
        return "$pkg: ${paths.size} file(s), $total strings, ${hits.size} matching:\n" + hits.take(3000).joinToString("\n")
    }

    private fun gzip(b: ByteArray): ByteArray =
        java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(b) } }.toByteArray()

    private fun hasRight(permission: String): Boolean = runCatching {
        val am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null)
        val r = am!!.javaClass.getMethod("checkPermission", String::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(am, permission, Process.myPid(), Process.myUid()) as Int
        r == 0
    }.getOrDefault(false)

    private fun service(name: String, stub: String): Any {
        val b = Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, name) as IBinder
        return Class.forName("$stub\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, b)!!
    }

    private fun audioCall(method: String): Any? = service("audio", "android.media.IAudioService").let { it.javaClass.getMethod(method).invoke(it) }

    private fun telecom(method: String): Any? = service("telecom", "com.android.internal.telecom.ITelecomService").let {
        it.javaClass.getMethod(method, String::class.java).invoke(it, "com.android.shell")
    }

    /**
     * Asks Android for audio [mode] as the shell user (MODIFY_PHONE_STATE makes it the newest privileged request, so it
     * wins over the call's own IN_CALL); MODE_NORMAL withdraws the request and the call's mode comes back. 12 Dec,
     * test 10: in IN_CALL Samsung's HAL kept XARVIS's telephony track out of the call; Android 13 documents
     * MODE_CALL_REDIRECT as "a telephony call is established and its audio is being redirected to another device".
     */
    private fun setMode(mode: Int): String {
        val a = service("audio", "android.media.IAudioService")
        a.javaClass.getMethod("setMode", Int::class.javaPrimitiveType, IBinder::class.java, String::class.java)
            .invoke(a, mode, modeToken, "com.android.shell")
        modeAsked = mode != MODE_NORMAL
        Thread.sleep(400)
        return "asked for mode $mode, now ${audioCall("getMode")}"
    }

    /** Picks up the ringing phone call through Android's call service (as the shell user, like a headset button). */
    private fun answerCall(): String { telecom("acceptRingingCall"); return "ok" }

    private fun endCall(): String = "ok ${telecom("endCall")}"

    // ---- the line ----

    private fun format(rate: Int, out: Boolean): AudioFormat = AudioFormat.Builder().setSampleRate(rate)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
        .setChannelMask(if (out) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_IN_MONO).build()

    /** The track whose sound goes into the call: as Android 13's own getCallUplinkInjectionAudioTrack builds it. */
    private fun injectTrack(mode: Int, rate: Int): AudioTrack {
        val attrs = AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        AudioAttributes.Builder::class.java.getMethod("setSystemUsage", Int::class.javaPrimitiveType).invoke(attrs, USAGE_CALL_ASSISTANT)
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val b = AudioTrack.Builder().setAudioAttributes(attrs.build()).setAudioFormat(format(rate, true))
            .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(min, rate / 2)) // ≥ 250 ms
        AudioTrack.Builder::class.java.getMethod("setCallRedirectionMode", Int::class.javaPrimitiveType).invoke(b, mode)
        val t = try { b.build() } catch (e: UnsupportedOperationException) { if (mode == VOIP) leftPolicy = true; throw e }
        if (t.state != AudioTrack.STATE_INITIALIZED) { t.release(); throw IllegalStateException("the call's track didn't start") }
        return t
    }

    /** The recorder of the far side: as Android 13's own getCallDownlinkExtractionAudioRecord builds it. */
    @SuppressLint("MissingPermission")
    private fun extractRecord(mode: Int, rate: Int): AudioRecord {
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(rate / 5)
        val b = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK)
            .setAudioFormat(format(rate, false)).setBufferSizeInBytes(min * 4)
        AudioRecord.Builder::class.java.getMethod("setCallRedirectionMode", Int::class.javaPrimitiveType).invoke(b, mode)
        val r = try { b.build() } catch (e: UnsupportedOperationException) { if (mode == VOIP) leftPolicy = true; throw e }
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); throw IllegalStateException("the call's recorder didn't start") }
        return r
    }

    /** The telephony output device ("to the far side of a call", TYPE_TELEPHONY) as Android lists it. */
    private fun telephonyOut(): AudioDeviceInfo? {
        @Suppress("UNCHECKED_CAST")
        val all = AudioManager::class.java.getMethod("getDevicesStatic", Int::class.javaPrimitiveType)
            .invoke(null, AudioManager.GET_DEVICES_OUTPUTS) as Array<AudioDeviceInfo>
        return all.firstOrNull { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
    }

    private fun plainTrack(rate: Int, usage: Int): AudioTrack {
        val attrs = AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(format(rate, true))
            .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(min, rate / 2)).build() // ≥ 250 ms
        if (t.state != AudioTrack.STATE_INITIALIZED) { t.release(); throw IllegalStateException("the call's track didn't start") }
        return t
    }

    /**
     * The track for [MUSIC] / [MUSIC_CALL]: aimed at the telephony device, so Android moves it to the in-call music
     * output (it needs MODIFY_PHONE_STATE, which the shell user has). 12 Dec, `calls route` and the sound test's
     * report: on the S22 aiming a track only marks it "invalid" — Android builds the new one on the telephony side when
     * the track starts (Android 12's way), so reading the device right after aiming still showed the earpiece, and
     * XARVIS turned its own voice away every time. So it starts silent (volume 0, nothing written), and only once
     * Android says it plays on the telephony device does the volume come up. Anywhere else it stops unheard: a voice
     * meant for the call must not come out of the phone's loudspeaker next to a sleeping Rex.
     */
    private fun musicTrack(rate: Int, usage: Int): AudioTrack {
        val dev = telephonyOut() ?: throw IllegalStateException("Android lists no telephony output")
        val t = plainTrack(rate, usage)
        try {
            t.setVolume(0f)
            if (!t.setPreferredDevice(dev)) throw IllegalStateException("Android refused to aim the track at the call")
            t.play()
            val routed = routedType(t)
            if (routed != AudioDeviceInfo.TYPE_TELEPHONY)
                throw IllegalStateException("Android routed the track to ${routed?.let { "device type $it" } ?: "no device"}, not the call")
            t.setVolume(1f)
            return t
        } catch (e: Throwable) {
            runCatching { t.pause(); t.flush(); t.stop() }
            t.release()
            throw e
        }
    }

    /** Where a started track plays, read up to six times over ~0.6 s (Android may finish moving it a moment later). */
    private fun routedType(t: AudioTrack): Int? {
        var type: Int? = null
        repeat(6) {
            type = runCatching { t.routedDevice?.type }.getOrNull()
            if (type == AudioDeviceInfo.TYPE_TELEPHONY) return type
            Thread.sleep(100)
        }
        return type
    }

    /**
     * "calls route" — where Android puts a track aimed at the telephony device, with no call: usage MEDIA and
     * VOICE_COMMUNICATION, in the audio mode now and in MODE_CALL_REDIRECT (Android counts it as call audio, so the
     * in-call music rule applies, and no call starts). Each track is built, aimed, started silent (volume 0, nothing
     * written — on the S22 an aimed track moves only when it starts), read and released; then the audio processes' log
     * lines from those seconds (which output Android chose, or its reason when it refuses). Refuses during a call.
     */
    private fun routeTest(): String {
        val t0 = System.currentTimeMillis()
        val dev = telephonyOut() ?: return "Android lists no telephony output"
        val modeNow = audioCall("getMode") as Int
        if (modeNow != MODE_NORMAL) return "Not now: audio mode $modeNow (a call or ringing). The test runs with the phone idle."
        val sb = StringBuilder("telephony output: device ${dev.id}\n")
        fun tryAll(label: String) {
            for ((name, usage) in listOf("media" to AudioAttributes.USAGE_MEDIA, "call sound" to AudioAttributes.USAGE_VOICE_COMMUNICATION)) {
                val r = runCatching {
                    val t = plainTrack(16_000, usage)
                    try {
                        t.setVolume(0f) // silent throughout: nothing is ever written to it
                        val before = t.routedDevice?.let { "type ${it.type} (${it.id})" }
                        val ok = t.setPreferredDevice(dev)
                        val aimed = t.routedDevice?.let { "type ${it.type} (${it.id})" }
                        t.play()
                        val started = routedType(t)
                        "built on $before; aimed: ${if (ok) "accepted" else "refused"}, still on $aimed; started silent: on " +
                            (started?.let { "type $it" } ?: "no device") +
                            (if (started == AudioDeviceInfo.TYPE_TELEPHONY) " ✓ the call's side" else "")
                    } finally { runCatching { t.pause(); t.flush(); t.stop() }; t.release() }
                }.getOrElse { "error ${why(it)}" }
                sb.append("$label, $name: $r\n")
            }
        }
        tryAll("normal mode")
        try {
            sb.append(setMode(MODE_CALL_REDIRECT)).append('\n')
            tryAll("call-redirect mode")
        } finally {
            sb.append(setMode(MODE_NORMAL)).append('\n')
        }
        Thread.sleep(300)
        sb.append("--- audio log ---\n").append(audioLog(t0 - 300).takeLast(400_000))
        return sb.toString()
    }

    /** Opens both directions of the line; what worked comes back in words (one direction may work alone). */
    @SuppressLint("MissingPermission")
    private fun open(mode: Int, rate: Int): String = synchronized(lock) {
        closeLine()
        lineRate = rate
        lineMode = mode
        val out = runCatching {
            when (mode) {
                MUSIC -> musicTrack(rate, AudioAttributes.USAGE_MEDIA) // already playing, on the call's side
                MUSIC_CALL -> musicTrack(rate, AudioAttributes.USAGE_VOICE_COMMUNICATION)
                else -> injectTrack(mode, rate).also { it.play() }
            }.also { track = it }
        }
        val inn = runCatching {
            extractRecord(if (mode == VOIP) VOIP else PSTN, rate).also { r ->
                r.startRecording()
                record = r
                synchronized(heard) { heard.reset() }
                reader = Thread({ readLoop(r) }, "xarvis-call-ear").apply { isDaemon = true; start() }
            }
        }
        fun say(r: Result<*>) = r.exceptionOrNull()?.let { "error ${why(it)}" } ?: "ok"
        val routed = runCatching { track?.routedDevice?.type }.getOrNull()
        "voice in: ${say(out)}${routed?.let { " (device type $it)" }.orEmpty()}; her voice: ${say(inn)}"
    }

    private fun readLoop(r: AudioRecord) {
        val buf = ByteArray(lineRate / 50 * 2) // 20 ms
        while (record === r) {
            val n = runCatching { r.read(buf, 0, buf.size) }.getOrDefault(-1)
            if (n <= 0) { if (record !== r) break; Thread.sleep(10); continue }
            synchronized(heard) {
                // Keep at most a minute: XARVIS reads it every ~100 ms during a call.
                if (heard.size() > MAX_BUFFER_S * lineRate * 2) heard.reset()
                heard.write(buf, 0, n)
            }
        }
    }

    /**
     * What the far side said since the last call, at most [max] bytes (the rest stays for the next); [max] < 0 drops it
     * all and returns nothing. A reply stays well under Binder's 1-MB limit: at most [MAX_REPLY] bytes.
     */
    private fun take(max: Int): ByteArray = synchronized(heard) {
        if (max < 0) {
            heard.reset()
            ByteArray(0)
        } else {
            val all = heard.toByteArray()
            val n = minOf(all.size, max and 1.inv(), MAX_REPLY)
            heard.reset()
            if (n < all.size) heard.write(all, n, all.size - n)
            all.copyOf(n)
        }
    }

    /**
     * Plays [pcm] (16-bit mono at the line's rate) into the call. With [wait] it returns once the last sample has gone
     * out (or failed); without, as soon as all of it is in the track — so [ShellLink] can send a long answer in parts
     * (each Binder call stays small) with no gap between them.
     */
    private fun speak(pcm: ByteArray, wait: Boolean): String {
        val t = track ?: return "error: the line isn't open"
        if (pcm.isEmpty()) return "ok 0 ms"
        val frames = pcm.size / 2
        val ms = frames * 1000L / lineRate
        val start = t.playbackHeadPosition
        val began = System.currentTimeMillis()
        val deadline = began + ms + 4_000
        var at = 0
        while (at < pcm.size && System.currentTimeMillis() < deadline) {
            val n = t.write(pcm, at, pcm.size - at, AudioTrack.WRITE_NON_BLOCKING)
            if (n < 0) return "error: write $n after ${at / 2} frames"
            at += n
            if (at < pcm.size) Thread.sleep(10)
        }
        if (!wait) return if (at < pcm.size) "error: only ${at / 2} of $frames frames went in" else "ok, queued $ms ms"
        // Return when the last sample has gone out (the head position counts frames played).
        while (System.currentTimeMillis() < deadline && t.playbackHeadPosition - start < frames) Thread.sleep(20)
        val played = t.playbackHeadPosition - start
        return "ok ${System.currentTimeMillis() - began} ms, ${played * 100 / maxOf(frames, 1)}% played (${ms} ms of sound)"
    }

    private fun closeLine(): String = synchronized(lock) {
        val r = record
        record = null
        reader = null
        runCatching { r?.stop() }
        runCatching { r?.release() }
        val t = track
        track = null
        runCatching { t?.pause(); t?.flush(); t?.stop() }
        runCatching { t?.release() }
        "closed"
    }
}
