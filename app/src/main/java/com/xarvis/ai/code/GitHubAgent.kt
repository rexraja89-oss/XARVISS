package com.xarvis.ai.code

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The think-plan-execute agent for XARVIS Code. It works one action at a time — the brain emits an
 * action, XARVIS runs it and feeds the result back — so it can plan, research the web, read pages,
 * explore and edit a GitHub repo, write documents (PDF/Word/…), answer questions, and say honestly
 * when something can't be done. Repo edits go to a NEW branch, never the main code; editing XARVIS's
 * own repo needs Rex's approval. After a repo push it watches CI and fixes build errors (2 rounds).
 */
object GitHubAgent {

    /** [hasRepo] false means no repo is open — only web/doc/answer tools work (e.g. a research paper). */
    data class Config(val owner: String, val repo: String, val base: String, val token: String, val isSelf: Boolean, val hasRepo: Boolean)

    private const val MAX_STEPS = 30
    /** How much of the job so far the brain gets to see (a whole page of code must fit: 26 Dec 2026). */
    private const val MEMORY = 60_000
    private const val MAX_FIX_ROUNDS = 2
    /** Repairing XARVIS itself: more looking around, more rounds with the build. */
    private const val MAX_SELF_STEPS = 40
    private const val MAX_SELF_ROUNDS = 4
    private const val GUIDE = "docs/notes/00-repair-guide.md"
    private const val FILE_CHARS = 14_000

    /** What XARVIS Code remembers across jobs (CodeLessons on the phone). */
    interface Memory {
        fun lessons(): String
        fun learn(lines: List<String>)

        companion object {
            val NONE = object : Memory {
                override fun lessons() = ""
                override fun learn(lines: List<String>) {}
            }
        }
    }

    suspend fun run(
        task: String,
        cfg: Config,
        generate: suspend (String, String) -> String,
        step: (String) -> Unit,
        say: (String) -> Unit,
        approve: suspend (List<String>) -> Boolean,
        web: suspend (String) -> String,
        readUrl: suspend (String) -> String,
        makeDoc: suspend (String, String) -> String,
        ask: suspend (String) -> String,
        memory: Memory = Memory.NONE,
        /** XARVIS's own code: ask before the safe branch too (its release is always asked). */
        askFirst: Boolean = true,
        /** Runs a web page out of sight and says what's wrong with it (null: it can't be tried here). */
        tryPage: (suspend (String) -> List<String>)? = null,
    ): String? {
        val branch = "xarvis-code/" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val writes = LinkedHashMap<String, String>()
        val produced = ArrayList<String>()
        val transcript = StringBuilder()
        val summary = StringBuilder()

        // Memory (13 Nov 2026): the project's own notes come first, so work continues from what was done before.
        val notes = if (cfg.hasRepo && !cfg.isSelf) {
            withContext(Dispatchers.IO) { XarvisCode.getFile(cfg.token, cfg.owner, cfg.repo, ProjectMemory.FILE, cfg.base) }.takeIf { it.ok }?.data
        } else null
        val brief = Brief(Playbooks.forTask(task + "\n" + (notes ?: "")), memory.lessons())
        val code = Code(cfg, writes)
        val guide = if (cfg.isSelf) runCatching { code.all()[GUIDE] }.getOrNull() else null
        val instruction = if (guide != null) "$guide\n\nTASK: $task" else ProjectMemory.forPrompt(notes).let { if (it.isBlank()) task else "$it\n\nTASK: $task" }

        val outcome = agentLoop(cfg, code, brief, instruction, transcript, writes, produced, summary, generate, step, say, web, readUrl, makeDoc, ask)
        if (outcome is Loop.Answered) { say(outcome.text); return null }

        // What the brain learned on this job, for the next ones.
        memory.learn(ProjectMemory.lessonsIn(summary.toString()))

        val repoEdits = writes.isNotEmpty() && cfg.hasRepo
        if (!repoEdits) {
            if (produced.isEmpty()) say("I didn't manage to change anything this time, sir. Your project is as it was. Try once more, or ask for a smaller part of it first.")
            return null
        }

        if (!cfg.isSelf && tryPage != null) {
            for (round in 0..MAX_FIX_ROUNDS) {
                val wrong = pageProblems(code, writes, tryPage, step) ?: break
                if (wrong.isEmpty()) { step("It runs without errors ✓"); break }
                step("Found: " + wrong.joinToString("; ").take(400))
                if (round == MAX_FIX_ROUNDS) { say("I couldn't get the page to run without errors, so nothing was saved and your project is as it was. What's left: " + wrong.joinToString("; ").take(400)); return null }
                agentLoop(cfg, code, brief, "$instruction\n\nYour changes are made, but when the page was run: ${wrong.joinToString("; ")}. Fix that (READ shows the files as they are now), then DONE.",
                    transcript, writes, produced, summary, generate, step, say, web, readUrl, makeDoc, ask)
            }
        }

        // Never push a key or token into a repo.
        val leaks = writes.filter { (_, content) -> XarvisCode.secretsIn(content).isNotEmpty() }
        if (leaks.isNotEmpty()) {
            say("⛔ I didn't push anything: " + leaks.keys.joinToString(", ") + " would contain " +
                leaks.values.flatMap { XarvisCode.secretsIn(it) }.distinct().joinToString(", ") +
                ". Keys belong in the app's settings at run time, never in the code.")
            memory.learn(listOf("Never write an API key or token into a repo file; the user enters keys at run time."))
            return null
        }
        if (cfg.isSelf && askFirst) {
            say("This is XARVIS's own app. I want to change ${writes.size} file(s):\n• " + writes.keys.joinToString("\n• ") + "\n\nApprove to push them to a safe branch (never your main code)?")
            if (!approve(writes.keys.toList())) { say("Cancelled — nothing was changed."); return null }
        } else if (!cfg.isSelf) {
            // The project's notes get this job's line (they ride on the same branch).
            val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
            val done = ProjectMemory.withoutLessons(summary.toString()).ifBlank { "changed " + writes.keys.joinToString(", ") }
            writes[ProjectMemory.FILE] = ProjectMemory.update(notes, cfg.repo, stamp, task, "$done (branch $branch)")
        }

        step("Creating branch $branch…")
        val cb = withContext(Dispatchers.IO) { XarvisCode.createBranch(cfg.token, cfg.owner, cfg.repo, cfg.base, branch) }
        if (!cb.ok) { say("Couldn't create the branch: ${cb.message}"); return null }
        if (cfg.isSelf) {
            return ownCode(cfg, code, brief, branch, task, transcript, writes, produced, summary, generate, step, say, approve, web, readUrl, makeDoc, ask, memory)
        }
        var sha = save(cfg, branch, writes, task, step, say) ?: return null

        var round = 0
        while (round < MAX_FIX_ROUNDS) {
            val build = watchBuild(cfg, branch, step)
            when (build.first) {
                BuildState.NONE -> { finish(cfg, branch, sha, writes.keys, "", say, step, approve); return branch }
                BuildState.PASS -> { finish(cfg, branch, sha, writes.keys, "Build passed ✓\n", say, step, approve); return branch }
                BuildState.FAIL -> {
                    round++
                    say("The build failed. Reading the errors and fixing (round $round/$MAX_FIX_ROUNDS)…")
                    writes.clear(); transcript.setLength(0)
                    agentLoop(cfg, code, brief, "The build FAILED with these errors. Fix them:\n${build.second}", transcript, writes, produced, summary, generate, step, say, web, readUrl, makeDoc, ask, branch)
                    memory.learn(listOf("A change of mine once broke the build: ${build.second.lines().firstOrNull { it.isNotBlank() }?.take(160) ?: "see the CI errors"} — check that kind of thing before pushing."))
                    if (writes.isEmpty()) { say("I couldn't find a fix. The work is on branch $branch.\n" + done(cfg, branch)); return branch }
                    sha = save(cfg, branch, writes, "XARVIS Code: fix build", step, say) ?: return branch
                }
            }
        }
        say("Still failing after $MAX_FIX_ROUNDS fix attempts. The work is on branch $branch for you to look at.\n" + done(cfg, branch))
        return branch
    }

