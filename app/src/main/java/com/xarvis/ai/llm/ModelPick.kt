package com.xarvis.ai.llm

import org.json.JSONObject

/**
 * Which models a provider offers today (Rex, 25 Dec 2026: XARVIS must manage without Claude). Names written into the
 * code get retired one day and then nobody would be there to change them, so XARVIS asks the provider (GET /models)
 * and picks for itself. Pure, unit-tested.
 */
object ModelPick {
    data class Model(val id: String, val sees: Boolean?, val free: Boolean?)

    /** The provider's answer to GET /models: ids, whether they take pictures and whether they're free (null = not said). */
    fun parse(json: String): List<Model> = runCatching {
        val arr = runCatching { JSONObject(json).optJSONArray("data") }.getOrNull() ?: org.json.JSONArray(json)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id").ifBlank { return@mapNotNull null }
            val inputs = o.optJSONObject("architecture")?.optJSONArray("input_modalities") ?: o.optJSONArray("supported_input_modalities")
            val caps = o.optJSONObject("capabilities")
            val sees = when {
                inputs != null -> (0 until inputs.length()).any { inputs.optString(it) == "image" }
                caps != null && caps.has("vision") -> caps.optBoolean("vision")
                else -> null
            }
            val price = o.optJSONObject("pricing")
            val free = when {
                id.endsWith(":free") -> true
                price != null && price.has("prompt") -> price.optString("prompt").toDoubleOrNull() == 0.0 && price.optString("completion").toDoubleOrNull() == 0.0
                else -> null
            }
            Model(id, sees, free)
        }
    }.getOrDefault(emptyList())

    private val NOT_CHAT = Regex("""(?i)whisper|allam|tts|speech|audio|embed|guard|moderation|rerank|ocr|image-gen|-image|-live|native-audio|robotics|computer-use|flux|stable-diffusion|dall|transcri|realtime|safeguard|orpheus|lyria|imagen|veo""")
    /** Whether [id] is a model one can talk to (not one for pictures, voices…). */
    fun chats(id: String): Boolean = !NOT_CHAT.containsMatchIn(id)

    private val THINKS = Regex("""(?i)gpt-oss|qwen-?3|deepseek-r1|reason|thinking|nemotron|magistral|glm-[45]""")

    /** Models that think first and spend their answer's room on it: they need more of it, or nothing is left to say. */
    fun thinks(id: String): Boolean = THINKS.containsMatchIn(id)

    /** The answer without what a model thought aloud. */
    fun spoken(text: String): String = text.replace(Regex("""(?s)^\s*<think>.*?</think>"""), "").trim()

    /**
     * How long to leave a provider alone after "too many requests", in ms: its Retry-After header, or the time in its
     * message ("try again in 7m12.5s", "retryDelay": "23s"); an hour for a limit counted per day. Null when it doesn't say.
     */
    fun comeBack(header: String?, body: String): Long? {
        if (Regex("""(?i)per ?day|\(TPD\)|\(RPD\)|free-models-per-day""").containsMatchIn(body)) return 3_600_000L
        val said = header?.trim()?.toDoubleOrNull()
            ?: Regex("""(?i)(?:try again in|retryDelay"\s*:\s*")\s*(?:(\d+)m)?(\d+(?:\.\d+)?)(ms|s)""").find(body)?.let {
                (it.groupValues[1].toDoubleOrNull() ?: 0.0) * 60 + it.groupValues[2].toDouble() / (if (it.groupValues[3].lowercase() == "ms") 1000 else 1)
            } ?: return null
        return (said * 1000).toLong().coerceIn(2_000L, 3_600_000L)
    }

    private val SEES = Regex("""(?i)llama-4|vision|[-/]vl|qwen[\d.]*-vl|pixtral|gemma-[34]|maverick|scout|gpt-4o|gpt-4\.1|gpt-5|gemini|mistral-(?:small|medium)-(?:latest|3)""")

    fun canSee(m: Model): Boolean = m.sees ?: SEES.containsMatchIn(m.id)

    /** Bigger and general first; previews and tiny ones later. */
    private fun score(id: String): Int {
        val n = id.lowercase()
        var s = 0
        Regex("""(\d{1,4})b\b""").find(n)?.let { s += minOf(it.groupValues[1].toInt(), 400) / 4 }
        if (Regex("""large|versatile|maverick|instruct""").containsMatchIn(n)) s += 20
        if (Regex("""preview|beta|-exp""").containsMatchIn(n)) s -= 15
        if (Regex("""tiny|nano|-mini|instant|\b[1-4]b\b""").containsMatchIn(n)) s -= 30
        return s
    }

    /**
     * The models to try: the known good names that still exist, then the best of what the provider lists. [paidOk]
     * false keeps to models marked free where the provider sells both kinds. [listed] empty (the provider couldn't be
     * asked) gives the known names as they are. [seeing]: only models that take pictures.
     */
    fun order(known: List<String>, listed: List<Model>, seeing: Boolean = false, discover: Boolean = true): List<String> {
        if (listed.isEmpty() || !discover) {
            return if (seeing) known.filter { id -> listed.firstOrNull { it.id == id }?.let { canSee(it) } ?: SEES.containsMatchIn(id) } else known
        }
        val sellsBoth = listed.any { it.free == true }
        val usable = listed.filter { !NOT_CHAT.containsMatchIn(it.id) && (!sellsBoth || it.free == true) && (!seeing || canSee(it)) }
        val ids = usable.map { it.id }.toSet()
        return (known.filter { it in ids } + usable.sortedByDescending { score(it.id) }.map { it.id }).distinct().take(MAX)
    }

    private const val MAX = 6

    /** An address Rex pastes for a brain of his own → the base before "/chat/completions"; null when it isn't one. */
    fun base(address: String): String? {
        val a = address.trim().trimEnd('/').removeSuffix("/chat/completions").removeSuffix("/models").trimEnd('/')
        val url = if (a.contains("://")) a else "https://$a"
        return url.takeIf { Regex("""^https://[A-Za-z0-9.-]+\.[A-Za-z]{2,}(?::\d+)?(?:/[A-Za-z0-9._/-]*)?$""").matches(it) }
    }

    /** [ids] with [first] at the front (when it's there). */
    fun <T> withFirst(items: List<T>, first: String, id: (T) -> String): List<T> =
        items.filter { id(it) == first } + items.filter { id(it) != first }
}
