package com.xarvis.ai.llm

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException

/**
 * The backup brain chain (Rex asked, Phase 1): Gemini first, then other free brains, then Rex's
 * OpenAI credit. [chat] tries them in order and falls to the next when one runs out of free quota
 * or errors, so XARVIS keeps answering; if they all fail the agent drops to on-device Gemma.
 *
 * Every brain keeps its own key in the Keystore. Keys are entered by Rex in ☰ → BRAIN and only ever
 * sent to their own provider. Nothing is hard-coded or logged.
 */
class BrainChain(context: Context) {

    private val appContext = context.applicationContext

    /** Gemini is special (its own API + model discovery + two-model council); the rest are OpenAI-style. */
    val gemini = CloudLlm(appContext)

    private val backupBrains: List<Brain> = listOf(
        OpenAiCompat(
            appContext, "groq", "Groq", "https://api.groq.com/openai/v1",
            listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant"),
            "console.groq.com → API Keys. Free, no card.",
        ),
        OpenAiCompat(
            appContext, "deepseek", "DeepSeek", "https://api.deepseek.com",
            listOf("deepseek-chat", "deepseek-reasoner"),
            "platform.deepseek.com → API keys. Small paid credit; excellent at coding.",
            discover = false,
        ),
        OpenAiCompat(
            appContext, "mistral", "Mistral", "https://api.mistral.ai/v1",
            listOf("codestral-latest", "mistral-large-latest"),
            "console.mistral.ai → API Keys. Free tier; Codestral is built for code.",
        ),
        OpenAiCompat(
            appContext, "together", "Together", "https://api.together.xyz/v1",
            listOf("Qwen/Qwen2.5-Coder-32B-Instruct", "meta-llama/Llama-3.3-70B-Instruct-Turbo-Free"),
            "api.together.ai → Settings → API Keys. Free credit; strong coding models.",
        ),
        OpenAiCompat(
            appContext, "openrouter", "OpenRouter", "https://openrouter.ai/api/v1",
            listOf("qwen/qwen-2.5-coder-32b-instruct:free", "meta-llama/llama-3.3-70b-instruct:free"),
            "openrouter.ai → Keys. Free models, no card.",
            mapOf("X-Title" to "XARVIS"),
        ),
        OpenAiCompat(
            appContext, "github", "GitHub Models", "https://models.github.ai/inference",
            listOf("openai/gpt-4o-mini", "gpt-4o-mini"),
            "github.com → Settings → Developer settings → tokens. Free.",
        ),
        OpenAiCompat(
            appContext, "openai", "OpenAI", "https://api.openai.com/v1",
            listOf("gpt-4o-mini", "gpt-4.1-mini"),
            "platform.openai.com → API keys. Uses your paid credit.",
            discover = false,
        ),
    )

    private val prefs = appContext.getSharedPreferences("brains", Context.MODE_PRIVATE)

    /**
     * A brain of Rex's own choice (25 Dec 2026: "swappable"): any company that speaks the common "chat/completions"
     * format, by its address and model name, so a brain that doesn't exist yet can join without new code.
     */
    data class Own(val name: String, val base: String, val model: String)

    fun own(): Own? = prefs.getString("ownBase", null)?.let { Own(prefs.getString("ownName", null) ?: "My brain", it, prefs.getString("ownModel", null) ?: "") }

    /** Saves Rex's own brain; what's wrong with it, or null when it's saved. */
    fun saveOwn(name: String, address: String, model: String, key: String): String? {
        val base = ModelPick.base(address) ?: return "The address must look like https://api.company.com/v1"
        if (model.isBlank()) return "Write the model's name too (it's on the company's page)."
        if (key.isBlank() && !BrainKeys(appContext).has(OWN)) return "Paste its key too."
        prefs.edit().putString("ownName", name.trim().ifBlank { "My brain" }).putString("ownBase", base).putString("ownModel", model.trim()).apply()
        if (key.isNotBlank()) BrainKeys(appContext).save(OWN, key.trim())
        ownBrain = null
        wakeAll()
        return null
    }

