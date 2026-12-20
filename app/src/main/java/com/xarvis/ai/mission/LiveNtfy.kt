package com.xarvis.ai.mission

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * The live line's second road (5 Dec 2026). Claude works from Anthropic's cloud, whose network only lets HTTPS on
 * port 443 out, and Rex's EMQX relay only listens on 8883/8084 — so Claude can't reach it. ntfy.sh (a free, no-account
 * message service on 443) carries the same sealed commands instead: XARVIS keeps one quiet stream open to a secret,
 * random topic ([inTopic]) and answers on another ([outTopic]). The broker only ever sees [LiveLine]-sealed text.
 * Answers too big for a plain ntfy message (4 KB) go up as an attachment, which ntfy keeps for a few hours.
 *
 * ntfy.sh's free limits (a burst of ~60 requests, then about one every 10 s per address) make it fine for short live
 * sessions; a faster service can take over later.
 */
class LiveNtfy(
    private val inTopic: String,
    private val outTopic: String,
    private val onCommand: suspend (ByteArray) -> Unit,
) {
    private var job: Job? = null
    @Volatile private var readerJob: Job? = null
    val connected: Boolean get() = readerJob?.isActive == true

    fun start(scope: CoroutineScope, stillWanted: () -> Boolean) {
        if (job?.isActive == true) return
        job = scope.launch {
            var backoff = 2_000L
            var since = "30s" // first connect: anything Claude sent in the last 30 s
            while (isActive && stillWanted()) {
                val reader = coroutineContext[Job]
                try {
                    val conn = URL("$BASE/$inTopic/json?since=$since").openConnection() as HttpURLConnection
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 120_000 // ntfy sends a keepalive every ~45 s
                    conn.inputStream.bufferedReader().use { r ->
                        readerJob = reader
                        backoff = 2_000L
                        while (isActive && stillWanted()) {
                            val line = r.readLine() ?: break
                            val o = runCatching { JSONObject(line) }.getOrNull() ?: continue
                            if (o.optString("event") != "message") continue
                            o.optString("id").takeIf { it.isNotBlank() }?.let { since = it }
                            val sealed = o.optString("message").toByteArray()
                            launch { runCatching { onCommand(sealed) } }
                        }
                    }
                } catch (e: Exception) {
                    if (!isActive) break
                } finally {
                    if (readerJob === reader) readerJob = null
                }
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(60_000L)
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /** Sends a sealed answer: as the message itself when small, else as an attachment. */
    fun answer(sealed: ByteArray) {
        val conn = URL("$BASE/$outTopic").openConnection() as HttpURLConnection
        conn.requestMethod = "PUT"
        conn.doOutput = true
        conn.connectTimeout = 15_000
        conn.readTimeout = 30_000
        if (sealed.size > INLINE_MAX) conn.setRequestProperty("Filename", "answer.txt")
        conn.outputStream.use { it.write(sealed) }
        val code = conn.responseCode
        conn.disconnect()
        if (code !in 200..299) throw IllegalStateException("ntfy said $code")
    }

    companion object {
        const val BASE = "https://ntfy.sh"
        private const val INLINE_MAX = 3_900

        /** A secret topic name: nobody can guess it, so nobody else listens or writes there. */
        fun newTopic(): String {
            val b = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            return "xv-" + b.joinToString("") { "%02x".format(it) }
        }
    }
}
