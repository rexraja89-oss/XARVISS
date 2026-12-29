package com.xarvis.ai.llm

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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

    /** "Gemini: free limit used up · Groq: answered in 0.8 s", for ☰ → BRAIN and the live line's `state`. */
    fun report(): String = enabled().joinToString(" · ") { "${it.label}: ${healthOf(it)}" }.ifBlank { "no cloud brain has a key" }

    /** True when some brain with a key can look at a screenshot. */
    fun canSee(freeOnly: Boolean = false): Boolean = brains(freeOnly).any { it.sees() }

    /** Whether looking is worth trying now: false while every brain that sees is resting. */
    fun sightAwake(freeOnly: Boolean = false): Boolean = brains(freeOnly).any { it.sees() && awake(it, "see") }

    /** The first brain that can see and answers. */
    suspend fun see(systemPrompt: String, message: String, imageB64: String, mime: String, maxTokens: Int, freeOnly: Boolean = false): Answer =
        firstSight(brains(freeOnly), systemPrompt, message, imageB64, mime, maxTokens)

    /**
     * [freeOnly]: never a brain that costs Rex money (26 Dec 2026: a phone job asks at every step, and with the free
     * ones busy its screenshots went to his paid OpenAI credit). For jobs that ask many times: phone jobs, XARVIS Code.
     */
    private fun brains(freeOnly: Boolean): List<Brain> = enabled().filter { !freeOnly || it.free }

    /** In how many ms the first free brain may be asked again (0 = one is awake now). */
    fun freeAgainIn(): Long = brains(true).minOfOrNull { ((health["${it.id}/chat"]?.until ?: 0L) - now()).coerceAtLeast(0L) } ?: 0L

    /** True if any free brain has a key. */
    fun anyFreeKey(): Boolean = brains(true).isNotEmpty()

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
    suspend fun chat(systemPrompt: String, message: String, maxTokens: Int = 1536, freeOnly: Boolean = false, onStage: (String) -> Unit): Answer =
        firstAnswer(brains(freeOnly), systemPrompt, message, maxTokens, onStage)

    /**
     * Council: one brain drafts, a different brain reviews and writes the best final answer. With
     * only Gemini, it uses Gemini's two models; with more brains, it's a real multi-company review.
     */
    suspend fun council(systemPrompt: String, message: String, onStage: (String) -> Unit): Answer {
        val e = brains(freeOnly = true).ifEmpty { enabled() } // two answers for one question: not on Rex's paid credit
        if (e.size == 1 && e[0] === gemini) {
            return Answer(gemini.council(systemPrompt, message, onStage), "Gemini · council")
        }
        return councilOf(e, systemPrompt, message, onStage)
    }

    /** "Ask the council …": several free brains at once, then one compares them ([Panel]). */
    suspend fun panel(question: String, pages: String, onStage: (String) -> Unit): Panel.Result =
        Panel.ask(awakeFirst(brains(freeOnly = true), "chat"), question, pages, onStage)

    companion object {
        /** The key id of Rex's own brain ([Own]). */
        const val OWN = "own"

        // ---- how each brain is doing (25 Dec 2026: a phone job asks a brain at every step, and waiting for the same
        // closed or slow ones each time took minutes) ----
        private class Health(val until: Long, val fails: Int, val line: String)
        private val health = java.util.concurrent.ConcurrentHashMap<String, Health>()
        private const val REST_MS = 3 * 60_000L
        private const val MAX_REST_MS = 60 * 60_000L
        /** After this long no further brain is tried. */
        private const val PATIENCE_MS = 75_000L
        /** A brain that hasn't answered by now gets company: the next free one is asked too, and the first answer counts. */
        private const val HEDGE_MS = 8_000L
        /** The same for one step of a phone job, asked again and again. */
        private const val QUICK_HEDGE_MS = 3_000L
        private fun now() = System.nanoTime() / 1_000_000

        /** Asked last from now on: 3 minutes, then 6, 12… up to an hour while it keeps failing. */
        private fun rest(b: Brain, what: String, line: String, waitMs: Long? = null) {
            health.compute("${b.id}/$what") { _, h ->
                val fails = (h?.fails ?: 0) + 1
                // A limit counted per minute is over soon: the company says when.
                val ms = waitMs?.coerceIn(2_000L, MAX_REST_MS) ?: minOf(REST_MS shl (fails - 1).coerceAtMost(6), MAX_REST_MS)
                Health(now() + ms, if (waitMs != null) fails - 1 else fails, line + (waitMs?.let { " (again in ${ms / 1000} s)" } ?: ""))
            }
        }
        private fun awake(b: Brain, what: String) = (health["${b.id}/$what"]?.until ?: 0L) <= now()
        internal fun awakeFirst(brains: List<Brain>, what: String): List<Brain> = brains.sortedBy { !awake(it, what) }
        /** Every brain is asked again at once (a new key, a new choice; tests). */
        internal fun wakeAll() = health.clear()

        internal fun healthOf(b: Brain): String = listOf("chat", "see").mapNotNull { w -> health["${b.id}/$w"]?.let { (if (w == "see") "pictures: " else "") + it.line } }.joinToString("; ").ifBlank { "not asked yet" }

        /**
         * Asks the brains one after another and returns the first answer. The next one starts when one fails, or when it's
         * slow ([hedgeMs]). A brain that costs money is only asked when every free one before it has failed.
         */
        internal suspend fun <T> race(
            brains: List<Brain>, what: String, hedgeMs: Long = HEDGE_MS, patienceMs: Long = PATIENCE_MS, starting: (Int, Brain) -> Unit = { _, _ -> }, call: suspend (Brain) -> T,
        ): Pair<T, Brain> {
            val queue = ArrayDeque(awakeFirst(brains, what))
            val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
            val answers = Channel<Triple<Brain, Result<T>, Long>>(Channel.UNLIMITED)
            val running = LinkedHashSet<Brain>()
            var asked = 0
            val over = java.util.concurrent.atomic.AtomicBoolean(false)
            var lastError: Throwable? = null
            var quota: QuotaReached? = null
            fun start() {
                val b = queue.removeFirst()
                running += b
                starting(asked++, b)
                val t0 = now()
                scope.launch {
                    val said = runCatching { call(b) }
                    val ms = now() - t0
                    answers.trySend(Triple(b, said, ms))
                    // Too late to count, but how it really ended is worth knowing (a used-up limit looks like slowness).
                    if (over.get()) {
                        val why = said.exceptionOrNull()?.let { if (it is QuotaReached) "free limit used up" else "failed: ${(it.message ?: it.javaClass.simpleName).take(90)}" } ?: "answered too late"
                        health.computeIfPresent("${b.id}/$what") { _, h -> if (h.until == 0L) h else Health(h.until, h.fails, "$why after ${ms / 1000} s") }
                    }
                }
            }
            val from = now()
            val until = from + patienceMs
            try {
                if (queue.isNotEmpty()) start()
                while (running.isNotEmpty()) {
                    val left = until - now()
                    if (left <= 0) break
                    val company = queue.firstOrNull()?.let { it.free && awake(it, what) } == true
                    val got = withTimeoutOrNull(if (company) minOf(left, hedgeMs) else left) { answers.receive() }
                    if (got == null) {
                        if (company) start()
                        continue
                    }
                    val (b, result, ms) = got
                    running -= b
                    if (result.isSuccess) {
                        health["${b.id}/$what"] = Health(0, 0, "answered in ${"%.1f".format(java.util.Locale.US, ms / 1000.0)} s")
                        running.forEach { rest(it, what, "too slow (over ${(now() - from) / 1000} s)") }
                        return result.getOrThrow() to b
                    }
                    val e = result.exceptionOrNull()!!
                    if (e is QuotaReached) quota = e
                    lastError = e
                    rest(b, what, if (e is QuotaReached) "free limit used up" else "failed: ${(e.message ?: e.javaClass.simpleName).take(90)}", (e as? QuotaReached)?.waitMs)
                    val next = queue.firstOrNull()
                    if (next != null && (next.free || running.isEmpty())) start()
                }
                running.forEach { rest(it, what, "no answer in ${patienceMs / 1000} s") }
            } finally {
                over.set(true) // a call on the way can't be cut off; nobody waits for it any more
            }
            throw quota ?: lastError ?: IllegalStateException("no cloud brain answered")
        }

        internal suspend fun firstSight(brains: List<Brain>, system: String, message: String, imageB64: String, mime: String, maxTokens: Int): Answer {
            val seeing = brains.filter { it.sees() }
            if (seeing.isEmpty()) throw IllegalStateException("no brain that can see pictures")
            val (text, b) = race(seeing, "see") { it.chatWithImage(system, message, imageB64, mime, maxTokens) }
            return Answer(text, b.label)
        }

        /** Tries each brain in order; returns the first answer. Shared so it can be unit-tested. */
        internal suspend fun firstAnswer(
            brains: List<Brain>, systemPrompt: String, message: String, maxTokens: Int = 1536, onStage: (String) -> Unit,
        ): Answer {
            if (brains.isEmpty()) throw IllegalStateException("no cloud brain")
            val big = maxTokens > 2_000 // a whole file: the best brain gets its time, a quicker weak one doesn't win
            val (text, b) = race(brains, "chat", if (big) 90_000L else if (maxTokens <= 500) QUICK_HEDGE_MS else HEDGE_MS, if (big) 240_000L else PATIENCE_MS, starting = { i, b -> onStage(if (i == 0) "Thinking…" else "Asking ${b.label}…") }) { it.chat(systemPrompt, message, maxTokens) }
            return Answer(text, b.label)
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
