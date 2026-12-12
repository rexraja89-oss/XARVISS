package com.xarvis.ai.calls

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Parcel
import com.xarvis.ai.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku

/**
 * XARVIS's side of the line into calls (12 Dec 2026): Shizuku (a free Play Store app, started once through Wireless
 * debugging, again after each restart of the phone) runs [ShellAudioService] as Android's shell user; this binds it and
 * talks to it. Everything here fails soft: no Shizuku, not running or not allowed → the Call Keeper's other ways.
 */
object ShellLink {
    const val SHIZUKU = "moe.shizuku.privileged.api"
    private const val ASK = 4721
    const val RATE = 16_000

    @Volatile private var remote: IBinder? = null
    @Volatile private var waiting: CompletableDeferred<IBinder?>? = null

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            remote = binder
            waiting?.complete(binder)
        }

        override fun onServiceDisconnected(name: ComponentName?) { remote = null }
    }

    fun installed(c: Context): Boolean = runCatching { c.packageManager.getPackageInfo(SHIZUKU, 0); true }.getOrDefault(false)

    fun running(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    /** Shizuku runs and lets XARVIS use it. */
    fun allowed(): Boolean = running() &&
        runCatching { !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }.getOrDefault(false)

    fun state(c: Context): String = when {
        !installed(c) -> "Shizuku isn't installed"
        !running() -> "Shizuku is installed but not running (start it in the Shizuku app — after every restart of the phone)"
        !allowed() -> "Shizuku runs, but XARVIS isn't allowed to use it yet"
        else -> "Shizuku ready (${if (runCatching { Shizuku.getUid() }.getOrDefault(-1) == 0) "root" else "shell"}, server v${runCatching { Shizuku.getVersion() }.getOrDefault(0)})"
    }

    /** Asks Shizuku to show its "Allow XARVIS?" box; the answer arrives later (Shizuku keeps it). */
    fun askPermission(): Boolean = runCatching { Shizuku.requestPermission(ASK); true }.getOrDefault(false)

    private fun args(c: Context) = Shizuku.UserServiceArgs(ComponentName(c.packageName, ShellAudioService::class.java.name))
        .daemon(false).processNameSuffix("callline").tag("callline").version(BuildConfig.VERSION_CODE).debuggable(false)

    /** Starts (or finds) the shell helper; null if Shizuku can't. Takes a second or two the first time. */
    suspend fun connect(c: Context, ms: Long = 10_000): IBinder? {
        remote?.takeIf { it.isBinderAlive }?.let { return it }
        if (!allowed()) return null
        val d = CompletableDeferred<IBinder?>()
        waiting = d
        withContext(Dispatchers.Main) {
            runCatching { Shizuku.bindUserService(args(c.applicationContext), connection) }.onFailure { d.complete(null) }
        }
        return withTimeoutOrNull(ms) { d.await() }?.takeIf { it.isBinderAlive }
    }

    private suspend fun <T> call(c: Context, code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): Result<T> = withContext(Dispatchers.IO) {
        val b = connect(c) ?: return@withContext Result.failure(IllegalStateException(state(c).let { s -> if (allowed()) "the shell helper didn't start" else s }))
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ShellAudioService.DESCRIPTOR)
            write(data)
            if (!b.transact(code, data, reply, 0)) return@withContext Result.failure(IllegalStateException("the helper refused call $code"))
            reply.readException()
            Result.success(read(reply))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun text(r: Result<String?>): String = r.fold({ it.orEmpty() }, { "error: ${it.message}" })

    suspend fun probe(c: Context): String = text(call(c, ShellAudioService.PROBE, {}) { it.readString() })

    /**
     * Opens both directions of the line at [RATE]: a phone call through the in-call music output
     * ([ShellAudioService.MUSIC] / [ShellAudioService.MUSIC_CALL]) or the call-redirection track ([ShellAudioService.PSTN]),
     * an app call ([ShellAudioService.VOIP]).
     */
    suspend fun open(c: Context, mode: Int): String = text(call(c, ShellAudioService.OPEN, { it.writeInt(mode); it.writeInt(RATE) }) { it.readString() })

    /**
     * Plays [pcm] (mono, [RATE] Hz) into the call; returns when it has been played. Sent in 4-s parts: one Binder call
     * must stay well under 1 MB (a 30-s answer would be 960 KB).
     */
    suspend fun speak(c: Context, pcm: ShortArray): String {
        val parts = KeeperLogic.parts(pcm.size, RATE * 4)
        var last = "ok 0 ms"
        for ((i, r) in parts.withIndex()) {
            val part = pcm.copyOfRange(r.first, r.last + 1)
            val wait = i == parts.lastIndex
            last = text(call(c, ShellAudioService.SPEAK, { it.writeByteArray(KeeperLogic.pcmBytes(part)); it.writeInt(if (wait) 1 else 0) }) { it.readString() })
            if (!last.startsWith("ok")) return if (parts.size > 1) "part ${i + 1} of ${parts.size}: $last" else last
        }
        return if (parts.size > 1) "${parts.size} parts; $last" else last
    }

    /** Her voice since the last call ([RATE] Hz mono), at most [maxSamples]. */
    suspend fun hear(c: Context, maxSamples: Int = RATE * 2): ShortArray =
        call(c, ShellAudioService.HEAR, { it.writeInt(maxSamples * 2) }) { KeeperLogic.pcmShorts(it.createByteArray() ?: ByteArray(0)) }.getOrDefault(ShortArray(0))

    /** Drops what the far side said so far (e.g. while XARVIS was speaking: the line can carry its own echo). */
    suspend fun flush(c: Context) {
        call(c, ShellAudioService.HEAR, { it.writeInt(-1) }) { it.createByteArray() }
    }

    /** Android's report of [service] (one of [ShellAudioService.DUMPABLE]), read by the shell helper; or "error: …". */
    suspend fun dump(c: Context, service: String): String =
        call(c, ShellAudioService.DUMP, { it.writeString(service) }) { p -> p.createByteArray()?.let { KeeperLogic.gunzip(it) }.orEmpty() }
            .getOrElse { "error: ${it.message}" }

    /** Where Android routes a track aimed at the telephony device, with no call, and the audio log of it (see the helper). */
    suspend fun routeTest(c: Context): String = text(call(c, ShellAudioService.ROUTE_TEST, {}) { it.readString() })

    /** Asks Android for an audio mode as the shell user ([ShellAudioService.MODE_NORMAL] withdraws it). */
    suspend fun setMode(c: Context, mode: Int): String = text(call(c, ShellAudioService.SET_MODE, { it.writeInt(mode) }) { it.readString() })

    suspend fun close(c: Context): String = if (remote == null) "closed" else text(call(c, ShellAudioService.CLOSE, {}) { it.readString() })

    /** Picks up the ringing phone call through Android's call service. */
    suspend fun answer(c: Context): String = text(call(c, ShellAudioService.ANSWER, {}) { it.readString() })

    suspend fun endCall(c: Context): String = text(call(c, ShellAudioService.END_CALL, {}) { it.readString() })
}