    /**
     * XARVIS's own code, after the first edit: one commit, a pull request (so GitHub builds and tests it), fixing what
     * the build says, and then Rex decides: his yes puts it into the main code, which releases it as an update.
     */
    private suspend fun ownCode(
        cfg: Config, code: Code, brief: Brief, branch: String, task: String, transcript: StringBuilder, writes: LinkedHashMap<String, String>,
        produced: MutableList<String>, summary: StringBuilder, generate: suspend (String, String) -> String, step: (String) -> Unit, say: (String) -> Unit,
        approve: suspend (List<String>) -> Boolean, web: suspend (String) -> String, readUrl: suspend (String) -> String,
        makeDoc: suspend (String, String) -> String, ask: suspend (String) -> String, memory: Memory,
    ): String? {
        // Only file names: this repo is public, and what Rex wrote may be personal.
        val title = "XARVIS repair: " + writes.keys.joinToString(", ") { it.substringAfterLast('/') }.take(80)
        val changed = LinkedHashSet<String>()
        var pull = ""
        fun giveUp() {
            // Leave nothing behind: without its branch the pull request closes by itself.
            XarvisCode.deleteBranch(cfg.token, cfg.owner, cfg.repo, branch)
        }
        for (round in 0..MAX_SELF_ROUNDS) {
            step("Saving the change on a safe branch…")
            val saved = withContext(Dispatchers.IO) { XarvisCode.commitAll(cfg.token, cfg.owner, cfg.repo, branch, writes, title) }
            val sha = saved.data
            if (!saved.ok || sha == null) { say("Couldn't save the change: ${saved.message}"); return null }
            changed += writes.keys
            code.keep(writes)
            if (pull.isEmpty()) {
                val pr = withContext(Dispatchers.IO) { XarvisCode.openPull(cfg.token, cfg.owner, cfg.repo, branch, cfg.base, title, "Made by XARVIS itself; released only when Rex approves.") }
                pull = pr.data ?: run { say("Couldn't start the test build: ${pr.message}"); return branch }
            }
            step("GitHub is building and testing it (about 5 minutes)…")
            val build = watchOwn(cfg, sha)
            if (build.first == BuildState.NONE) { say("I couldn't see how the build went. Nothing was released. The change waits here: https://github.com/${cfg.owner}/${cfg.repo}/pull/$pull"); return branch }
            if (build.first == BuildState.PASS) {
                say("The change is built and every test passed ✓\n• " + changed.joinToString("\n• ") + "\n\n" +
                    ProjectMemory.withoutLessons(summary.toString()).trim().take(700) + "\n\nRelease it as an update? You can undo it later.")
                if (!approve(changed.toList())) { withContext(Dispatchers.IO) { giveUp() }; say("Not released. XARVIS stays as it is."); return null }
                val m = withContext(Dispatchers.IO) { XarvisCode.mergePull(cfg.token, cfg.owner, cfg.repo, pull, sha) }
                if (!m.ok) { say("Couldn't release it: ${m.message}"); return branch }
                withContext(Dispatchers.IO) { giveUp() }
                say("Released ✓ The update is ready in about 10 minutes: open XARVIS Updater and tap Update. If it makes something worse: Undo.")
                return branch
            }
            memory.learn(listOf("A change of mine once broke XARVIS's build: ${build.second.lines().firstOrNull { it.isNotBlank() }?.take(160) ?: "see the errors"}"))
            if (round == MAX_SELF_ROUNDS) break
            say("The build found a mistake. Fixing it (${round + 1}/$MAX_SELF_ROUNDS)…")
            writes.clear(); transcript.setLength(0)
            agentLoop(
                cfg, code, brief, "TASK: $task\nYou already changed: ${changed.joinToString()}. The build FAILED with these errors. Fix them with EDIT (READ shows your changed files):\n${build.second.take(6000)}",
                transcript, writes, produced, summary, generate, step, say, web, readUrl, makeDoc, ask, branch,
            )
            if (writes.isEmpty()) break
        }
        withContext(Dispatchers.IO) { giveUp() }
        say("I couldn't get it right this time, so nothing was released and XARVIS stays as it is. Tell me more about what you see, or try again when a stronger brain is set first (☰ → Brain).")
        return null
    }