    fun clearOwn() {
        prefs.edit().remove("ownName").remove("ownBase").remove("ownModel").apply()
        BrainKeys(appContext).clear(OWN)
        if (first() == OWN) setFirst(BrainKeys.GEMINI)
        ownBrain = null
    }

    @Volatile private var ownBrain: Pair<Own, Brain>? = null

    // It may cost money (Rex's choice), so XARVIS never picks another of its models by itself.
    private fun ownAsBrain(): Brain? = own()?.let { o ->
        ownBrain?.takeIf { it.first == o }?.second
            ?: OpenAiCompat(appContext, OWN, o.name, o.base, listOf(o.model), "", discover = false).also { ownBrain = o to it }
    }

    /** The brain asked first (Gemini unless Rex chose another); the others stay behind it as backups. */
    fun first(): String = prefs.getString("first", null) ?: BrainKeys.GEMINI
    fun setFirst(id: String) { prefs.edit().putString("first", id).apply(); wakeAll() }

    private fun all(): List<Brain> = ModelPick.withFirst(listOf(gemini) + listOfNotNull(ownAsBrain()) + backupBrains, first()) { it.id }

    /** Brains with a key, in try-order. */
    private fun enabled(): List<Brain> = all().filter { it.hasKey() }

    /** The brains that have a key, in the order they're asked, for ☰ → BRAIN. */
    fun ready(): List<BrainInfo> = enabled().map { BrainInfo(it.id, it.label, it.keyHint, true) }

    /** True when some brain with a key can look at a screenshot. */
    fun canSee(): Boolean = enabled().any { it.sees() }

    /** The first brain that can see and answers. */
    suspend fun see(systemPrompt: String, message: String, imageB64: String, mime: String, maxTokens: Int): Answer =
        firstSight(enabled(), systemPrompt, message, imageB64, mime, maxTokens)

    /** True if any brain (Gemini or a backup) has a key. */
    fun anyKey(): Boolean = all().any { it.hasKey() }

