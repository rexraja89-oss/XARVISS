package com.xarvis.ai.code

import android.content.Context
import com.xarvis.ai.XarvisApp
import com.xarvis.ai.mission.CrashLog
import com.xarvis.ai.task.TaskManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * XARVIS mends itself (Rex, 25 Dec 2026: "Fix…", for when Claude isn't there). Rex says what's wrong; the brain he put
 * first reads the crash report and the code, makes small edits ([SelfEdit]), GitHub builds and tests them, and only his
 * RELEASE puts them out as an update. It goes on when he leaves the screen; a notice tells him when it needs him.
 */
object Repair {
    const val OWNER = "rexraja89-oss"
    const val REPO = "XARVISS"

    /** [asks]: a question waiting for his words; [approve]: the tested change waits for his yes. */
    data class State(val busy: Boolean = false, val lines: List<String> = emptyList(), val step: String = "", val asks: String = "", val approve: Boolean = false)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var yes: CompletableDeferred<Boolean>? = null
    private var answer: CompletableDeferred<String>? = null

    private fun say(line: String) { _state.value = _state.value.let { it.copy(lines = (it.lines + line).takeLast(80), step = "") } }

    /** Starts mending; why it can't, or null. */
    fun start(context: Context, wrong: String): String? {
        val app = context.applicationContext as XarvisApp
        val core = app.core
        if (_state.value.busy) return "I'm already on a repair."
        if (wrong.trim().length < 8) return "Tell me what's wrong, in your own words."
        val token = core.githubKey() ?: return "I need the GitHub key first: ☰ → Control → XARVIS Code."
        if (!core.cloudReady()) return "I need the internet and a cloud brain for this (☰ → Brain)."
        _state.value = State(busy = true, lines = listOf("You: ${wrong.trim()}"))
        job = scope.launch {
            try {
                val crash = withContext(Dispatchers.IO) { runCatching { CrashLog.read(app) }.getOrDefault("") }
                val version = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionName }.getOrNull().orEmpty()
                val lessons = CodeLessons(app)
                GitHubAgent.run(
                    task = "Rex says this is wrong in XARVIS: ${wrong.trim()}\n\nFind the cause in the code and fix it with the smallest EDIT that does it. " +
                        "If nothing in the code is wrong (a setting, a missing key, no internet), ANSWER with what he should do.\n" +
                        "Installed version: $version on ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}.\n" +
                        "The last crash reports (maybe older than this problem):\n${crash.take(CRASH_CHARS)}",
                    cfg = GitHubAgent.Config(OWNER, REPO, "main", token, isSelf = true, hasRepo = true),
                    generate = core::generateCode,
                    step = { s -> scope.launch { _state.value = _state.value.copy(step = s) } },
                    say = { s -> say(s) },
                    approve = {
                        val d = CompletableDeferred<Boolean>().also { yes = it }
                        _state.value = _state.value.copy(approve = true)
                        TaskManager.notice(app, "🛠 Repair ready", "Tested and working. Open Repair XARVIS to release it.")
                        d.await().also { _state.value = _state.value.copy(approve = false) }
                    },
                    web = core::codeWebSearch, readUrl = core::codeWebRead, makeDoc = core::codeMakeDoc,
                    ask = { q ->
                        val d = CompletableDeferred<String>().also { answer = it }
                        say("❓ $q")
                        _state.value = _state.value.copy(asks = q)
                        TaskManager.notice(app, "🛠 Repair: a question", q)
                        d.await().also { a -> _state.value = _state.value.copy(asks = ""); say("You: $a") }
                    },
                    memory = object : GitHubAgent.Memory {
                        override fun lessons(): String = lessons.forPrompt()
                        override fun learn(lines: List<String>) = lessons.learn(lines)
                    },
                    askFirst = false,
                )
                if (!_state.value.lines.last().startsWith("Released")) TaskManager.notice(app, "🛠 Repair", _state.value.lines.last().take(200))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                say("Something went wrong: ${e.message}. Nothing was released.")
            } finally {
                _state.value = _state.value.copy(busy = false, step = "", asks = "", approve = false)
            }
        }
        return null
    }

    fun decide(release: Boolean) { yes?.complete(release) }
    fun reply(text: String) { answer?.complete(text) }

    fun stop() {
        if (!_state.value.busy) return
        job?.cancel()
        say("Stopped. Nothing was released.")
    }

    /** Takes back the newest change of the app's code and releases that as a new version (GitHub does it: undo.yml). */
    suspend fun undo(context: Context): String {
        val token = (context.applicationContext as XarvisApp).core.githubKey() ?: return "I need the GitHub key first: ☰ → Control → XARVIS Code."
        val r = withContext(Dispatchers.IO) { XarvisCode.dispatchWorkflow(token, OWNER, REPO, "undo.yml", emptyMap()) }
        return if (r.ok) "Undoing the last change. In about 10 minutes XARVIS Updater shows a new version: that is the old code again."
        else "Couldn't start it: ${r.message}"
    }

    private const val CRASH_CHARS = 5_000
}