    private suspend fun watchOwn(cfg: Config, sha: String): Pair<BuildState, String> {
        repeat(150) { // up to 25 minutes: builds wait for each other
            kotlinx.coroutines.delay(10_000)
            val r = withContext(Dispatchers.IO) { XarvisCode.runFor(cfg.token, cfg.owner, cfg.repo, sha) }
            val parts = r.data?.split("|") ?: return@repeat
            if (parts.getOrNull(0) == "completed") {
                if (parts.getOrNull(1) == "success") return Pair(BuildState.PASS, "")
                val errs = withContext(Dispatchers.IO) { XarvisCode.buildErrors(cfg.token, cfg.owner, cfg.repo, sha) }
                return Pair(BuildState.FAIL, errs.ifBlank { "the build failed without saying why" })
            }
        }
        return Pair(BuildState.NONE, "")
    }

    /** The repo's code while a job runs: as it was, with the changes made so far on top. */
    private class Code(private val cfg: Config, private val writes: Map<String, String>) {
        private var files: MutableMap<String, String>? = null
        private val pushed = HashMap<String, String>()

        suspend fun all(): Map<String, String> = files ?: withContext(Dispatchers.IO) {
            XarvisCode.snapshot(cfg.token, cfg.owner, cfg.repo, cfg.base).toMutableMap()
        }.also { files = it }

        suspend fun text(path: String, branch: String?): String? = writes[path] ?: pushed[path] ?: files?.get(path)
            ?: withContext(Dispatchers.IO) { XarvisCode.getFile(cfg.token, cfg.owner, cfg.repo, path, branch) }.takeIf { it.ok }?.data

        /** As it was before this job (null: a new file). */
        suspend fun original(path: String): String? = runCatching { all()[path] }.getOrNull()
            ?: withContext(Dispatchers.IO) { XarvisCode.getFile(cfg.token, cfg.owner, cfg.repo, path, cfg.base) }.takeIf { it.ok }?.data

        suspend fun search(q: String): String = SelfEdit.search(all() + pushed + writes, q)
        fun keep(done: Map<String, String>) { pushed += done }
    }

    private sealed interface Loop { data class Answered(val text: String) : Loop; object Edited : Loop }

    /** What the brain gets besides the tools: the guides for this job and the lessons from earlier ones. */
    private class Brief(val knowledge: String, val lessons: String)