    /** Connectivity, provider-agnostic (checks all networks so a VPN isn't read as offline). */
    fun online(): Boolean = runCatching {
        val cm = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true ||
            cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true }
    }.getOrDefault(false)

    // ---- key management for the settings UI ----
    /** The backup brains (not Gemini, which has its own section) for ☰ → BRAIN. */
    fun backups(): List<BrainInfo> = backupBrains.map { BrainInfo(it.id, it.label, it.keyHint, it.hasKey()) }
    fun saveBackupKey(id: String, key: String) { backupBrains.firstOrNull { it.id == id }?.saveKey(key); wakeAll() }
    fun clearBackupKey(id: String) { backupBrains.firstOrNull { it.id == id }?.clearKey() }

    /** One brain's answer and which brain(s) gave it (for the "via …" tag). */
    data class Answer(val text: String, val via: String)

    /** Solo: the first brain that answers, falling through the chain on quota/error. */
    suspend fun chat(systemPrompt: String, message: String, maxTokens: Int = 1536, onStage: (String) -> Unit): Answer =
        firstAnswer(enabled(), systemPrompt, message, maxTokens, onStage)

    /**
     * Council: one brain drafts, a different brain reviews and writes the best final answer. With
     * only Gemini, it uses Gemini's two models; with more brains, it's a real multi-company review.
     */
    suspend fun council(systemPrompt: String, message: String, onStage: (String) -> Unit): Answer {
        val e = enabled()
        if (e.size == 1 && e[0] === gemini) {
            return Answer(gemini.council(systemPrompt, message, onStage), "Gemini · council")
        }
        return councilOf(e, systemPrompt, message, onStage)
    }

    companion object {
        /** The key id of Rex's own brain ([Own]). */
        const val OWN = "own"

        /**
         * A brain that just failed (its free limit is used up, no answer) is asked last for a while: a job on the phone asks
         * a brain at every step, and knocking on the same closed door each time took minutes (seen 25 Dec 2026).
         */
        private val asleep = java.util.concurrent.ConcurrentHashMap<String, Long>()
        private const val REST_MS = 3 * 60_000L
        /** After this long no further brain is tried. */
        private const val PATIENCE_MS = 75_000L
        private fun now() = System.nanoTime() / 1_000_000
        private fun rest(b: Brain, what: String) { asleep["${b.id}/$what"] = now() + REST_MS }
        private fun woke(b: Brain, what: String) { asleep.remove("${b.id}/$what") }
        internal fun awakeFirst(brains: List<Brain>, what: String): List<Brain> = brains.sortedBy { (asleep["${it.id}/$what"] ?: 0L) > now() }
        /** Every brain is asked again at once (a new key, a new choice; tests). */
        internal fun wakeAll() = asleep.clear()

        internal suspend fun firstSight(brains: List<Brain>, system: String, message: String, imageB64: String, mime: String, maxTokens: Int): Answer {
            var lastError: Exception? = null
            var quota: QuotaReached? = null
            val until = now() + PATIENCE_MS
            for (b in awakeFirst(brains.filter { it.sees() }, "see")) {
                if (now() > until) break
                try {
                    return Answer(b.chatWithImage(system, message, imageB64, mime, maxTokens), b.label).also { woke(b, "see") }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: QuotaReached) {
                    rest(b, "see")
                    quota = e
                } catch (e: Exception) {
                    rest(b, "see")
                    lastError = e
                }
            }
            throw quota ?: lastError ?: IllegalStateException("no brain that can see pictures")
        }

        /** Tries each brain in order; returns the first answer. Shared so it can be unit-tested. */
        internal suspend fun firstAnswer(
            brains: List<Brain>, systemPrompt: String, message: String, maxTokens: Int = 1536, onStage: (String) -> Unit,
        ): Answer {
            if (brains.isEmpty()) throw IllegalStateException("no cloud brain")
            var lastError: Exception? = null
            val until = now() + PATIENCE_MS
            for ((i, b) in awakeFirst(brains, "chat").withIndex()) {
                if (now() > until) break
                try {
                    onStage(if (i == 0) "Thinking…" else "Switching to ${b.label}…")
                    return Answer(b.chat(systemPrompt, message, maxTokens), b.label).also { woke(b, "chat") }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    rest(b, "chat")
                    lastError = e // quota or error: try the next brain in the chain
                }
            }
            throw lastError ?: IllegalStateException("no cloud brain answered")
        }

        /** Draft with the first working brain, review with a different one (self-review if only one). */
        internal suspend fun councilOf(
            brains: List<Brain>, systemPrompt: String, message: String, onStage: (String) -> Unit,
        ): Answer {
            if (brains.isEmpty()) throw IllegalStateException("no cloud brain")
            onStage("Drafting an answer…")
            var drafter: Brain? = null
            var draft: String? = null
            var lastError: Exception? = null
            for (b in brains) {
                try {
                    draft = b.chat(systemPrompt, message); drafter = b; break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                }
            }
            val d = draft ?: throw (lastError ?: IllegalStateException("no draft"))
            val dr = drafter!!
            onStage("A second AI is reviewing the answer…")
            val reviewers = brains.filter { it !== dr }.ifEmpty { listOf(dr) }
            for (b in reviewers) {
                try {
                    val review = b.chat(systemPrompt, CloudLlm.reviewMessage(message, d))
                    return Answer(review, if (b === dr) "${dr.label} · council" else "${dr.label} + ${b.label}")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // this reviewer couldn't; try the next, else keep the draft below
                }
            }
            return Answer(d, "${dr.label} · council")
        }
    }
}
