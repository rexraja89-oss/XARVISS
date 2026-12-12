package com.xarvis.ai.llm

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** The cloud brain hit its free daily/rate limit; XARVIS falls back to Gemma on the phone. */
class QuotaReached(message: String) : Exception(message)

/**
 * The optional cloud brain: Google's Gemini over its free API, chosen by Rex in ☰ → BRAIN with
 * his own key (stored encrypted, [BrainKeys]). Privacy: the caller sends a system prompt that
 * carries NO saved memories, and XARVIS only routes non-private messages here (see the agent's
 * router). On a quota or network problem it throws, and the agent answers with Gemma instead.
 *
 * Model names change and old ones (e.g. gemini-1.5-flash) get retired and 404. So instead of a
 * fixed list, XARVIS asks the key which models it actually has ([discoverModels]) and uses the
 * best chat model among them; the list only ever contains models this key can call.
 */
class CloudLlm(context: Context) : Brain {

    private val appContext = context.applicationContext
    private val keys = BrainKeys(appContext)

    override val id: String = BrainKeys.GEMINI
    override val label: String = "Gemini"
    override val keyHint: String = "aistudio.google.com → Get API key. Free, no card."

    /** Models this key can call (newest chat model first). Discovered once, then reused. */
    @Volatile private var cachedModels: List<String>? = null
    /** The model that last answered, tried first next time. */
    @Volatile private var working: String? = null

    /**
     * Models resting after a 429 ("too many requests"), until when. Each free model has its own per-minute limit, so the
     * next one is tried at once instead of waiting (Task mode spent minutes waiting, 12 Nov 2026).
     */
    private val resting = java.util.concurrent.ConcurrentHashMap<String, Long>()

    override fun hasKey(): Boolean = keys.has(BrainKeys.GEMINI)

    override fun saveKey(key: String) {
        keys.save(BrainKeys.GEMINI, key)
        cachedModels = null // a new key may have different models
        working = null
    }

    override fun clearKey() {
        keys.clear(BrainKeys.GEMINI)
        cachedModels = null
        working = null
    }