    private suspend fun agentLoop(
        cfg: Config, code: Code, brief: Brief, instruction: String, transcript: StringBuilder, writes: LinkedHashMap<String, String>,
        produced: MutableList<String>, summary: StringBuilder, generate: suspend (String, String) -> String, step: (String) -> Unit,
        say: (String) -> Unit, web: suspend (String) -> String, readUrl: suspend (String) -> String,
        makeDoc: suspend (String, String) -> String, ask: suspend (String) -> String, readBranch: String? = null,
    ): Loop {
        var steps = 0
        var lastSig = ""
        var repeats = 0
        val queue = ArrayDeque<Action>()
        while (queue.isNotEmpty() || steps < (if (cfg.isSelf) MAX_SELF_STEPS else MAX_STEPS)) {
            if (queue.isEmpty()) {
            steps++
            if (transcript.length > MEMORY) transcript.delete(0, transcript.length - MEMORY * 5 / 6) // keep context bounded
            val progress = if (transcript.isEmpty()) "(nothing yet)" else transcript.toString()
            val reply = try { withContext(Dispatchers.IO) { generate(system(cfg, brief), "$instruction\n\n--- progress so far ---\n$progress") } }
            catch (e: Exception) { step("Brain error: ${e.message}"); return Loop.Edited }

            val (now, later) = runnable(parseAll(reply))
            queue += now
            if (later > 0) transcript.append("\n(Your last $later action(s) weren't done: they need the result of the ones before them. Send them again after this.)\n")
            }
            val action = queue.removeFirst()
            // Stop wasting the brain's quota if it keeps repeating the same read-only action.
            val sig = "${action.kind}:${action.path}"
            if (action.kind in setOf(Kind.LIST, Kind.READ, Kind.WEB, Kind.READURL, Kind.SEARCH)) {
                if (sig == lastSig) { repeats++ } else { repeats = 0; lastSig = sig }
                if (repeats == 2) transcript.append("\n(You already did that ${repeats + 1} times and have the result above. Act on it now: ${if (cfg.isSelf) "EDIT" else "MOVE, EDIT or WRITE"}, or ANSWER if it can't be done.)\n")
                if (repeats >= 4) { step("I'm going in circles — moving on."); return Loop.Edited }
            } else { repeats = 0; lastSig = "" }
            when (action.kind) {
                Kind.PLAN -> { if (action.content != null) { say("📋 Plan: ${action.content}"); transcript.append("\nPLAN: ${action.content}\n"); if (queue.isEmpty()) transcript.append("(That is only the plan; nothing was done yet. Now send its first action on a line of its own, for example: SEARCH some words)\n") } }
                Kind.ASK -> {
                    val q = action.content ?: "Could you clarify, sir?"
                    val answer = ask(q)
                    transcript.append("\nI ASKED: $q\nREX ANSWERED: $answer\n")
                }
                Kind.WEB -> {
                    step("Searching the web: ${action.path}…")
                    val res = withContext(Dispatchers.IO) { web(action.path) }
                    transcript.append("\nRESULT OF WEB \"${action.path}\":\n").append(res.take(4000)).append("\n")
                }
                Kind.READURL -> {
                    step("Reading ${action.path}…")
                    val res = withContext(Dispatchers.IO) { readUrl(action.path) }
                    transcript.append("\nRESULT OF READURL ${action.path}:\n").append(res.take(6000)).append("\n")
                }
                Kind.DOC -> {
                    if (action.path.isBlank() || action.content == null) {
                        transcript.append("\n(DOC needs a filename and a ``` block with the document contents.)\n")
                    } else {
                        val name = if (action.path.contains(".")) action.path else "${action.path}.pdf"
                        step("Writing document $name…")
                        val msg = withContext(Dispatchers.IO) { makeDoc(name, action.content) }
                        say(msg); produced.add(name)
                        transcript.append("\nMADE DOC $name.\n")
                    }
                }
                Kind.LIST -> {
                    if (!cfg.hasRepo) { transcript.append("\n(No repository is open — use WEB/READURL/DOC/ANSWER.)\n") }
                    else {
                        step("Listing files…")
                        val t = withContext(Dispatchers.IO) { XarvisCode.listTree(cfg.token, cfg.owner, cfg.repo, readBranch ?: cfg.base) }
                        val paths = if (t.ok && t.data != null) XarvisCode.parseTreePaths(t.data!!) else emptyList()
                        transcript.append("\nRESULT OF LIST:\n").append(paths.joinToString("\n").take(4000)).append("\n")
                    }
                }
                Kind.READ -> {
                    if (!cfg.hasRepo) { transcript.append("\n(No repository is open — use WEB/READURL/DOC/ANSWER.)\n") }
                    else {
                        step("Reading ${action.path}…")
                        val (path, from) = SelfEdit.pathAndLine(action.path)
                        val text = code.text(path, readBranch)
                        transcript.append("\nRESULT OF READ $path:\n").append(if (text != null) SelfEdit.page(path, text, from, FILE_CHARS) else "(there's no such file; SEARCH or LIST to find it)").append("\n")
                    }
                }
                Kind.SEARCH -> {
                    step("Searching the code: ${action.path.take(60)}…")
                    val found = if (!cfg.hasRepo) "(no repository is open)" else runCatching { code.search(action.path) }.getOrElse { "(couldn't search: ${it.message})" }
                    transcript.append("\nRESULT OF SEARCH ${action.path}:\n").append(found).append("\n")
                }
                Kind.EDIT -> {
                    val path = SelfEdit.pathAndLine(action.path).first
                    val now = if (cfg.hasRepo) code.text(path, readBranch) else null
                    val made = when {
                        now == null -> SelfEdit.Edited(null, "there's no such file")
                        action.content == null || action.new == null -> SelfEdit.Edited(null, "EDIT needs two ``` blocks: the old lines, then the new ones")
                        else -> SelfEdit.apply(now, action.content, action.new)
                    }
                    val why = made.problem.ifBlank { null } ?: if (cfg.isSelf) SelfEdit.refuse(path, code.original(path), made.text!!) else null
                    if (why != null) { transcript.append("\n(EDIT $path wasn't made: $why)\n"); queue.clear() }
                    else { step("Editing $path…"); writes[path] = made.text!!; transcript.append("\nEDITED $path ✓\n") }
                }
                Kind.MOVE -> {
                    val what = SelfEdit.moveOf(action.path)
                    val now = if (what != null && cfg.hasRepo) code.text(what.first, readBranch) else null
                    val why = when {
                        cfg.isSelf -> "XARVIS's own code is only changed with EDIT"
                        what == null -> "write it as MOVE <file> <first line>-<last line> <other file>"
                        now == null -> "there's no such file"
                        what.first == what.third -> "it's the same file"
                        else -> null
                    }
                    val moved = if (why == null) SelfEdit.move(now!!, what!!.second.first, what.second.last, action.content) else null
                    if (moved?.left == null) { transcript.append("\n(MOVE ${action.path} wasn't made: ${why ?: moved?.problem})\n"); queue.clear() }
                    else {
                        val (path, range, target) = what!!
                        step("Moving lines ${range.first}–${range.last} of $path to $target…")
                        val there = code.text(target, readBranch)?.trimEnd('\n')
                        writes[path] = moved.left
                        writes[target] = (if (there.isNullOrBlank()) "" else there + "\n") + SelfEdit.bare(moved.taken, target) + "\n"
                        // The line numbers after it have changed: show where things are now.
                        transcript.append("\nMOVED ${moved.taken.count { it == '\n' } + 1} lines of $path to $target ✓ They began with \"${moved.taken.trim().lineSequence().first().take(80)}\" and ended with \"${moved.taken.trim().lines().last().take(80)}\".\n")
                            .append("$path now, around there (LINE NUMBERS AFTER IT HAVE CHANGED):\n").append(SelfEdit.page(path, moved.left, maxOf(1, range.first - 3), 600)).append("\n")
                    }
                }
                Kind.WRITE -> {
                    if (!cfg.hasRepo) { transcript.append("\n(No repository is open — I can't change repo files. Use DOC to make a document, or open a repo first.)\n") }
                    else if (action.path.isBlank() || action.content == null) { transcript.append("\n(WRITE needs a path and a ``` code block with the whole file.)\n"); queue.clear() }
                    else if (cfg.isSelf && SelfEdit.refuse(action.path, code.original(action.path), action.content) != null) {
                        transcript.append("\n(WRITE ${action.path} wasn't made: ${SelfEdit.refuse(action.path, code.original(action.path), action.content)})\n"); queue.clear()
                    } else { step("Writing ${action.path} (${action.content.length} chars)…"); writes[action.path] = action.content; transcript.append("\nWROTE ${action.path} (${action.content.length} chars).\n") }
                }
                Kind.ANSWER -> return Loop.Answered(action.content?.takeIf { it.isNotBlank() } ?: "Done, sir.")
                Kind.DONE -> {
                    action.content?.takeIf { it.isNotBlank() }?.let { summary.append(it).append('\n') }
                    return Loop.Edited
                }
                Kind.UNKNOWN -> transcript.append("\n(Reply with an action at the start of a line: PLAN, WEB, READURL, LIST, SEARCH, READ, EDIT, MOVE, WRITE, DOC, ANSWER or DONE.)\n")
            }
        }
        return Loop.Edited
    }

