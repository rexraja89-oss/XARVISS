package com.xarvis.ai.mission

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * The live line's third road (5 Dec 2026, Rex: "make A, then you yourself make B"): Ably, on port 443 like ntfy.sh but
 * without ntfy's ~1-request-per-10-s limit (Claude's cloud address is shared, so ntfy said 429 within minutes).
 * Rex's own free Ably account (signed up from the G-Tab with Google); its key is kept by XARVIS (`keep ably`) and
 * listed only in the private bridge repo. Commands arrive on a server-sent-events stream of [inChannel]; answers are
 * published to [outChannel], split into pieces under Ably's 64 KB message limit. Everything stays [LiveLine]-sealed.
 */
class LiveAbly(
    private val key: String,
    private val inChannel: String,
    private val outChannel: String,
    private val onCommand: suspend (ByteArray) -> Unit,
) {
    private var job: Job? = null
    @Volatile private var readerJob: Job? = null
    val connected: Boolean get() = readerJob?.isActive == true

    fun start(scope: CoroutineScope, stillWanted: () -> Boolean) {
        if (job?.isActive == true) return
        job = scope.launch {
            var backoff = 2_000L
            while (isActive && stillWanted()) {
                val reader = coroutineContext[Job]
                try {
                    val url = "$REALTIME/sse?v=1.2&channels=${enc(inChannel)}&clientId=$CLIENT&key=${enc(key)}"
                    val conn = URL(url).openConnection() as HttpURLConnection
                    conn.connectTimeout = 15_000
                    conn.readTimeout = 120_000 // Ably sends a heartbeat every ~15 s
                    conn.setRequestProperty("Accept", "text/event-stream")
                    conn.inputStream.bufferedReader().use { r ->
                        readerJob = reader
                        backoff = 2_000L
                        while (isActive && stillWanted()) {
                            val line = r.readLine() ?: break
                            if (!line.startsWith("data:")) continue
                            val o = runCatching { JSONObject(line.removePrefix("data:").trim()) }.getOrNull() ?: continue
                            val data = o.optString("data").takeIf { it.isNotBlank() } ?: continue
                            launch { runCatching { onCommand(data.toByteArray()) } }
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

    /** Publishes a sealed answer: one message, or "part" messages ("<n>|<i>|<piece>") under one name when big. */
    fun answer(sealed: ByteArray) {
        val text = String(sealed)
        val pieces = if (text.length <= PIECE) listOf(text) else text.chunked(PIECE)
        val tag = java.util.UUID.randomUUID().toString().take(8)
        val arr = JSONArray()
        pieces.forEachIndexed { i, p ->
            arr.put(JSONObject().put("name", if (pieces.size == 1) "a" else "p:$tag").put("data", if (pieces.size == 1) p else "${pieces.size}|$i|$p"))
        }
        // One request per piece batch of up to ~60 KB each: Ably limits a whole publish to 64 KB.
        for (o in (0 until arr.length()).map { arr.getJSONObject(it) }) {
            val conn = URL("$REST/channels/${enc(outChannel)}/messages").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Basic " + android.util.Base64.encodeToString(key.toByteArray(), android.util.Base64.NO_WRAP))
            conn.setRequestProperty("X-Ably-ClientId", android.util.Base64.encodeToString(CLIENT.toByteArray(), android.util.Base64.NO_WRAP))
            conn.outputStream.use { it.write(o.toString().toByteArray()) }
            val code = conn.responseCode
            conn.disconnect()
            if (code !in 200..299) throw IllegalStateException("Ably said $code")
        }
    }

    companion object {
        const val REALTIME = "https://realtime.ably.io"
        const val REST = "https://rest.ably.io"
        private const val PIECE = 60_000
        /**
         * New Ably keys (Dec 2026) refuse anonymous clients ("requires an identified client", 40161): the stream names
         * itself with ?clientId= and a publish with the X-Ably-ClientId header (base64).
         */
        private const val CLIENT = "xarvis"
        private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    }
}
