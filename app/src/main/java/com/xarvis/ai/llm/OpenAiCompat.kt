package com.xarvis.ai.llm

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * A cloud brain that speaks the OpenAI "chat/completions" format — which Groq, Cerebras, OpenRouter,
 * GitHub Models and OpenAI all do. One class, parameterised by [base] URL, [models] to try (best
 * first) and the key [id]. Keys stay in the Keystore ([BrainKeys]); only sent to [base]'s provider.
 */
class OpenAiCompat(
    context: Context,
    override val id: String,
    override val label: String,
    private val base: String,
    private val models: List<String>,
    override val keyHint: String,
    private val extraHeaders: Map<String, String> = emptyMap(),
    /**
     * May XARVIS pick other models by itself when the known names are gone? Off where every model costs Rex money
     * (his OpenAI and DeepSeek credit): there only the cheap ones written here are ever used.
     */
    private val discover: Boolean = true,
) : Brain {

    override val free: Boolean get() = discover

    /** What the provider lists, asked once a day at most (and again when every name failed). */
    @Volatile private var listed: List<ModelPick.Model> = emptyList()
    @Volatile private var listedAt = 0L

    /** Models whose free limit is used up, until when (each has its own). */
    private val resting = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val keys = BrainKeys(context.applicationContext)

    override fun hasKey(): Boolean = keys.has(id)
    override fun saveKey(key: String) = keys.save(id, key)
    override fun clearKey() = keys.clear(id)

    override suspend fun chat(systemPrompt: String, message: String, maxTokens: Int): String = ask(systemPrompt, message, maxTokens, null, null)

    override fun sees(): Boolean = hasKey() && ((discover && listed.isEmpty()) || order(seeing = true).isNotEmpty())

    override suspend fun chatWithImage(systemPrompt: String, message: String, imageB64: String, mime: String, maxTokens: Int): String =
        ask(systemPrompt, message, maxTokens, imageB64, mime)

    private fun order(seeing: Boolean) = ModelPick.order(models, listed, seeing, discover)

    private suspend fun ask(systemPrompt: String, message: String, maxTokens: Int, imageB64: String?, mime: String?): String = withContext(Dispatchers.IO) {
        val key = keys.get(id) ?: throw IllegalStateException("no $label key")
        val seeing = imageB64 != null
        if (discover && (listed.isEmpty() || System.currentTimeMillis() - listedAt > DAY_MS)) list(key)
        var lastError: Exception? = null
        var quota: QuotaReached? = null
        val until = System.currentTimeMillis() + if (maxTokens > 2_000) 4 * BRAIN_MS else BRAIN_MS
        val now = System.currentTimeMillis()
        val all = order(seeing)
        val awake = all.filter { (resting[it] ?: 0L) <= now }
        if (all.isNotEmpty() && awake.isEmpty()) throw QuotaReached("$label's free limit is used up for now", all.minOf { resting[it] ?: now } - now)
        for (model in awake) {
            if (System.currentTimeMillis() > until) break
            try {
                return@withContext call(model, key, systemPrompt, message, maxTokens, imageB64, mime)
            } catch (e: QuotaReached) {
                resting[model] = System.currentTimeMillis() + (e.waitMs ?: 60_000L)
                if (quota == null || (e.waitMs ?: 60_000L) < (quota.waitMs ?: 60_000L)) quota = e // free limits are per model with most providers: the next one may still have room
            } catch (e: Exception) {
                lastError = e // that model isn't available or failed; try the next for this provider
            }
        }
        throw quota ?: lastError ?: IllegalStateException(if (seeing) "$label has no model that sees pictures" else "$label didn't answer")
    }

    /** Asks the provider which models it has now. A provider that can't say changes nothing. */
    private fun list(key: String) {
        listedAt = System.currentTimeMillis()
        runCatching {
            val conn = (URL("$base/models").openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Authorization", "Bearer $key")
                extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            try {
                if (conn.responseCode == 200) ModelPick.parse(conn.inputStream.bufferedReader().use { it.readText() }).takeIf { it.isNotEmpty() }?.let { listed = it }
            } finally {
                conn.disconnect()
            }
        }.onFailure { Log.w(TAG, "$label didn't list its models: ${it.javaClass.simpleName}") }
    }

    private class ModelNotFound(message: String) : Exception(message)

    private fun call(model: String, key: String, systemPrompt: String, message: String, maxTokens: Int, imageB64: String?, mime: String?): String {
        val url = URL("$base/chat/completions")
        val body = JSONObject()
            .put("model", model)
            .put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", systemPrompt))
                    .put(
                        JSONObject().put("role", "user").put(
                            "content",
                            if (imageB64 == null) message else JSONArray()
                                .put(JSONObject().put("type", "text").put("text", message))
                                .put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:${mime ?: "image/jpeg"};base64,$imageB64"))),
                        ),
                    ),
            )
            .put("max_tokens", maxTokens + if (ModelPick.thinks(model)) 1_000 else 0)
            .put("temperature", 0.7)
        if (model.contains("gpt-oss")) body.put("reasoning_effort", "low")
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = CloudLlm.readTimeout(maxTokens)
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer $key")
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code == 429) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                throw QuotaReached("$label's free limit is used up for now", ModelPick.comeBack(conn.getHeaderField("Retry-After"), err))
            }
            if (code == 404 || code == 400) throw ModelNotFound("model $model unavailable on $label ($code)")
            if (code >= 400) {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                Log.w(TAG, "$label $code: ${err.take(300)}")
                val why = Regex(""""message"\s*:\s*"([^"]{0,120})""").find(err)?.groupValues?.get(1)
                throw IllegalStateException("$label $code" + (why?.let { ": $it" } ?: ""))
            }
            val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val text = json.optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.takeIf { !it.isNull("content") }?.optString("content").orEmpty().let { ModelPick.spoken(it) }
            if (text.isEmpty()) throw IllegalStateException("$label returned nothing")
            return text
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val TAG = "XarvisCloud"
        /** No further model of this provider is tried after this long: the next brain gets its turn. */
        private const val BRAIN_MS = 25_000L
        private const val DAY_MS = 86_400_000L
    }
}