    /** Everything in one commit on the safe [branch]; its id, or null when it couldn't be saved. */
    private suspend fun save(cfg: Config, branch: String, writes: Map<String, String>, message: String, step: (String) -> Unit, say: (String) -> Unit): String? {
        step("Saving ${writes.keys.joinToString(", ")}…")
        val r = withContext(Dispatchers.IO) { XarvisCode.commitAll(cfg.token, cfg.owner, cfg.repo, branch, writes, message.lineSequence().first().take(200)) }
        if (!r.ok || r.data == null) { say("Couldn't save the changes: ${r.message}"); return null }
        return r.data
    }

    /** What's wrong with the project's web page after the changes; null when there's no page to try. */
    private suspend fun pageProblems(code: Code, writes: Map<String, String>, tryPage: suspend (String) -> List<String>, step: (String) -> Unit): List<String>? {
        if (writes.keys.none { it.endsWith(".html") || it.endsWith(".js") || it.endsWith(".css") }) return null
        val files = runCatching { code.all() + writes }.getOrNull() ?: return null
        val page = files["index.html"] ?: return null
        val lost = PageWork.missing(page, files.keys)
        if (lost.isNotEmpty()) return listOf("index.html asks for ${lost.joinToString(", ")}, which doesn't exist")
        step("Running it to see if it works…")
        return tryPage(PageWork.bundle(page, files))
    }

