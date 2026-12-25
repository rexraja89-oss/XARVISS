package com.xarvis.ai.llm

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** The cloud brain hit its free daily/rate limit; XARVIS falls back to Gemma on the phone. */
class QuotaReached(message: String, /** When the company says to come back, in ms; null when it doesn't say. */ val waitMs: Long? = null) : Exception(message)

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
        val until = System.currentTimeMillis() + if (maxTokens > 2_000) 4 * BRAIN_MS else BRAIN_MS
        for (model in models.take(MAX_MODELS)) {
            if (System.currentTimeMillis() > until) break
            try {
                val answer = call(model, key, systemPrompt, message, maxTokens)
                if (remember) working = model
                return answer
            } catch (e: QuotaReached) {
                rest(model, e.waitMs)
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

    private fun rest(model: String, waitMs: Long?) {
        resting[model] = System.currentTimeMillis() + (waitMs ?: REST_MS)
        if (working == model) working = null
    }

    private class ModelNotFound(message: String) : Exception(message)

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
                if (name.isNotEmpty() && ModelPick.chats(name)) ids.add(name)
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
    override fun sees(): Boolean = hasKey()

    override suspend fun chatWithImage(systemPrompt: String, message: String, imageB64: String, mime: String, maxTokens: Int): String =
        withContext(Dispatchers.IO) {
            val key = keys.get(BrainKeys.GEMINI) ?: throw IllegalStateException("no Gemini key")
            var lastError: Exception? = null
            var quota: QuotaReached? = null
            val until = System.currentTimeMillis() + BRAIN_MS
            for (model in modelsToTry(key).take(MAX_MODELS)) {
                if (System.currentTimeMillis() > until) break
                try {
                    val a = call(model, key, systemPrompt, message, maxTokens, imageB64, mime)
                    working = model
                    return@withContext a
                } catch (e: QuotaReached) { rest(model, e.waitMs); quota = e } // the next model has its own free limit
                catch (e: ModelNotFound) { lastError = e; if (working == model) working = null }
                catch (e: Exception) { lastError = e }
            }
            throw quota ?: lastError ?: IllegalStateException("Gemini didn't answer")
        }

    private fun call(model: String, key: String, systemPrompt: String, message: String, maxTokens: Int, imageB64: String? = null, mime: String? = null): String {
        val url = URL("$BASE/models/$model:generateContent?key=$key")
        val gen = JSONObject().put("maxOutputTokens", maxTokens).put("temperature", 0.7)
        // A whole page in one go: joining two halves is where code breaks (Gemini can write 65,000 tokens at once).
        if (maxTokens > 2_000 && (model.contains("latest") || versionAtLeast(model, 2, 5))) gen.put("maxOutputTokens", LONG_ANSWER)
        // 2.5+ flash "thinks" first, and thinking counts against maxOutputTokens: unbounded, it once used the whole
        // budget and left no text. So it gets a fixed thinking budget and that much more room on top (Rex, 14 Nov 2026:
        // "make it strong in logic" — with thinking off, answers were quick but shallow).
        if (model.contains("flash") && (model.contains("latest") || versionAtLeast(model, 2, 5))) {
            // One step of a phone job needs a quick answer, not a deep one.
            val think = if (maxTokens <= 500) THINKING_BUDGET / 2 else THINKING_BUDGET
            gen.put("thinkingConfig", JSONObject().put("thinkingBudget", think))
            gen.put("maxOutputTokens", if (maxTokens > 2_000) LONG_ANSWER else maxTokens + think)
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
            connectTimeout = 15_000
            readTimeout = readTimeout(maxTokens)
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code == 429) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw QuotaReached("Gemini's free limit is used up for now", ModelPick.comeBack(conn.getHeaderField("Retry-After"), err))
            }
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
        /** Tokens Gemini may think with before answering (a few seconds; enough for a real check of its reasoning). */
        private const val THINKING_BUDGET = 1024

        private const val LONG_ANSWER = 32_000

        /** A whole file of code takes a brain far longer to write than a sentence. */
        internal fun readTimeout(maxTokens: Int) = if (maxTokens > 2_000) 200_000 else 45_000

        /** A key lists dozens of models: after this many, or this long, the next brain gets its turn (resting ones go last). */
        private const val MAX_MODELS = 6
        private const val BRAIN_MS = 25_000L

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