    fun online(): Boolean = runCatching {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true ||
            cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true }
    }.getOrDefault(false)

    /** Asks Gemini. Returns its text; throws [QuotaReached] on a 429, or another exception otherwise. */
    override suspend fun chat(systemPrompt: String, message: String, maxTokens: Int): String = withContext(Dispatchers.IO) {
        val key = keys.get(BrainKeys.GEMINI) ?: throw IllegalStateException("no Gemini key")
        runModels(modelsToTry(key), key, systemPrompt, message, maxTokens, remember = true)
    }

    /**
     * The AI council (Rex asked): one model drafts, then a second, independent model reviews it for
     * mistakes/gaps and writes the best final answer. Uses two different models from the key when it
     * has them (a real second opinion), else the same model reviews its own draft. Two cloud calls,
     * so it spends the free quota faster — that's why it's a switch. If the review can't run (quota,
     * error) the draft is returned, so the council never leaves Rex worse off than solo.
     */
    suspend fun council(systemPrompt: String, message: String, onStage: (String) -> Unit): String =
        withContext(Dispatchers.IO) {
            val key = keys.get(BrainKeys.GEMINI) ?: throw IllegalStateException("no Gemini key")
            onStage("Drafting an answer…")
            val draft = runModels(modelsToTry(key), key, systemPrompt, message, remember = true)
            onStage("A second AI is reviewing the answer…")
            try {
                // Prefer a different model than the one that drafted, for a genuine second opinion.
                val order = alternateOrder(modelsToTry(key), working)
                runModels(order, key, systemPrompt, reviewMessage(message, draft), remember = false)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Council review failed; keeping the draft", e)
                draft // the draft already cost a call and is a good answer on its own
            }
        }

    /** Tries each model in order; returns the first answer. [remember] records the model that worked. */
    private fun runModels(models: List<String>, key: String, systemPrompt: String, message: String, maxTokens: Int = 1536, remember: Boolean): String {
        var lastError: Exception? = null
        var quota: QuotaReached? = null
        for (model in models) {
            try {
                val answer = call(model, key, systemPrompt, message, maxTokens)
                if (remember) working = model
                return answer
            } catch (e: QuotaReached) {
                rest(model)
                quota = e // this model's free limit: the next model has its own
            } catch (e: ModelNotFound) {
                lastError = e // that model id isn't available to this key; try the next
                if (working == model) working = null
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw quota ?: lastError ?: IllegalStateException("Gemini didn't answer")
    }

    private fun rest(model: String) {
        resting[model] = System.currentTimeMillis() + REST_MS
        if (working == model) working = null
    }

    private class ModelNotFound(message: String) : Exception(message)

    /** Asks the key for its models now (Call Keeper does it while the phone still rings, so the first turn is quick). */
    suspend fun warmUp() = withContext(Dispatchers.IO) { runCatching { keys.get(BrainKeys.GEMINI)?.let { modelsToTry(it) } } }

    /** The models to try, best first: the last working one, then everything the key lists. */
    private fun modelsToTry(key: String): List<String> {
        val discovered = cachedModels ?: discoverModels(key).also { if (it.isNotEmpty()) cachedModels = it }
        val all = discovered.ifEmpty { FALLBACK_MODELS }
        // Resting models (a recent 429) go last, so the others are tried first.
        val now = System.currentTimeMillis()
        val base = all.filter { (resting[it] ?: 0L) <= now } + all.filter { (resting[it] ?: 0L) > now }.sortedBy { resting[it] }
        val w = working
        return if (w != null && base.contains(w) && (resting[w] ?: 0L) <= now) listOf(w) + base.filter { it != w } else base
    }

    /** Asks the key which models it has; keeps the chat models, best first. Empty if it can't ask. */
    private fun discoverModels(key: String): List<String> = runCatching {
        val url = URL("$BASE/models?key=$key&pageSize=1000")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 20_000
        }
        try {
            if (conn.responseCode != 200) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                Log.w(TAG, "ListModels ${conn.responseCode}: ${err.take(200)}")
                return@runCatching emptyList<String>()
            }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val arr = json.optJSONArray("models") ?: return@runCatching emptyList<String>()
            val ids = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val methods = m.optJSONArray("supportedGenerationMethods")
                val supportsChat = methods != null &&
                    (0 until methods.length()).any { methods.optString(it) == "generateContent" }
                if (!supportsChat) continue
                val name = m.optString("name").removePrefix("models/")
                if (name.isNotEmpty()) ids.add(name)
            }
            ids.sortedByDescending { score(it) }
        } finally {
            conn.disconnect()
        }
    }.getOrDefault(emptyList())

    /** Ranks models for chat: prefer newer "flash" (fast, big free quota), avoid preview/dated ones. */
    private fun score(id: String): Int {
        var s = when {
            id.contains("flash-lite") -> 80
            id.contains("flash") -> 100
            id.contains("pro") -> 50
            else -> 10
        }
        // "2.5" -> +25, "2.0" -> +20, a future "3.0" -> +30: newer wins.
        Regex("""(\d+)\.(\d+)""").find(id)?.let { s += it.groupValues[1].toInt() * 10 + it.groupValues[2].toInt() }
        if (id.contains("preview") || id.contains("exp")) s -= 25
        if (id.contains("thinking")) s -= 10
        if (Regex("""-\d{3,}$""").containsMatchIn(id)) s -= 5 // a dated snapshot; prefer the clean alias
        return s
    }

    /** True if [model]'s "x.y" version is at least [major].[minor] (e.g. gemini-2.5-flash ≥ 2.5). */
    private fun versionAtLeast(model: String, major: Int, minor: Int): Boolean =
        Regex("""(\d+)\.(\d+)""").find(model)?.let {
            val hi = it.groupValues[1].toInt()
            hi > major || (hi == major && it.groupValues[2].toInt() >= minor)
        } == true

    /** Asks Gemini with an image (base64 JPEG/PNG) attached, so XARVIS Code can "see" a screenshot. */
    suspend fun chatWithImage(systemPrompt: String, message: String, imageB64: String, mime: String, maxTokens: Int): String =
        withContext(Dispatchers.IO) {
            val key = keys.get(BrainKeys.GEMINI) ?: throw IllegalStateException("no Gemini key")
            var lastError: Exception? = null
            var quota: QuotaReached? = null
            for (model in modelsToTry(key)) {
                try {
                    val a = call(model, key, systemPrompt, message, maxTokens, imageB64, mime)
                    working = model
                    return@withContext a
                } catch (e: QuotaReached) { rest(model); quota = e } // the next model has its own free limit
                catch (e: ModelNotFound) { lastError = e; if (working == model) working = null }
                catch (e: Exception) { lastError = e }
            }
            throw quota ?: lastError ?: IllegalStateException("Gemini didn't answer")
        }

    /** A live call's answer: the text, the model that gave it, and how each model tried did (for the call log). */
    class QuickAnswer(val text: String?, val model: String, val notes: String)

    /**
     * One fast answer for a live phone call (Call Keeper). The 12 Dec tests: the chat path took 47 s; then three
     * models one after another each hit a 12-s timeout. So now up to four fast models are asked in a staggered race
     * (the favourite at once, the next 1.5 s later, and so on) and the first good answer wins; thinking is off (or
     * minimal on 3.x), 12 s per model, 20 s in all. The slower requests finish on their own in the background.
     */
    /** [audioB64] null: text only (a Bixby text call gives her words as text). */
    suspend fun quickWithAudio(systemPrompt: String, message: String, audioB64: String?, mime: String?, maxTokens: Int): QuickAnswer {
        val key = keys.get(BrainKeys.GEMINI) ?: return QuickAnswer(null, "", "no Gemini key")
        val models = withContext(Dispatchers.IO) { com.xarvis.ai.calls.KeeperLogic.callModels(modelsToTry(key), quickWorking).take(4) }
        val notes = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val winner = kotlinx.coroutines.CompletableDeferred<Pair<String, String>?>()
        val left = java.util.concurrent.atomic.AtomicInteger(models.size)
        val began = System.currentTimeMillis()
        val race = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        models.forEachIndexed { i, model ->
            race.launch {
                delay(i * 1_500L)
                if (!winner.isCompleted) {
                    val t0 = System.currentTimeMillis()
                    try {
                        val a = call(model, key, systemPrompt, message, maxTokens, audioB64, mime, quick = true)
                        notes += "$model ${System.currentTimeMillis() - t0} ms"
                        winner.complete(a to model)
                    } catch (e: Exception) {
                        if (e is QuotaReached) rest(model)
                        notes += "$model failed after ${System.currentTimeMillis() - t0} ms (${e.message?.take(60)})"
                    }
                }
                if (left.decrementAndGet() == 0) winner.complete(null)
            }
        }
        val got = withTimeoutOrNull(20_000) { winner.await() }
        if (got != null) quickWorking = got.second
        return QuickAnswer(got?.first, got?.second.orEmpty(), "${notes.joinToString("; ")} [${System.currentTimeMillis() - began} ms in all]")
    }

    private fun call(
        model: String, key: String, systemPrompt: String, message: String, maxTokens: Int,
        imageB64: String? = null, mime: String? = null, quick: Boolean = false,
    ): String {
        val url = URL("$BASE/models/$model:generateContent?key=$key")
        val gen = JSONObject().put("maxOutputTokens", maxTokens).put("temperature", 0.7)
        // 2.5+ flash "thinks" first, and thinking counts against maxOutputTokens: unbounded, it once used the whole
        // budget and left no text. So it gets a fixed thinking budget and that much more room on top (Rex, 14 Nov 2026:
        // "make it strong in logic" — with thinking off, answers were quick but shallow).
        if (quick) {
            // A phone call can't wait for thinking: 2.5 turns it off with a 0 budget; 3.x only goes down to "low".
            if (versionAtLeast(model, 3, 0)) gen.put("thinkingConfig", JSONObject().put("thinkingLevel", "minimal"))
            else if (versionAtLeast(model, 2, 5)) gen.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        } else if (model.contains("flash") && (model.contains("latest") || versionAtLeast(model, 2, 5))) {
            gen.put("thinkingConfig", JSONObject().put("thinkingBudget", THINKING_BUDGET))
            gen.put("maxOutputTokens", maxTokens + THINKING_BUDGET)
        }
        val userParts = JSONArray().put(JSONObject().put("text", message))
        if (imageB64 != null) {
            userParts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", mime ?: "image/jpeg").put("data", imageB64)))
        }
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", userParts)))
            .put("generationConfig", gen)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = if (quick) 6_000 else 15_000
            readTimeout = if (quick) 12_000 else 45_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code == 429) throw QuotaReached("Gemini's free limit is used up for now")
            if (code == 404 || code == 400) throw ModelNotFound("model $model unavailable ($code)")
            if (code >= 400) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                Log.w(TAG, "Gemini $code: ${err.take(300)}")
                val why = Regex(""""message"\s*:\s*"([^"]{0,120})""").find(err)?.groupValues?.get(1)
                throw IllegalStateException("Gemini $code" + (why?.let { ": $it" } ?: ""))
            }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val parts = json.optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts")
            val text = buildString {
                if (parts != null) for (i in 0 until parts.length()) append(parts.optJSONObject(i)?.optString("text").orEmpty())
            }.trim()
            if (text.isEmpty()) throw IllegalStateException("Gemini returned nothing")
            return text
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        /** The model that answered the last live call quickly (Call Keeper); kept across calls. */
        @Volatile private var quickWorking: String? = null

        /** Tokens Gemini may think with before answering (a few seconds; enough for a real check of its reasoning). */
        private const val THINKING_BUDGET = 1024

        private const val TAG = "XarvisCloud"
        private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
        /** How long a model rests after a 429 before it's tried first again (free limits count per minute). */
        private const val REST_MS = 60_000L
        // Only used if the key can't be asked for its model list (the usual path is discovery).
        private val FALLBACK_MODELS = listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-flash-latest")

        /** Models to try for the council review: a different one than [drafted] first, then the rest. */
        internal fun alternateOrder(models: List<String>, drafted: String?): List<String> {
            if (drafted == null) return models
            return (models.filter { it != drafted } + models).distinct()
        }

        /** The prompt that turns a second model into an independent reviewer of the [draft]. */
        internal fun reviewMessage(question: String, draft: String): String = buildString {
            append("A user asked:\n\"").append(question).append("\"\n\n")
            append("Another assistant drafted this answer:\n\"").append(draft).append("\"\n\n")
            append("You are a second, independent expert giving a careful review. Check the draft for ")
            append("mistakes, missing points, and anything unclear, then write the best possible FINAL ")
            append("answer for the user. Keep what is good; fix what is wrong. ")
            append("Reply with ONLY the final answer — do not mention the draft, the review, or yourself.")
        }
    }
}