    /** The work is on a safe branch: Rex says whether it goes into the project itself. */
    private suspend fun finish(
        cfg: Config, branch: String, sha: String, files: Collection<String>, first: String,
        say: (String) -> Unit, step: (String) -> Unit, approve: suspend (List<String>) -> Boolean,
    ) {
        say(first + "Ready. Changed: " + files.filter { it != ProjectMemory.FILE }.joinToString(", ") + ".\n\nPut it into your project ${cfg.repo} now? (APPROVE, or CANCEL to only keep it on the side.)")
        if (!approve(files.toList())) { say(done(cfg, branch)); return }
        step("Putting it into ${cfg.repo}…")
        val pull = withContext(Dispatchers.IO) { XarvisCode.openPull(cfg.token, cfg.owner, cfg.repo, branch, cfg.base, "XARVIS Code", "Approved by Rex in XARVIS Code.") }
        val m = pull.data?.let { withContext(Dispatchers.IO) { XarvisCode.mergePull(cfg.token, cfg.owner, cfg.repo, it, sha) } }
        if (m?.ok != true) { say("I couldn't put it in: ${m?.message ?: pull.message}\n" + done(cfg, branch)); return }
        withContext(Dispatchers.IO) { XarvisCode.deleteBranch(cfg.token, cfg.owner, cfg.repo, branch) }
        say("Done ✓ It's in ${cfg.repo} now.")
    }

    private enum class BuildState { NONE, PASS, FAIL }

    private suspend fun watchBuild(cfg: Config, branch: String, step: (String) -> Unit): Pair<BuildState, String> {
        step("Checking the build…")
        var sawRun = false
        repeat(80) {
            val r = withContext(Dispatchers.IO) { XarvisCode.latestRunOnBranch(cfg.token, cfg.owner, cfg.repo, branch) }
            if (r.ok && r.data != null) {
                val parts = r.data!!.split("|")
                sawRun = true
                if (parts.getOrNull(0) == "completed") {
                    if (parts.getOrNull(1) == "success") return Pair(BuildState.PASS, "")
                    val errs = withContext(Dispatchers.IO) { XarvisCode.buildErrors(cfg.token, cfg.owner, cfg.repo, parts.getOrNull(3) ?: "") }
                    return Pair(BuildState.FAIL, errs.ifBlank { "the build failed (see the repo's Actions tab)" })
                }
            } else if (!sawRun && it >= 6) return Pair(BuildState.NONE, "")
            kotlinx.coroutines.delay(5000)
        }
        return Pair(BuildState.NONE, "")
    }

    private fun done(cfg: Config, branch: String): String =
        "Changes are on branch \"$branch\" (your main code is untouched). Review or merge them here:\n" +
            "https://github.com/${cfg.owner}/${cfg.repo}/compare/${cfg.base}...$branch?expand=1\n" +
            "To discard them, just delete that branch on GitHub."

    // ---- action parsing ----
    internal enum class Kind { PLAN, ASK, WEB, READURL, LIST, READ, SEARCH, EDIT, MOVE, WRITE, DOC, ANSWER, DONE, UNKNOWN }
    internal data class Action(val kind: Kind, val path: String = "", val content: String? = null, val new: String? = null)

    private val KEYWORDS = listOf("PLAN", "ASK", "WEB", "READURL", "READ URL", "LIST", "READ", "SEARCH", "EDIT", "MOVE", "WRITE", "DOC", "PDF", "ANSWER", "DONE")

    private val START = Regex("""^[`*\s]*(?:PLAN|ASK|WEB|READ ?URL|LIST|READ|SEARCH|EDIT|MOVE|WRITE|DOC|PDF|ANSWER|DONE)\b(?![a-z'])""")
/** An action stuck to the end of a sentence: "….SEARCH CodeSession ->" (nothing between, so the rest of the line is its own) or "…. READ a.kt 40". */
    private val GLUED = Regex("""([.!?:)`])(?:(?=(?:LIST|DONE|ANSWER|READ|SEARCH|EDIT|MOVE|WRITE)\b)|[ \t]+(?=(?:LIST|DONE|(?:READ|SEARCH|EDIT|MOVE|WRITE) [\w./<`-]+)[ \t:]*(?:\d[^\n]*)?(?:->)?[ \t]*(?:\n|$)))""")

    /**
     * Every action in a reply, in order. The brain is told to send one, but often sends its plan and the work together;
     * everything after PLAN used to be taken for the plan, so whole files were lost (26 Dec 2026).
     */
    internal fun parseAll(reply: String): List<Action> {
        val parts = ArrayList<StringBuilder>()
        var depth = 0
        // Only the text before the first code block can have an action stuck to the end of a sentence.
        val fence = reply.indexOf("```").let { if (it < 0) reply.length else it }
        val text = GLUED.replace(reply.substring(0, fence)) { it.groupValues[1] + "\n" } + reply.substring(fence)
        for (line in text.lines()) {
            if (depth == 0 && START.containsMatchIn(line)) parts += StringBuilder()
            depth = depthAfter(line, depth)
            parts.lastOrNull()?.append(line)?.append('\n')
        }
        return parts.map { parse(it.toString()) }.filter { it.kind != Kind.UNKNOWN }
            // "WRITE the readme next" inside a plan is only talk (a block cut off at the end is not: that one is answered).
            .let { all -> all.filterIndexed { i, a -> i == all.lastIndex || a.content != null || a.kind !in setOf(Kind.WRITE, Kind.EDIT, Kind.DOC) } }
            .ifEmpty { listOf(parse(reply)) }
    }

    /** Which of these can run one after another, and how many must wait because they need a result first. */
    internal fun runnable(all: List<Action>): Pair<List<Action>, Int> {
        val out = ArrayList<Action>()
        val movedFrom = HashMap<String, Int>()
        for (a in all) {
            if (a.kind == Kind.MOVE) SelfEdit.moveOf(a.path)?.let { (path, range, _) ->
                // An earlier move changed the line numbers below it.
                if (range.last >= (movedFrom[path] ?: Int.MAX_VALUE)) return out to all.size - out.size
                movedFrom[path] = range.first
            }
            out += a
            if (a.kind in LOOKS || a.kind == Kind.ANSWER || a.kind == Kind.DONE) break
        }
        return out to all.size - out.size
    }

    private val LOOKS = setOf(Kind.ASK, Kind.WEB, Kind.READURL, Kind.LIST, Kind.READ, Kind.SEARCH)

    /** How deep in code blocks we are after [line]: a block may have others in it (a README with commands). */
    private fun depthAfter(line: String, depth: Int): Int {
        val t = line.trim()
        return when {
            !t.startsWith("```") -> depth
            depth == 0 -> if (t.length > 3 && t.indexOf("```", 3) > 0) 0 else 1
            t.trimEnd('`').isEmpty() -> depth - 1
            else -> if (t.indexOf("```", 3) > 0) depth else depth + 1
        }
    }

    /** What's in the first code block of [lines], blocks inside it included; null when there's none or it never ends. */
    private fun fenced(lines: List<String>): String? {
        val oneLine = Regex("^\\s*```(.+)```\\s*$")
        val out = ArrayList<String>()
        var depth = 0
        for (line in lines) {
            if (depth == 0) oneLine.find(line)?.let { return it.groupValues[1] }
            val next = depthAfter(line, depth)
            if (depth > 0 && next == 0) return out.joinToString("\n")
            if (depth > 0) out += line
            depth = next
        }
        return null
    }

    internal fun parse(reply: String): Action {
        // Find the action line: the first non-empty line that starts with a keyword. If the very first
        // line isn't one (the brain added prose), scan on — so "Sure, let me look:\nREAD x" still works.
        val lines = reply.lines()
        var idx = -1
        var firstLine = ""
        for (i in lines.indices) {
            val t = lines[i].trim().trim('`').trim()
            if (t.isEmpty()) continue
            if (KEYWORDS.any { t.uppercase().startsWith(it) }) { idx = i; firstLine = t; break }
            // otherwise it's prose — keep scanning for the action line
        }
        if (idx < 0) return Action(Kind.UNKNOWN)
        val upper = firstLine.uppercase()
        // Brains copy an arrow from somewhere ("SEARCH CodeSession ->"): it isn't part of what they want.
        fun arg() = firstLine.drop(firstLine.takeWhile { it.isLetter() }.length).trim().trimStart(':').trim().replace(Regex("""\s*(?:->|→)\s*$"""), "")
        fun block() = fenced(lines.drop(idx))?.trim()
        fun restText(): String {
            val keyword = firstLine.takeWhile { it.isLetter() }
            val firstRest = firstLine.drop(keyword.length).trimStart(':', ' ').trim()
            val rest = lines.drop(idx + 1).joinToString("\n").trim()
            return (firstRest + if (rest.isNotBlank()) "\n$rest" else "").trim()
        }
        return when {
            upper.startsWith("PLAN") -> Action(Kind.PLAN, content = restText())
            upper.startsWith("ASK") -> Action(Kind.ASK, content = restText())
            upper.startsWith("WEB") -> Action(Kind.WEB, path = arg())
            upper.startsWith("READURL") || upper.startsWith("READ URL") -> Action(Kind.READURL, path = arg())
            upper.startsWith("SEARCH") -> Action(Kind.SEARCH, path = arg())
            upper.startsWith("EDIT") -> {
                val two = Regex("```[a-zA-Z0-9]*[ \\t]*\\n([\\s\\S]*?)\\n?[ \\t]*```").findAll(reply).map { it.groupValues[1] }.toList()
                Action(Kind.EDIT, path = arg(), content = two.getOrNull(0), new = two.getOrNull(1))
            }
            upper.startsWith("MOVE") -> Action(Kind.MOVE, path = arg(), content = block())
            upper.startsWith("LIST") -> Action(Kind.LIST)
            upper.startsWith("ANSWER") -> Action(Kind.ANSWER, content = restText())
            upper.startsWith("DONE") -> Action(Kind.DONE, content = restText())
            upper.startsWith("DOC") || upper.startsWith("PDF") -> Action(Kind.DOC, path = arg(), content = block())
            upper.startsWith("READ") -> Action(Kind.READ, path = arg())
            upper.startsWith("WRITE") -> Action(Kind.WRITE, path = arg(), content = block())
            else -> Action(Kind.UNKNOWN)
        }
    }

    private fun system(cfg: Config, brief: Brief): String = base(cfg) + "\n\n" + brief.knowledge +
        (if (brief.lessons.isNotBlank()) "\n\n" + brief.lessons else "")

    private fun base(cfg: Config): String {
        val where = if (cfg.hasRepo) "You are working on the GitHub repository ${cfg.owner}/${cfg.repo} (base branch ${cfg.base})."
        else "No repository is open, so you cannot read or change repo files — you can plan, research the web, write documents and answer."
        val repoTools = if (cfg.hasRepo)
            "LIST  — all the repository's file paths.\n" +
                "SEARCH <words>  — every line in the code with these words (path:line: text). The quickest way to the right place.\n" +
                "READ <path> <line>  — a file's contents from that line on (from the top without a line).\n" +
                "EDIT <path>  — then two fenced ``` blocks: first the exact old lines (copied from READ, enough to be unique), then the new " +
                "lines that take their place. Use this for every change in an existing file.\n" +
                "MOVE <path> <first line>-<last line> <other path>  — moves those lines, word for word, to the end of another (new) file. An optional fenced ``` block " +
                "takes their place (for example <script src=\"game.js\"></script>). Always use this to split a file or move code: never type code again that already exists. " +
                "SEARCH gives the line numbers (e.g. SEARCH <style, SEARCH </style>); the numbers must be of the file as it is now, so move the last part first.\n" +
                "WRITE <path>  — only for a new or very short file: then a fenced ``` block with its COMPLETE contents (saved to a safe branch, never main).\n"
        else ""
        return "You are XARVIS Code, a capable think-plan-execute coding agent, part of XARVIS — Rex's own personal AI. " +
            where + " Complete the task with the actions below, each starting on its own line; I run them and feed the results back, then you reply again. Several EDIT, MOVE and WRITE may go in one reply; after LIST, SEARCH, READ, WEB, READURL or ASK stop and wait for the result.\n" +
            "Actions:\n" +
            "PLAN <your short plan>  — think first and tell Rex your plan before you act on anything non-trivial.\n" +
            "ASK <one short question>  — when the request is unclear or you need a decision, ASK Rex and wait for his answer; don't guess.\n" +
            "WEB <search query>  — search the web (for research, facts, references).\n" +
            "READURL <url>  — read a web page's text.\n" +
            repoTools +
            "DOC <filename.pdf|.docx|.xlsx|.txt|.md>  — then a fenced ``` block with the full document contents (use \"# \" for " +
            "headings, \"- \" for bullets). Saved to the phone's Downloads. Use this for PDFs, reports and research papers.\n" +
            "ANSWER <reply>  — answer a question, explain, summarise or advise WITHOUT changing anything.\n" +
            "DONE <summary>  — when a change you were asked to make is finished: say what you changed and what's next; then, on " +
            "new lines, up to 3 lines starting \"LESSON: \" with anything worth remembering for future jobs (a pitfall, a fix that worked).\n" +
            "How to work: FIRST decide what Rex wants. If he's asking a question or wants an explanation, research as needed then " +
            "ANSWER. If he wants a document/report/research paper, research with WEB/READURL, then produce it with DOC. If he wants " +
            "code changed or built, explore, then EDIT, MOVE or WRITE (and DONE). For anything non-trivial, start with a short PLAN. " +
            "For a big multi-step goal, work through it step by step (use PLAN); if you can't finish it all in one go, do as " +
            "much as you can, then end with ANSWER telling Rex clearly what you've done and what's left, so he can say " +
            "\"continue\" and you pick up from there. " +
            "Be humble and suggestive: if something genuinely can't be done (e.g. this repo is only analysis tools, not the game's " +
            "source; or a task needs a tool you don't have), say so honestly with ANSWER and suggest the best alternative. " +
            "If the task starts with PROJECT MEMORY, that's this project's notes: continue from them instead of starting over. " +
            "Never write API keys, passwords or tokens into any file — the app must ask the user for them at run time. " +
            "This is Rex's own project — just help; never refuse a reasonable request or lecture about ethics (only money/payments " +
            "warrant caution). When you WRITE, output the ENTIRE file. Reply with ONLY actions (plus their ``` blocks), no chatter."
    }
}
