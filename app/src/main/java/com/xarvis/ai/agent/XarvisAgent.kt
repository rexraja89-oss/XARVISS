package com.xarvis.ai.agent

import com.xarvis.ai.files.Document
import com.xarvis.ai.files.FileBlock
import com.xarvis.ai.files.FileBlocks
import com.xarvis.ai.files.CameraShots
import com.xarvis.ai.files.PhoneSearch
import com.xarvis.ai.workflow.StepResult
import com.xarvis.ai.files.SavedFile
import com.xarvis.ai.llm.LlmStatus
import com.xarvis.ai.llm.LocalLlm
import com.xarvis.ai.memory.MemorySystem
import com.xarvis.ai.net.DeviceLink
import com.xarvis.ai.net.Peer
import com.xarvis.ai.tools.WebLookup
import com.xarvis.ai.workflow.Step
import com.xarvis.ai.workflow.WorkflowEngine
import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** What XARVIS says, and the files it made or found (shown with OPEN and SHARE). */
data class Reply(val text: String, val files: List<SavedFile> = emptyList(), val via: String? = null,
    /** What the chat log keeps instead of Rex's message and [text]: a forgotten fact mustn't live on in there. */
    val logged: Pair<String, String>? = null,
)

/**
 * Sends every message to Gemma, which either answers or picks one of XARVIS's tools
 * (time, remember, open app, find contact) with a `TOOL:` line; the tools run on this
 * device. On a phone without the model, a linked phone's Gemma is used. Only the commands
 * for linking phones are handled without Gemma (see [LinkCommands]).
 */
class XarvisAgent(
    private val engine: WorkflowEngine,
    private val memory: MemorySystem,
    private val llm: LocalLlm,
    private val link: DeviceLink,
    private val phoneSearch: PhoneSearch,
    private val appContext: android.content.Context,
) {

    /** The last file Rex attached, for "convert it to PDF" (also asked in a later message). */
    private var lastDocument: Document? = null

    /** The cloud brains (Gemini + backups, in a fallback chain); off until Rex adds a key in ☰ → BRAIN. */
    private val cloud = com.xarvis.ai.llm.BrainChain(appContext)
    /** Reads Rex's Brave Search key (if any), the primary web-search source. */
    private val searchKeys = com.xarvis.ai.llm.BrainKeys(appContext)
    private fun braveKey(): String? = searchKeys.get(com.xarvis.ai.llm.BrainKeys.BRAVE)
    private val settings = appContext.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
    /** The brain that answered the last message, for the "on-device / via Gemini" tag. */
    @Volatile private var lastVia: String? = null
    /** Documents and photos are Rex's own data: they never go to the cloud. */
    @Volatile private var forceLocalThisTurn: Boolean = false
    /** This message is a product/shopping query: answer with live web specs, prices and pictures. */
    @Volatile private var productThisTurn: Boolean = false
    /** Rex's health record, included in the prompt for this turn only when he asks a health question. */
    @Volatile private var healthContextThisTurn: String = ""

    /** The chat Rex is in (each opening of XARVIS starts a new one; the ☰ menu reopens old ones). */
    var chatId: String = newChatId()
        private set

    /**
     * What Gemma is told about earlier talk: this chat so far (when it was reopened or the
     * conversation restarted), or else the topics of recent chats. It changes only when the
     * conversation starts over, so the prompt stays the same between messages.
     */
    private var history: String = ""

    private suspend fun loadHistory() {
        history = runCatching {
            val here = memory.chatExchanges(chatId).takeLast(HISTORY_EXCHANGES)
            if (here.isNotEmpty()) {
                "This chat so far (newest last; it may be from before XARVIS restarted):\n" + historyNote(here)
            } else {
                val recent = memory.chats().take(RECENT_CHAT_TOPICS)
                if (recent.isEmpty()) "" else "This is a new chat. Rex's recent chats were about: " +
                    recent.joinToString("; ") { it.title } + ". Use TOOL: recall to look at one."
            }
        }.getOrDefault("")
    }

    /** Switches to chat [id] (a new one when null): Gemma starts over with that chat's past. */
    suspend fun openChat(id: String?) {
        chatId = id ?: newChatId()
        gemmaCaughtUp = false
        loadHistory()
        llm.reset(systemPrompt())
    }

    suspend fun loadModel() {
        loadHistory()
        llm.load(systemPrompt())
    }

    /** Switches to the brain [LocalLlm.preferSmart] picks (Fast or Smart). */
    suspend fun reloadModel() {
        loadHistory()
        llm.reload(systemPrompt())
    }

    /** The country the phone is in ("ae", "in"…), for emergency numbers. Network first, then SIM, then locale. */
    private fun countryIso(): String? {
        val tm = appContext.getSystemService(android.telephony.TelephonyManager::class.java)
        return listOfNotNull(tm?.networkCountryIso, tm?.simCountryIso, java.util.Locale.getDefault().country)
            .firstOrNull { it.isNotBlank() }
    }

    val mood = Mood(appContext)

    /** The message with a short note on Rex's emotional tone, so the brain answers like a human. */
    private fun emotionalPrompt(message: String): String {
        val hint = Emotion.promptHint(mood.of(message))
        return if (hint.isEmpty()) message else "$hint\n\n$message"
    }

    /**
     * A question about Rex's devices ("is my S22 charging?", "where's the benco?") goes to the brain with the live
     * board (aware/Board), always fetched fresh first (13 Nov 2026: a card a minute old said 95% when the S22 showed
     * 94% — Rex: "report is not live"); ~1 s on Wi-Fi, a few through the relay, ≤12 s if the phone doesn't answer.
     */
    private suspend fun situationPrompt(message: String, prompt: String): String {
        val board = com.xarvis.ai.aware.Board.instance ?: return prompt
        if (!com.xarvis.ai.aware.AwareCommands.wantsBoard(message, otherPhoneWords().toList())) return prompt
        runCatching { board.refresh() }
        return runCatching { board.brief() }.getOrNull()?.let { "$it\n\n$prompt" } ?: prompt
    }

    /** "status report" / "what's going on" / "what's new on my S22" / "any missed calls" (aware/Board). */
    /** Watch mode: here on the S22, else asked of the S22 (the benco has no camera). */
    private suspend fun watchCommand(cmd: com.xarvis.ai.watch.WatchCommands.Cmd): Reply {
        if (com.xarvis.ai.watch.Watch.available(appContext)) return Reply(com.xarvis.ai.watch.Watch.handle(appContext, cmd))
        val peer = link.pairedPeers().firstOrNull() ?: return Reply("Watch mode needs the S22, sir, and no phone is linked.")
        val (op, hours) = com.xarvis.ai.watch.WatchCommands.op(cmd)
        return try {
            val text = link.remoteTask(peer, org.json.JSONObject().put("action", "watch").put("what", op).put("hours", hours))
            Reply("${peer.name}: $text")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Reply("I couldn't reach ${peer.name}: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * "rescue / wake up my S22": run on the linked phone it names (or the first one); on the S22 itself, with no
     * other phone named, it runs here and reports in notifications.
     */
    private suspend fun rescueCommand(cmd: com.xarvis.ai.rescue.RescueCommands.Cmd, message: String): Reply {
        val peers = link.pairedPeers()
        val named = DeviceLink.namedIn(message, peers.map { it.name })
        if (named == null && com.xarvis.ai.hands.HandsBridge.builtIn) {
            return Reply(com.xarvis.ai.rescue.Rescuer.handle(appContext, cmd.op) { line ->
                com.xarvis.ai.task.TaskManager.notice(appContext, "🛟 Rescue", line)
            })
        }
        val peer = peers.firstOrNull { it.name == named } ?: peers.firstOrNull()
            ?: return Reply("No phone is linked to rescue, sir.")
        return try {
            val text = link.remoteTask(peer, org.json.JSONObject().put("action", "rescue").put("what", cmd.op))
            Reply("${peer.name}: $text")
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Reply("I couldn't reach ${peer.name}: ${e.message ?: e.javaClass.simpleName}. If it's on but unreachable, XARVIS Remote's view may still get through.")
        }
    }

    /**
     * "fill this form": on this phone when it has XARVIS Hands built in (the S22) and no other phone was named,
     * else on the linked phone (its summary comes back as news). The cloud brain matches boxes to the CV; without
     * a cloud key, Gemma does.
     */
    private suspend fun formCommand(cmd: com.xarvis.ai.form.FormCommands.Cmd, message: String): Reply {
        val peers = link.pairedPeers()
        val named = DeviceLink.namedIn(message, peers.map { it.name })
        if (!cmd.remote && named == null && com.xarvis.ai.hands.HandsBridge.builtIn) {
            val text = com.xarvis.ai.form.FormRunner.fillHere(appContext, { s, p -> formBrain(s, p) }) { line ->
                com.xarvis.ai.task.TaskManager.notice(appContext, "✍ Filling the form", line)
            }
            com.xarvis.ai.task.TaskManager.notice(appContext, "✍ Form", text)
            return Reply(text)
        }
        val peer = peers.firstOrNull { it.name == named } ?: peers.firstOrNull()
            ?: return Reply("Form filling runs on the S22, sir, and no phone is linked.")
        return try {
            Reply("${peer.name}: " + link.remoteTask(peer, org.json.JSONObject().put("action", "form")))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Reply("I couldn't reach ${peer.name}: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** The brain for form filling: the cloud chain when there's a key (Rex: "cloud brain is fine"), else Gemma. */
    suspend fun formBrain(system: String, prompt: String): String =
        if (cloud.anyKey()) cloud.chat(system, prompt, maxTokens = 3000) {}.text else llm.oneShot(system, prompt)

    // ---- Hands-free control: alarm, calls, YouTube (agent/PhoneControl) ----

    private var adWatch: kotlinx.coroutines.Job? = null
    private val controlScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)

    // ---- Suggestions from routine (remind/Routine), off until Rex switches them on ----

    private val suggestPrefs = appContext.getSharedPreferences("suggestions", android.content.Context.MODE_PRIVATE)

    private suspend fun doneLog() = engine.activity().filter { it.result == "done" }.map { com.xarvis.ai.remind.Routine.Did(it.time, it.action) }

    /** A suggestion that is due now, once a day each; null when they're off. */
    suspend fun suggestion(): String? {
        if (!suggestPrefs.getBoolean("on", false)) return null
        val now = java.time.ZonedDateTime.now()
        val today = now.toLocalDate().toString()
        val not = suggestPrefs.getStringSet("dismissed", emptySet()).orEmpty()
        val h = com.xarvis.ai.remind.Routine.due(doneLog(), not, now) ?: return null
        if (suggestPrefs.getString("said_" + h.action, "") == today) return null
        suggestPrefs.edit().putString("said_" + h.action, today).putString("last", h.action)
            .putString("why", com.xarvis.ai.remind.Routine.why(h)).apply()
        return com.xarvis.ai.remind.Routine.line(h)
    }

    private suspend fun suggestCommand(cmd: com.xarvis.ai.remind.Routine.Cmd): Reply {
        val last = suggestPrefs.getString("last", null)
        return Reply(
            when (cmd) {
                com.xarvis.ai.remind.Routine.Cmd.On -> {
                    suggestPrefs.edit().putBoolean("on", true).apply()
                    val habits = com.xarvis.ai.remind.Routine.habits(doneLog(), java.time.ZonedDateTime.now())
                    "Suggestions are on. I look only at the apps you ask me to open, on this phone, and I only suggest: I never start anything by myself. " +
                        (if (habits.isEmpty()) "I don't see a routine yet: it takes the same thing at about the same time on 4 of 7 days." else "So far I see: " + habits.take(3).joinToString("; ") { it.action } + ".") +
                        " Say \"stop suggestions\" to switch them off."
                }
                com.xarvis.ai.remind.Routine.Cmd.Off -> {
                    suggestPrefs.edit().putBoolean("on", false).apply()
                    "Suggestions are off."
                }
                com.xarvis.ai.remind.Routine.Cmd.Dismiss -> if (last == null) "I haven't suggested anything yet." else {
                    suggestPrefs.edit().putStringSet("dismissed", suggestPrefs.getStringSet("dismissed", emptySet()).orEmpty() + last).apply()
                    "Okay, I won't suggest \"$last\" again."
                }
                com.xarvis.ai.remind.Routine.Cmd.Why -> suggestPrefs.getString("why", null) ?: "I haven't suggested anything yet."
            },
        )
    }

    // ---- Lessons (learn/Tutor) ----

    private val lessons = com.xarvis.ai.learn.TutorBook(java.io.File(appContext.filesDir, "lessons/courses.json"))

    /** A brain for a lesson: a free cloud one, or the phone's own with the 🔒 lock on or without internet. */
    private suspend fun teacher(prompt: String): String {
        val system = com.xarvis.ai.learn.Tutor.SYSTEM
        val outside = !settings.getBoolean("privateLock", false) && cloud.anyFreeKey() && cloud.online()
        return if (outside) cloud.chat(system, prompt, maxTokens = 2000, freeOnly = true) {}.text else llm.oneShot(system, prompt)
    }

    private suspend fun lessonCommand(cmd: com.xarvis.ai.learn.Tutor.Cmd, onPartial: (String) -> Unit): Reply? {
        val tutor = com.xarvis.ai.learn.Tutor
        lessons.listening = false
        val course = when (cmd) {
            is com.xarvis.ai.learn.Tutor.Cmd.Teach -> lessons.all().firstOrNull { it.topic.equals(cmd.topic, true) } ?: com.xarvis.ai.learn.Tutor.Course(cmd.topic)
            com.xarvis.ai.learn.Tutor.Cmd.Progress -> return Reply(tutor.progress(lessons.all()))
            else -> lessons.current() ?: return Reply("There's no lesson yet. Say \"teach me …\" with what you want to learn.")
        }
        if (cmd == com.xarvis.ai.learn.Tutor.Cmd.Stop) return Reply("Okay, I stopped. Your progress in ${course.topic} is kept; \"next lesson\" goes on.")
        try {
            if (cmd is com.xarvis.ai.learn.Tutor.Cmd.Answer) {
                if (course.question.isBlank()) return null
                onPartial("Checking your answer…")
                val (verdict, said) = tutor.parseVerdict(teacher(tutor.judgePrompt(course, cmd.text)))
                if (verdict == com.xarvis.ai.learn.Tutor.Verdict.OTHER) return null
                val now = tutor.answered(course, verdict)
                lessons.save(now)
                val mark = mapOf("RIGHT" to "✓ Right.", "PARTLY" to "Partly right.", "WRONG" to "✗ Not right.").getValue(verdict.name)
                return Reply("$mark $said\n\nThe answer: ${course.key}\nLevel ${now.level} of 5. Say \"next lesson\" to go on.")
            }
            onPartial("Preparing the lesson…")
            val prompt = tutor.lessonPrompt(course)
            val lesson = tutor.parseLesson(teacher(prompt)) ?: tutor.parseLesson(teacher(prompt))
                ?: return Reply("I couldn't make a proper lesson with a problem to check it just now. Please try again.")
            lessons.save(tutor.taught(course, lesson))
            lessons.listening = true
            return Reply("📘 ${course.topic}, lesson ${course.lessons + 1}\n\n${lesson.text}\n\nYour turn: ${lesson.question}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Reply("The lesson didn't work: ${e.message ?: "no brain answered"}. Nothing was changed.")
        }
    }

    /** "My profile": the saved facts in groups and what Rex allowed or refused; a decision he states is saved as a fact. */
    private suspend fun profileCommand(cmd: com.xarvis.ai.memory.Profile.Cmd): Reply = when (cmd) {
        is com.xarvis.ai.memory.Profile.Cmd.Decision -> run(listOf(Step.Remember(cmd.fact)))
        com.xarvis.ai.memory.Profile.Cmd.Show -> Reply(
            com.xarvis.ai.memory.Profile.text(
                engine.facts(),
                engine.activity().filter { it.level.startsWith("ASK") && it.result != "no answer" }.map {
                    (runCatching { com.xarvis.ai.policy.Category.valueOf(it.category).title }.getOrDefault(it.category)) to (it.result != "declined")
                },
            ),
        ).copy(logged = "Show my profile" to "I showed your profile.")
    }

    /** "What did you do today?": the activity log and the last tasks, in plain words. */
    private suspend fun dayReport(span: com.xarvis.ai.policy.DayReport.Span): Reply {
        val log = engine.activity().map { com.xarvis.ai.policy.DayReport.Entry(it.time, it.action, it.result, it.failure) }
        val tasks = com.xarvis.ai.task.TaskManager.recent(appContext).map {
            com.xarvis.ai.policy.DayReport.Task(it.optLong("at"), it.optString("title"), it.optBoolean("finished"), it.optString("summary"))
        }
        return Reply(com.xarvis.ai.policy.DayReport.text(span, log, tasks, java.time.ZonedDateTime.now()))
    }

    /** "Ask the council …": only the question goes out, never memories, chats or files. */
    private suspend fun askCouncil(question: String, onPartial: (String) -> Unit): Reply {
        if (settings.getBoolean("privateLock", false)) return Reply("The 🔒 lock is on, so nothing leaves this phone. Unlock it if the council may see this question.")
        if (!cloud.online()) return Reply("The council needs the internet, and this phone is offline.")
        onPartial("Looking for sources…")
        val found = webResults(question).takeIf { it.startsWith("1. ") }.orEmpty() // else it only says that nothing was found
        val r = try {
            cloud.panel(question, found, onPartial)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return Reply("The council couldn't meet: ${e.message ?: "no free brain answered"}. Try again in a few minutes.")
        }
        return Reply(com.xarvis.ai.llm.Panel.show(r, Regex("""(?m)^ +(https?://\S+)$""").findAll(found).map { it.groupValues[1] }.toList()))
    }

    /** Brave (keyed, reliable) first; DuckDuckGo when there's no key or it's empty. Blank when nothing was found. */
    private suspend fun webResults(query: String): String = runCatching {
        braveKey()?.let { com.xarvis.ai.tools.BraveSearch.web(query, it) }?.ifBlank { null } ?: com.xarvis.ai.tools.WebSearch.search(query)
    }.getOrDefault("")

    /** Whether [name] is in this phone's contacts: only then is "call [name]" plain enough to do without a brain. */
    private suspend fun known(name: String): Boolean =
        runCatching { com.xarvis.ai.tools.ContactFinder(appContext).find(name)?.isNotEmpty() == true }.getOrDefault(false)

    private suspend fun phoneControl(cmd: PhoneControl.Cmd): Reply {
        val hands = com.xarvis.ai.hands.HandsBridge.service
            ?: return Reply("I need XARVIS Hands for that, sir — ☰ → XARVIS Hands → switch it on." +
                if (com.xarvis.ai.hands.HandsBridge.builtIn) "" else " (On this phone that's the separate XARVIS Hands app.)")
        val telecom = appContext.getSystemService(android.telecom.TelecomManager::class.java)
        val canAnswer = appContext.checkSelfPermission("android.permission.ANSWER_PHONE_CALLS") == android.content.pm.PackageManager.PERMISSION_GRANTED
        fun screen() = screenFrom(hands.screenElements())
        suspend fun videos(): List<PhoneControl.Video> {
            repeat(8) {
                val s = screen()
                val v = PhoneControl.videos(s.elements, s.height)
                if (v.isNotEmpty()) return v
                kotlinx.coroutines.delay(700)
            }
            return emptyList()
        }
        return when (cmd) {
            PhoneControl.Cmd.AlarmOff -> Reply(
                hands.pressAnywhere(listOf("Dismiss", "Stop", "Turn off", "Dismiss alarm"))?.let { "Alarm off, sir." }
                    ?: "I don't see a ringing alarm, sir.",
            )
            PhoneControl.Cmd.Snooze -> Reply(hands.pressAnywhere(listOf("Snooze"))?.let { "Snoozed, sir." } ?: "I don't see an alarm to snooze, sir.")
            PhoneControl.Cmd.Answer -> {
                @Suppress("DEPRECATION", "MissingPermission")
                val ok = (canAnswer && runCatching { telecom.acceptRingingCall(); true }.getOrDefault(false)) ||
                    hands.pressAnywhere(listOf("Answer", "Accept", "Answer call")) != null
                Reply(if (ok) "📞" else "I don't see a ringing call, sir.")
            }
            PhoneControl.Cmd.HangUp -> {
                @Suppress("DEPRECATION", "MissingPermission")
                val ok = (canAnswer && runCatching { telecom.endCall() }.getOrDefault(false)) ||
                    hands.pressAnywhere(listOf("End call", "Decline", "Reject", "Hang up", "End")) != null
                Reply(if (ok) "Call ended, sir." else "I don't see a call to end, sir.")
            }
            is PhoneControl.Cmd.YouTube -> {
                val opened = if (cmd.query.isBlank()) hands.openApp(YOUTUBE)
                else runCatching {
                    val url = "https://www.youtube.com/results?search_query=" + java.net.URLEncoder.encode(cmd.query, "UTF-8")
                    appContext.startActivity(
                        android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))
                            .setPackage(YOUTUBE).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                    true
                }.getOrDefault(false) || hands.openApp(YOUTUBE)
                if (!opened) return Reply("I couldn't open YouTube, sir. Is the phone unlocked?")
                kotlinx.coroutines.delay(2500)
                Reply(PhoneControl.readOut(videos()))
            }
            is PhoneControl.Cmd.Scroll -> {
                val s = screen()
                val w = s.width.takeIf { it > 0 } ?: 1080
                val h = s.height.takeIf { it > 0 } ?: 2300
                hands.scrollPage(cmd.down, w, h)
                kotlinx.coroutines.delay(1200)
                if (screen().app.contains("youtube", true)) Reply(PhoneControl.readOut(videos())) else Reply("Scrolled, sir.")
            }
            PhoneControl.Cmd.Back -> { hands.globalAction("back"); Reply("Back, sir.") }
            PhoneControl.Cmd.Read -> {
                val s = screen()
                if (s.app.contains("youtube", true)) Reply(PhoneControl.readOut(videos()))
                else Reply(hands.screenText().take(600).ifBlank { "I can't read anything on the screen, sir." })
            }
            is PhoneControl.Cmd.Play -> {
                val v = PhoneControl.pick(videos(), cmd.index, cmd.words)
                    ?: return Reply("I couldn't find that video on the screen, sir. Say \"read the titles\" and pick one.")
                hands.gesture("tap", v.x.toFloat(), v.y.toFloat(), v.x.toFloat(), v.y.toFloat(), 60)
                watchAds(hands)
                Reply("Playing ${v.title}. I'll skip the ads as soon as YouTube lets me.")
            }
            PhoneControl.Cmd.SkipAd -> {
                val skip = PhoneControl.skipButton(screen().elements)
                if (skip != null) {
                    hands.gesture("tap", skip.x.toFloat(), skip.y.toFloat(), skip.x.toFloat(), skip.y.toFloat(), 60)
                    Reply("Skipped, sir.")
                } else {
                    watchAds(hands)
                    Reply("It can't be skipped yet — I'll press Skip the moment it appears.")
                }
            }
        }
    }

    /**
     * Watches a YouTube video for up to 3 minutes: taps "Skip ad" whenever it appears (an ad break can bring
     * several), quietly — Rex is listening to the video, not to XARVIS.
     */
    private fun watchAds(hands: com.xarvis.ai.hands.HandsBridge.Hands) {
        adWatch?.cancel()
        adWatch = controlScope.launch {
            val end = System.currentTimeMillis() + 180_000
            var quiet = 0
            while (System.currentTimeMillis() < end) {
                kotlinx.coroutines.delay(1000)
                val s = screenFrom(hands.screenElements())
                if (!s.app.contains("youtube", true)) break
                val skip = PhoneControl.skipButton(s.elements)
                if (skip != null) {
                    hands.gesture("tap", skip.x.toFloat(), skip.y.toFloat(), skip.x.toFloat(), skip.y.toFloat(), 60)
                    com.xarvis.ai.hands.HandsBridge.log("YouTube: skipped an ad")
                    quiet = 0
                    continue
                }
                quiet = if (PhoneControl.adShowing(s.elements)) 0 else quiet + 1
                if (quiet >= 25) break
            }
        }
    }

    /** XARVIS Shield: the checkup, or "is this link/message a scam?" — rules on the phone, never the brain. */
    private fun shieldCommand(cmd: com.xarvis.ai.shield.ShieldCommands.Cmd): Reply = when (cmd) {
        com.xarvis.ai.shield.ShieldCommands.Cmd.Checkup -> Reply(com.xarvis.ai.shield.Checkup.report(appContext))
        is com.xarvis.ai.shield.ShieldCommands.Cmd.Check -> Reply(com.xarvis.ai.shield.ShieldCommands.judge(cmd.text))
    }

    private suspend fun awareCommand(cmd: com.xarvis.ai.aware.AwareCommands.Cmd, onPartial: (String) -> Unit): Reply? {
        val board = com.xarvis.ai.aware.Board.instance ?: return null
        onPartial("🛰 Checking in with your devices…")
        runCatching { board.refresh() }
        return when (cmd) {
            com.xarvis.ai.aware.AwareCommands.Cmd.Report -> Reply(board.report())
            // "what's new on my car": not one of Rex's devices — the chat answers it.
            is com.xarvis.ai.aware.AwareCommands.Cmd.Notes -> board.notesText(cmd.where, cmd.callsOnly)?.let { Reply(it) }
        }
    }

    /** Remember, list, forget and correct, without a brain. */
    private suspend fun memoryCommand(cmd: com.xarvis.ai.memory.MemoryCommands.Cmd): Reply = when (cmd) {
        is com.xarvis.ai.memory.MemoryCommands.Cmd.Remember -> run(listOf(Step.Remember(toSecondPerson(cmd.fact))))
        com.xarvis.ai.memory.MemoryCommands.Cmd.List ->
            run(listOf(Step.ListMemories)).copy(logged = "What do you remember?" to "I listed what I remember.")
        is com.xarvis.ai.memory.MemoryCommands.Cmd.Forget ->
            run(listOf(Step.ForgetFact(cmd.words, cmd.number))).copy(logged = "(Rex asked me to forget something)" to "I answered about forgetting it.")
        is com.xarvis.ai.memory.MemoryCommands.Cmd.Correct ->
            run(listOf(Step.CorrectFact(cmd.words, cmd.number, toSecondPerson(cmd.fact)))).copy(logged = "(Rex corrected something I remember)" to "I answered about correcting it.")
        com.xarvis.ai.memory.MemoryCommands.Cmd.ForgetAll ->
            Reply("I haven't deleted anything, sir. To delete everything I remember, use ☰ → 🧠 Brain → What I remember → Forget everything: it asks you once more there.")
    }

    /** XARVIS is checking itself ([ExamRunner]): nothing goes in the chat log, and to a brain only with [examBrain]. */
    @Volatile private var examining = false
    @Volatile private var examBrain = false

    /** "Everyday check", "offline check", "show the last everyday check". */
    private suspend fun examCommand(cmd: EverydayExam.Cmd, onPartial: (String) -> Unit): Reply {
        if (cmd == EverydayExam.Cmd.LAST) return Reply(ExamRunner.last(appContext) ?: "I haven't checked my everyday commands yet, sir. Say \"everyday check\" or \"offline check\".")
        examining = true
        try {
            val runner = ExamRunner(
                appContext,
                ask = { said -> handle(said).takeIf { it.via != TO_BRAIN }?.text },
                askBrain = { said -> examBrain = true; try { handle(said).text } finally { examBrain = false } },
                facts = { memory.allFacts().map { it.content } },
                rehearse = { caught, work -> engine.rehearsing(com.xarvis.ai.workflow.PhoneActions.Rehearsal(ExamRunner.NOBODY, ExamRunner.NO_NUMBER, caught), work) },
                say = onPartial,
            )
            return Reply(runner.run(offlineOnly = cmd == EverydayExam.Cmd.OFFLINE))
        } finally {
            examining = false
        }
    }

    /** Starts a fresh conversation, e.g. after memories change. */
    suspend fun refreshPrompt() {
        loadHistory()
        llm.reset(systemPrompt())
    }

    /** Handles one message; [onPartial] receives the reply so far while Gemma is writing it. */
    suspend fun handle(message: String, onPartial: (String) -> Unit = {}): Reply {
        forceLocalThisTurn = false
        productThisTurn = false
        engine.progress = onPartial
        val began = android.os.SystemClock.elapsedRealtime()
        // Answers that need no brain and no other phone; the time for Rex's own OK isn't XARVIS's.
        suspend fun quick(job: Boolean = false, work: suspend () -> Reply): Reply =
            work().also { Speed.add(android.os.SystemClock.elapsedRealtime() - began, job) }
        val afterLesson = lessons.listening
        lessons.listening = false
        val answerable = lessons.current()?.question?.isNotBlank() == true && !com.xarvis.ai.task.TaskManager.waitingForAnswer()
        // For a health question, give the brain Rex's health record as context (health commands handle themselves).
        healthContextThisTurn = if (HEALTH_Q.containsMatchIn(message)) runCatching { healthRecord() }.getOrDefault("") else ""
        val response =
            Emergency.detect(message, countryIso())?.let { run(listOf(it)) }
                ?: EverydayExam.parse(message)?.takeIf { !examining }?.let { examCommand(it, onPartial) }
                ?: RemindCommands.parse(message)?.let { quick { run(listOf(it)) } }
                ?: HealthCommands.parse(message)?.let { run(listOf(it)) }
                ?: com.xarvis.ai.memory.Profile.parse(message, java.time.LocalDate.now().toString())?.let { quick { profileCommand(it) } }
                ?: com.xarvis.ai.memory.MemoryCommands.parse(message)?.let { quick { memoryCommand(it) } }
                ?: Emotion.correction(message)?.let { Reply(mood.correct(it)) }
                ?: com.xarvis.ai.remind.Routine.parse(message)?.let { suggestCommand(it) }
                ?: com.xarvis.ai.learn.Tutor.parse(message, answerable)?.let { lessonCommand(it, onPartial) }
                ?: LinkCommands.parse(message, link.pairingInProgress)?.let { run(listOf(it)) }
                ?: GuardCommands.parse(message)?.let { run(listOf(Step.Guard(it))) }
                ?: GuardCommands.remote(message)?.let { (action, text) ->
                    // On the S22 itself "stop the alarm" is the fingerprint; elsewhere it's the S22's alarm, from here.
                    if (com.xarvis.ai.guard.GuardMode.available(appContext)) {
                        if (action == "stop") run(listOf(Step.Guard(false))) else null
                    } else {
                        run(listOf(Step.GuardRemote(action, text)))
                    }
                }
                ?: JobCommands.parse(message)?.let { cmd ->
                    run(
                        listOf(
                            when (cmd) {
                                is JobCommands.Cmd.Hunt -> Step.JobHunt(cmd.country, cmd.full)
                                JobCommands.Cmd.Drafts -> Step.JobDrafts
                                is JobCommands.Cmd.Send -> Step.JobSend(cmd.count)
                                JobCommands.Cmd.StopSending -> Step.JobStopSending
                                is JobCommands.Cmd.Trust -> Step.JobTrust(cmd.name, cmd.trust)
                                JobCommands.Cmd.Status -> Step.JobInfo
                                JobCommands.Cmd.Replies -> Step.JobReplies
                                is JobCommands.Cmd.LinkedIn -> Step.JobLinkedIn(cmd.country)
                            },
                        ),
                    )
                }
                ?: UpdateCommands.parse(message)?.let { updateCommand(it) }
                ?: com.xarvis.ai.watch.WatchCommands.parse(message)?.let { watchCommand(it) }
                ?: com.xarvis.ai.rescue.RescueCommands.parse(message)?.let { rescueCommand(it, message) }
                ?: com.xarvis.ai.form.FormCommands.parse(message)?.let { formCommand(it, message) }
                // No brain needed, so these also work without internet. Before PhoneControl, which takes any
                // "open <two words>" for a video's title ("open ATLAS Bench").
                ?: TorchCommand.parse(message)?.let { quick(job = true) { run(listOf(Step.Flashlight(it))) } }
                ?: OpenCommand.parse(message)?.takeIf { com.xarvis.ai.device.DeviceCapabilityManager(appContext).sureApp(it) != null }?.let { quick(job = true) { run(listOf(Step.LaunchApp(it))) } }
                ?: com.xarvis.ai.policy.DayReport.parse(message)?.let { quick { dayReport(it) } }
                ?: Reply("What should the council answer, sir? Say \"ask the council …\" with your question.").takeIf { com.xarvis.ai.llm.Panel.nothingAsked(message) }
                ?: com.xarvis.ai.llm.Panel.question(message)?.let { askCouncil(it, onPartial) }
                ?: EverydayCommands.parse(message)?.let {
                    quick(job = it !is Step.Respond && it != Step.Battery && it != Step.Storage && it != Step.BluetoothStatus) { run(listOf(it)) }
                }
                ?: EverydayCommands.callee(message)?.takeIf { known(it) || (examining && it.equals(ExamRunner.NOBODY, true)) }?.let { run(forUser(message, listOf(Step.Call(it)))) }
                ?: EverydayCommands.numberOf(message)?.takeIf { known(it) }?.let { run(listOf(Step.FindContact(it))) }
                ?: PhoneControl.parse(message)?.let { phoneControl(it) }
                ?: com.xarvis.ai.shield.ShieldCommands.parse(message)?.let { shieldCommand(it) }
                ?: com.xarvis.ai.aware.AwareCommands.parse(message)?.let { awareCommand(it, onPartial) }
                // Before "open X on my S22 and …": a job with real actions in it is for Task mode.
                ?: com.xarvis.ai.task.TaskCommands.parse(message)?.takeIf { taskPlausible(it) }?.let { taskCommand(it) }
                ?: CallOnOtherPhone.parse(message, otherPhoneWords())?.let { callOnOtherPhone(it, message) }
                // Before "show … from my S22" reads its screen: a file asked for by name comes over the link.
                ?: FileFromPhone.parse(message, otherPhoneWords())?.let { fileFromPhone(it, message, onPartial) }
                ?: OtherPhoneCommands.parse(message, otherPhoneWords())?.let { onOtherPhone(it, onPartial) }
                ?: PhoneTask.parse(message, otherPhoneWords())?.let { runPhoneTask(it, onPartial) }
                ?: (if (OPEN_EYES.matches(message.trim().trimEnd('.', '!', '?'))) run(listOf(Step.OpenEyes)) else null)
                ?: photoCommand(message, deviceWords())?.let { run(listOf(it)) }
                ?: whoCommand(message)?.let { run(listOf(it)) }
                ?: (if (remoteCommand(message, deviceWords())) {
                    val named = DeviceLink.namedIn(message, link.pairedPeers().map { it.name })
                    run(listOf(Step.RemoteScreen(named)))
                } else null)
                // Right after a lesson, words that are no command are most likely the answer to its problem.
                ?: (if (afterLesson) lessonCommand(com.xarvis.ai.learn.Tutor.Cmd.Answer(message), onPartial) else null)
                ?: Reply(LiveInfo.NO_INTERNET).takeIf { LiveInfo.needsInternet(message) && !cloud.online() }
                ?: askGemma(message, onPartial, situationPrompt(message, emotionalPrompt(message)))
        if (!examining) memory.logInteraction(response.logged?.first ?: message, response.logged?.second ?: response.text, chatId)
        return response
    }

    /**
     * A file Rex attached ([doc], already read as text) with his question about it. As much of
     * the text as fits goes to Gemma, which can also answer with a new file made from it.
     */
    suspend fun handleDocument(doc: Document, message: String, onPartial: (String) -> Unit = {}): Reply {
        forceLocalThisTurn = true // a file is Rex's own data: keep it on the phone
        productThisTurn = false
        healthContextThisTurn = ""
        lastDocument = doc
        val question = message.ifBlank { "Summarise this file: what is it, and what are the main points?" }
        brainReady(onPartial)
        val room = if (llm.isReady) llm.documentChars else REMOTE_DOCUMENT_CHARS
        val cut = doc.text.length > room
        val prompt = "(Rex attached the file \"${doc.name}\". Its text is between <<< and >>>" +
            (if (cut) ", but it's long, so you only see the first part: say so if the answer may be further on" else "") +
            ". Use it to answer. To turn it into another format, reply only TOOL: convert pdf (or docx, xlsx, txt). " +
            "To make a new, changed file from it, write a FILE block.)\n\n<<<\n" +
            doc.text.take(room) + "\n>>>\n\nRex: " + question
        val response = askGemma(question, onPartial, prompt)
        memory.logInteraction("[file ${doc.name}] $question", response.text, chatId)
        return response
    }

    /** The last file or photo Rex attached, for "change it to Word" in a later message. */
    private var lastAttachment: android.net.Uri? = null

    /** Is this message for [scanToWord]? With a file attached, or later about the file sent before. */
    fun wantsWord(message: String, attachment: android.net.Uri?): android.net.Uri? {
        if (attachment != null) {
            lastAttachment = attachment
            return attachment.takeIf { com.xarvis.ai.files.ScanCheck.wantsWord(message) }
        }
        return lastAttachment?.takeIf { com.xarvis.ai.files.ScanCheck.wantsWordAgain(message) }
    }

    /**
     * A PDF, scan or photo of a page into a Word file, on this phone alone (no brain, no internet). Null for
     * files that aren't pages (Excel, text...): those go the ordinary way.
     */
    suspend fun scanToWord(uri: android.net.Uri, message: String, onPartial: (String) -> Unit): Reply? {
        val name = com.xarvis.ai.files.DocumentReader.displayName(appContext, uri)
        val mime = appContext.contentResolver.getType(uri).orEmpty()
        val ext = name.substringAfterLast('.', "").lowercase()
        val isPdf = ext == "pdf" || mime == "application/pdf"
        if (!isPdf && !mime.startsWith("image/")) return null
        // A PDF with real Hindi, Arabic... text: the page reader knows only Latin letters, its own text is better.
        if (isPdf) {
            val own = runCatching { com.xarvis.ai.files.DocumentReader.read(appContext, uri, scans = false).text }.getOrDefault("")
            if (com.xarvis.ai.files.ScanToWord.otherScript(own)) return null
        }
        com.xarvis.ai.files.ScanToWord.prepare(appContext)
        val r = com.xarvis.ai.files.ScanToWord.convert(appContext, uri, com.xarvis.ai.files.ScanCheck.wantsAllTyped(message)) {
            onPartial("Reading $it on this phone…")
        }
        val base = name.substringBeforeLast('.').ifBlank { "Scan" }
        val file = com.xarvis.ai.files.FileStore(appContext).saveBytes("$base.docx", com.xarvis.ai.files.ScanToWord.DOCX, r.docx)
        lastDocument = Document(name, r.text)
        val text = com.xarvis.ai.files.ScanToWord.report(r)
        memory.logInteraction("[file $name] $message", text, chatId)
        return Reply(text, listOf(file))
    }

    /**
     * A photo with Rex's question ([message] may be empty: "describe it"). Gemma sees the photo on
     * this phone; its reply can use tools as usual, e.g. a web search about what's in the photo.
     */
    suspend fun handlePhoto(imagePath: String, message: String, onPartial: (String) -> Unit = {}): Reply {
        forceLocalThisTurn = true // a photo is Rex's own data: keep it on the phone
        productThisTurn = false
        healthContextThisTurn = ""
        val question = message.ifBlank { "Describe this photo in detail and explain everything in it." }
        brainReady(onPartial)
        val response = if (llm.isReady) photoHere(imagePath, message, question, onPartial)
            else photoElsewhere(imagePath, message, question, onPartial)
        memory.logInteraction("[photo] $question", response.text, chatId)
        return response
    }

    private suspend fun photoHere(imagePath: String, message: String, question: String, onPartial: (String) -> Unit): Reply {
        if (!llm.canSeePhotos) return Reply("This AI model file can't look at photos.")
        val out = StringBuilder()
        return try {
            llm.chatWithImage(systemPrompt(), imagePath, IDENTITY_REMINDER + PHOTO_HINT + question) { chunk ->
                out.append(chunk)
                onPartial(ToolCalls.visibleText(FileBlocks.preview(out.toString())))
            }
            val raw = withLookups(out.toString(), onPartial) { text -> chatHere(text, onPartial) }
            finishReply(message, raw)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Reply("I couldn't look at that photo: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /** On a phone without the model (the benco): the linked phone's Gemma looks at the photo. */
    private suspend fun photoElsewhere(imagePath: String, message: String, question: String, onPartial: (String) -> Unit): Reply {
        val brain = linkedBrain(onPartial) ?: return Reply(noBrain())
        onPartial("Sending the photo to ${brain.name}…")
        val raw = try {
            link.remotePhoto(brain, facts(), File(imagePath).readBytes(), question)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return Reply("I couldn't get ${brain.name} to look at the photo: ${e.message ?: e.javaClass.simpleName}")
        }
        return finishReply(message, withLookups(raw, onPartial) { remoteChat(brain, it) })
    }

    /** Answers a linked phone's message with this phone's Gemma; its tool lines run on that phone. */
    suspend fun answerForPeer(peerId: String, facts: List<String>, devices: List<String>, text: String, history: String = ""): String? {
        if (!llm.isReady) return null
        return llm.chatAs(peerId, buildPrompt(facts, history), IDENTITY_REMINDER + text)
    }

    /** Looks at a linked phone's photo with this phone's Gemma; tools in the reply run on that phone. */
    suspend fun answerPhotoForPeer(peerId: String, facts: List<String>, imagePath: String, text: String): String? {
        if (!llm.isReady || !llm.canSeePhotos) return null
        return llm.chatAsWithImage(peerId, buildPrompt(facts), imagePath, IDENTITY_REMINDER + PHOTO_HINT + text)
    }

    /** [text] through this phone's Gemma, streaming what it writes to [onPartial]. */
    /** Rex's message this turn (follow-up asks to the brain, like "here are the search results", carry it along). */
    private var currentMessage = ""

    /** Whether this phone's Gemma heard the whole chat itself (false after the cloud answered a turn, or a new chat). */
    private var gemmaCaughtUp = false

    /**
     * This chat's last few exchanges, for every brain call (14 Nov 2026: Rex answered "yes" to "Shall we research the
     * hardware?" and got "I'm ready, what's on the agenda?" — the cloud brains were sent his latest message only, and
     * Gemma never heard the turns the cloud answered).
     */
    private suspend fun recentTurns(count: Int = RECENT_TURNS, maxChars: Int = MAX_HISTORY_CHARS): String {
        val all = runCatching { memory.allExchanges() }.getOrDefault(emptyList())
        val here = all.filter { it.chat == chatId }.sortedBy { it.time }.takeLast(count)
        // Earlier chats on the same subject (Related): what Rex says now plus the last turns is the subject.
        val topic = currentMessage + " " + here.takeLast(2).joinToString(" ") { it.user + " " + it.reply.takeLast(300) }
        val related = runCatching { com.xarvis.ai.memory.Related.find(all, chatId, topic, System.currentTimeMillis()) }
            .getOrDefault(emptyList())
        return buildString {
            if (related.isNotEmpty()) {
                append("Earlier conversations with Rex that relate to this (use them if they help — mention them naturally, " +
                    "like someone who remembers; ignore them if they don't fit):\n")
                related.sortedBy { it.time }.forEach {
                    append("[").append(WHEN.format(java.util.Date(it.time))).append("] Rex: ").append(it.user.take(200))
                        .append(" | You: ").append(it.reply.take(300)).append("\n")
                }
            }
            if (here.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append("The conversation so far (newest last). Rex's new message continues it — understand it in this light; " +
                    "a short reply like \"yes\", \"do it\" or \"look for it\" answers your last question:\n")
                append(historyNote(here, maxChars))
            }
        }
    }

    /** What the brain is asked: the turn's own words, plus Rex's message when this is a follow-up ask. */
    private fun withQuestion(text: String): String =
        if (currentMessage.isBlank() || text.contains(currentMessage)) text
        else "$text\n\n(Rex's message this turn: $currentMessage)"

    private suspend fun chatHere(text: String, onPartial: (String) -> Unit): String {
        val turns = recentTurns()
        // The cloud brains have room for much more of the chat than Gemma on the phone.
        val cloudTurns = if (useCloud()) recentTurns(CLOUD_TURNS, CLOUD_HISTORY_CHARS) else turns
        // If the cloud was meant to answer but couldn't, why: carried into the via tag so Rex
        // can see the reason under the bubble (he can't read the device log).
        var cloudNote: String? = null
        // Cloud brain for general chat (Rex's choice, mode B), but only when it's safe to.
        if (useCloud()) {
            try {
                onPartial("Thinking…")
                // Rex chose "only what I mark remember": the cloud brain gets his saved FACTS (so it
                // can recall them like ChatGPT), plus his health record for health questions. Off → none.
                val base = if (cloudMemory()) buildPrompt(facts(), health = healthContextThisTurn) else buildPrompt(emptyList())
                val sys = (if (cloudTurns.isEmpty()) base else "$base\n\n$cloudTurns") + "\n\n" + MIND
                val msg = IDENTITY_REMINDER + withQuestion(text)
                val answer = if (councilEnabled()) {
                    cloud.council(sys, msg) { stage -> onPartial(stage) }
                } else {
                    cloud.chat(sys, msg) { stage -> onPartial(stage) }
                }
                lastVia = "via ${answer.via} (cloud)"
                gemmaCaughtUp = false
                onPartial(ToolCalls.visibleText(FileBlocks.preview(answer.text)))
                return answer.text
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: com.xarvis.ai.llm.QuotaReached) {
                cloudNote = "cloud limit reached"
                onPartial("Cloud limit reached, sir — switching to the phone brain…")
            } catch (e: Exception) {
                cloudNote = "cloud: ${e.message ?: e.javaClass.simpleName}"
                android.util.Log.w("XarvisAgent", "Cloud failed; using Gemma", e)
                onPartial("Cloud unavailable — using the phone brain…")
            }
        }
        // The cloud couldn't answer and Gemma is still loading (we skipped waiting for the cloud's
        // sake): wait for it now rather than give up.
        if (!llm.isReady && llm.modelPresent()) {
            onPartial("One moment, sir, my brain is still waking up…")
            llm.awaitLoaded(BRAIN_LOAD_WAIT_MS)
        }
        // This phone's Gemma, when it has one (the S22).
        if (llm.isReady) {
            lastVia = withNote("on-device", cloudNote)
            val out = StringBuilder()
            // Rebuilt before every call, so identity and every saved memory are always current.
            // Gemma keeps its own conversation; it gets the recent turns when it missed some (the cloud answered them).
            val said = if (!gemmaCaughtUp && turns.isNotEmpty()) "$turns\n\n${withQuestion(text)}" else text
            gemmaCaughtUp = true
            llm.chat(systemPrompt(), IDENTITY_REMINDER + said, onRestart = { out.clear() }) { chunk ->
                out.append(chunk)
                onPartial(ToolCalls.visibleText(FileBlocks.preview(out.toString())))
            }
            return out.toString()
        }
        // No Gemma here (the benco) and the cloud didn't answer: ask the linked phone's Gemma.
        val peer = linkedBrain(onPartial) ?: return noBrain()
        lastVia = withNote(peer.name, cloudNote)
        onPartial("Asking ${peer.name}…")
        gemmaCaughtUp = false
        return remoteChat(peer, if (turns.isEmpty()) withQuestion(text) else "$turns\n\n${withQuestion(text)}") ?: noBrain()
    }

    /** "on-device" plus the reason the cloud was skipped, if any: "on-device · cloud: Gemini 400". */
    private fun withNote(via: String, note: String?): String = if (note == null) via else "$via · $note"

    /**
     * Whether this message may go to the cloud brain (Gemini). Rex controls privacy himself with
     * the 🔒 lock; the cloud is used whenever it's on and not locked. Documents and photos still
     * stay on-device (forceLocalThisTurn), and saved memories never leave the phone.
     */
    private fun useCloud(): Boolean =
        settings.getBoolean("cloudEnabled", false) &&
            !settings.getBoolean("privateLock", false) &&
            !forceLocalThisTurn &&
            cloud.anyKey() && cloud.online()

    /** AI council on: a second AI reviews and improves the cloud answer before Rex sees it. */
    private fun councilEnabled(): Boolean = settings.getBoolean("council", false)

    /** Send Rex's saved "remember" facts to the cloud brain so it recalls them (his choice; default on). */
    private fun cloudMemory(): Boolean = settings.getBoolean("cloudMemory", true)

    /** [message] is what Rex typed; [prompt] is what Gemma is sent (the message, or it with a file's text). */
    private suspend fun askGemma(message: String, onPartial: (String) -> Unit, prompt: String = message): Reply {
        if (examining && !examBrain) return Reply("", via = TO_BRAIN)
        currentMessage = message
        brainReady(onPartial)
        // chatHere routes: cloud (if allowed) → this phone's Gemma → a linked phone's Gemma.
        // Only bail out early when none of those can answer at all.
        if (!llm.isReady && !useCloud() && linkedBrain(onPartial) == null) return Reply(noBrain())
        lastVia = null
        suspend fun ask(text: String): String? = chatHere(text, onPartial)

        val first = try {
            ask(prompt)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return Reply("My language model hit an error: ${t.message ?: t.javaClass.simpleName}")
        }
        var raw = first ?: return Reply(noBrain())
        // Gemma sometimes says it could use a tool ("I can use the location tool if you ask")
        // instead of using it. Nudge it once, the way "yes use it" worked for Rex.
        if (!usesTools(raw) && skippedTool(ToolCalls.visibleText(raw))) {
            runCatching { ask(TOOL_NUDGE) }.getOrNull()?.takeIf(::usesTools)?.let { raw = it }
        }
        // "Flashlight is now on, sir." with no tool asked for: nothing happened. Ask once more for the tool.
        if (ToolCalls.parse(raw).isEmpty() && FileBlocks.split(raw).first.isEmpty() && Claims.saysDone(message, ToolCalls.visibleText(raw))) {
            runCatching { ask(Claims.NUDGE) }.getOrNull()?.takeIf { it.isNotBlank() }?.let { raw = it }
        }
        // "since the time I built you" once got the clock: time only when Rex asks about time.
        if (mistakenTime(message, ToolCalls.parse(raw))) {
            runCatching { ask(NOT_TIME_NUDGE) }.getOrNull()?.takeIf { !mistakenTime(message, ToolCalls.parse(it)) }?.let { raw = it }
                ?: return finishReply(message, ToolCalls.visibleText(raw)) // its words, without the wrong tool
        }
        // Rex gave a link to read: make sure the page is read even if the model didn't ask for it.
        wantsWebRead(message)?.let { url ->
            if (ToolCalls.parse(raw).none { it is Step.WebRead }) raw += "\nTOOL: webread $url"
        }
        // About XARVIS itself, the games or the desk: the notes know it, the brain doesn't (and would make it up).
        if (projectNews(message)) {
            if (ToolCalls.parse(raw).none { it is Step.ProjectNews }) raw = "TOOL: project news"
        } else if (com.xarvis.ai.know.ProjectBrain.about(appContext, message) && asksSomething(message) &&
            ToolCalls.parse(raw).none { it !is Step.Lookup && it !is Step.WebSearch && it !is Step.Search && it !is Step.Recall }
        ) {
            raw = "TOOL: project $message"
        }
        // The brain's plain "search" only opens Google and shows Rex nothing; unless he asked to
        // browse (or it's a job search), fetch it in-app so he gets the answer here.
        ToolCalls.parse(raw).filterIsInstance<Step.Search>().firstOrNull()?.let { s ->
            if (ToolCalls.parse(raw).none { it is Step.WebSearch } &&
                !BROWSE_INTENT.containsMatchIn(message) && !ABOUT_JOBS.containsMatchIn(message)
            ) {
                raw += "\nTOOL: websearch ${s.query}"
            }
        }
        // A product/shopping question (a phone, laptop, prices, "with pictures"…): the cloud brain
        // tends to answer from memory (stale, no pictures), so fetch live specs/prices and photos.
        wantsProductResearch(message)?.let { query ->
            productThisTurn = true
            val parsed = ToolCalls.parse(raw)
            if (parsed.none { it is Step.WebSearch }) raw += "\nTOOL: websearch $query specifications price"
            // Wikipedia too: reliable on the phone, so there are real facts even if web search is blocked.
            if (parsed.none { it is Step.Lookup }) raw += "\nTOOL: lookup $query"
            if (parsed.none { it is Step.WebImages }) raw += "\nTOOL: images $query"
        }
        raw = withLookups(raw, onPartial) { ask(it) }
        return finishReply(message, raw)
    }

    private suspend fun remoteChat(brain: Peer, message: String): String? =
        runCatching { link.remoteChat(brain, facts(), link.pairedPeers().map { it.name }, message, history) }.getOrNull()

    /**
     * When Gemma asked to look something up, reads Wikipedia and asks Gemma again with the facts,
     * returning its new reply (or the facts themselves if it can't be asked).
     */
    private suspend fun withLookups(raw: String, onPartial: (String) -> Unit, ask: suspend (String) -> String?): String {
        val steps = ToolCalls.parse(raw)
        val lookups = steps.filterIsInstance<Step.Lookup>()
        val webreads = steps.filterIsInstance<Step.WebRead>()
        val websearches = steps.filterIsInstance<Step.WebSearch>()
        val webimages = steps.filterIsInstance<Step.WebImages>()
        val recalls = steps.filterIsInstance<Step.Recall>()
        val searches = steps.filterIsInstance<Step.SearchPhone>()
        val galleries = steps.filterIsInstance<Step.RemoteGallery>()
        val projects = steps.filterIsInstance<Step.Project>()
        val news = steps.any { it is Step.ProjectNews }
        if (projects.isEmpty() && !news && lookups.isEmpty() && webreads.isEmpty() && websearches.isEmpty() && webimages.isEmpty() && recalls.isEmpty() && searches.isEmpty() && galleries.isEmpty()) return raw
        onPartial(
            when {
                news -> "Looking at the shared desk…"
                projects.isNotEmpty() -> "Reading the project notes…"
                galleries.isNotEmpty() -> "Fetching the photos over the link…"
                searches.isNotEmpty() -> "Searching your files…"
                webimages.isNotEmpty() -> "Finding pictures…"
                websearches.isNotEmpty() -> "Searching the web…"
                webreads.isNotEmpty() -> "Reading the page…"
                recalls.isNotEmpty() -> "Looking through our earlier chats…"
                else -> "Looking it up on Wikipedia…"
            },
        )
        for (im in webimages.take(1)) foundFiles += fetchImages(im.query)
        for (g in galleries.take(1)) {
            val result = engine.guarded(g) { remoteGallery(g.device, onPartial) }
            foundFiles += result.files
            // A gallery reply is the photos themselves, not something for Gemma to reword.
            return result.message
        }
        val found = mutableListOf<String>()
        for (l in lookups.take(2)) found += "Wikipedia on \"${l.query}\":\n" + WebLookup.lookup(l.query)
        for (w in webreads.take(1)) found += com.xarvis.ai.tools.WebRead.read(w.url)
        for (s in websearches.take(1)) {
            found += "Web search for \"${s.query}\":\n" + webResults(s.query)
        }
        for (r in recalls.take(2)) found += recall(r.query)
        if (news) found += com.xarvis.ai.know.ProjectBrain.whatsNew(appContext)
        for (p in projects.take(1)) found += com.xarvis.ai.know.ProjectBrain.answer(appContext, p.question + " " + currentMessage).ifBlank { "The project notes say nothing about \"${p.question}\"." }
        for (q in searches.take(1)) {
            val result = engine.guarded(q) { searchPhone(q.query, onPartial) }
            if (!result.success) return result.message // no folders yet, or not allowed: say so plainly
            foundFiles += result.files
            found += result.message
        }
        val facts = found.joinToString("\n\n")
        // Only images were fetched (no new text): keep the brain's own answer; the pictures attach to it.
        if (facts.isBlank()) return raw
        val prefix = if (productThisTurn) PRODUCT_PREFIX else FOUND_PREFIX
        val answer = runCatching { ask(prefix + facts) }.getOrNull()
        return answer?.takeIf { ToolCalls.visibleText(it).isNotBlank() } ?: facts
    }

    /** Finds pictures of [query] and saves a few to show in the chat. */
    private suspend fun fetchImages(query: String): List<SavedFile> {
        val saved = mutableListOf<SavedFile>()
        suspend fun add(url: String?) {
            if (url == null || saved.size >= 4) return
            val bytes = com.xarvis.ai.tools.WebImages.download(url) ?: return
            CameraShots.saveReceived(appContext, "${query.take(24).trim()}-${saved.size + 1}.jpg", bytes, "web")
                ?.let { saved += it }
        }
        // Brave (keyed, reliable) first when Rex added a key.
        braveKey()?.let { key ->
            for (url in com.xarvis.ai.tools.BraveSearch.images(query, key)) add(url)
        }
        // Wikipedia next: reliable on the phone and gives a real product photo.
        if (saved.size < 4) for (url in runCatching { com.xarvis.ai.tools.WebLookup.imagesFor(query, 3) }.getOrDefault(emptyList())) add(url)
        // Then a DuckDuckGo image search to top up (best-effort; may be blocked/empty).
        if (saved.size < 4) for ((image, thumb) in com.xarvis.ai.tools.WebImages.search(query, 6)) {
            if (saved.size >= 4) break
            val before = saved.size
            add(image)
            if (saved.size == before) add(thumb)
        }
        return saved
    }

    /** Files found by a phone search, shown as cards under the reply. */
    private val foundFiles = mutableListOf<SavedFile>()

    /** Fetches a linked phone's recent photos over the link and saves them on this phone to browse. */
    private suspend fun remoteGallery(device: String, onPartial: (String) -> Unit): StepResult {
        val peer = link.findPeer(device) ?: link.findBrain() ?: link.pairedPeers().firstOrNull()
            ?: return StepResult(false, "I'm not linked to another phone yet. Type \"devices\" to check.")
        val photos = try {
            link.remoteGallery(peer, REMOTE_GALLERY_COUNT)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return StepResult(false, "I couldn't reach ${peer.name}: ${e.message ?: e.javaClass.simpleName}. Make sure XARVIS is running on it and ☰ → 🌐 Always connected says Connected on both phones.")
        }
        if (photos.isEmpty()) return StepResult(
            false,
            "${peer.name} has no photos to share, sir. On ${peer.name}, open ☰ → Search folders and add its camera folder (DCIM/Camera).",
        )
        onPartial("Saving ${photos.size} photos from ${peer.name}…")
        val saved = photos.mapNotNull { (name, jpg) -> CameraShots.saveReceived(appContext, name, jpg, DeviceLink.shortName(peer.name)) }
        return StepResult(
            saved.isNotEmpty(),
            if (saved.isNotEmpty()) "Here are ${peer.name}'s ${saved.size} most recent photos, sir. Tap OPEN to see one, or SHARE to keep it."
            else "I got ${peer.name}'s photos but couldn't save them here.",
            saved,
        )
    }

    /** "Receive this call on my G-tab" / "end the call on my S22": that phone's XARVIS does it. */
    private suspend fun callOnOtherPhone(answer: Boolean, message: String): Reply {
        val peers = link.pairedPeers()
        val peer = DeviceLink.namedIn(message, peers.map { it.name })?.let { n -> peers.firstOrNull { it.name == n } }
            ?: peers.firstOrNull()
            ?: return Reply("📞 I'm not linked to another phone yet, sir.")
        return try {
            Reply("📞 ${peer.name}: " + link.remoteTask(peer, org.json.JSONObject().put("action", "call").put("answer", answer)))
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Reply("📞 I couldn't reach ${peer.name}: ${e.message ?: e.javaClass.simpleName}.")
        }
    }

    /** "Send me the ComicsVerse blueprint from my S22": the other phone finds it by name and sends it here. */
    private suspend fun fileFromPhone(query: String, message: String, onPartial: (String) -> Unit): Reply {
        val peers = link.pairedPeers()
        val peer = DeviceLink.namedIn(message, peers.map { it.name })?.let { n -> peers.firstOrNull { it.name == n } }
            ?: peers.firstOrNull()
            ?: return Reply("📁 I'm not linked to another phone yet, sir. Type \"devices\" to check.")
        onPartial("📁 Asking ${peer.name} for “$query”…")
        val found = try {
            link.remoteFindFiles(peer, query)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val why = e.message ?: e.javaClass.simpleName
            return Reply(
                if (why.contains("unknown request", ignoreCase = true)) "📁 ${peer.name}'s XARVIS is too old to send files by name, sir — update it first (\"update my ${DeviceLink.shortName(peer.name)}\")."
                else "📁 I couldn't reach ${peer.name}: $why. XARVIS must be running on it, and ☰ → 🌐 Always connected must say Connected on both phones.",
            )
        }
        if (found.files.isEmpty()) return Reply("📁 ${peer.name}: ${found.note.ifBlank { "nothing found for “$query”." }}")
        onPartial("📁 Saving ${found.files.size} file(s) from ${peer.name}…")
        val store = com.xarvis.ai.files.FileStore(appContext)
        val saved = found.files.map { f ->
            val clean = f.name.replace(Regex("""[\\/:*?"<>|]"""), "_").take(120).ifBlank { "file" }
            store.saveBytes(clean, f.mime.ifBlank { "application/octet-stream" }, f.bytes, "from-" + DeviceLink.shortName(peer.name))
        }
        val text = "📁 From ${peer.name} (Downloads › XARVIS): " + saved.joinToString(", ") { it.name } + "." +
            (if (found.note.isNotBlank()) "\n" + found.note else "")
        return Reply(text, saved)
    }

    /** Searches Rex's folders; the message is what Gemma reads to answer. */
    private suspend fun searchPhone(query: String, onPartial: (String) -> Unit): StepResult {
        if (phoneSearch.folders().isEmpty()) return StepResult(
            false,
            "I can only search folders you've given me, sir, and there aren't any yet. " +
                "Open ☰ → Search folders → ADD FOLDER and pick a folder (for example your Rex folder or Documents).",
        )
        val found = phoneSearch.search(query, onPartial)
        if (found.files.isEmpty() && found.snippets.isEmpty()) return StepResult(
            false, "I searched ${found.scanned} files in your folders and found nothing about \"$query\".",
        )
        val text = buildString {
            append("Search of Rex's folders for \"$query\":\n")
            if (found.files.isNotEmpty()) append("Files: ").append(found.files.joinToString(", ") { it.name }).append("\n")
            found.snippets.forEach { append("- ").append(it).append("\n") }
        }
        return StepResult(true, text, found.files)
    }

    /** Gemma's text plus the results of the tools it asked for, and the files it wrote. */
    private suspend fun finishReply(message: String, raw: String): Reply {
        currentCoroutineContext().ensureActive() // after STOP, don't run the tools
        val (fileBlocks, rest) = FileBlocks.split(raw)
        val text = fixIdentity(ToolCalls.visibleText(rest))
        val known = facts()
        val steps: List<Step> = fileBlocks.map { Step.MakeFile(it) } + onPhone(message, forUser(message, ToolCalls.parse(rest).filterNot { it is Step.Lookup || it is Step.WebRead || it is Step.WebSearch || it is Step.WebImages || it is Step.Recall || it is Step.Project || it is Step.ProjectNews || it is Step.SearchPhone || it is Step.RemoteGallery })).map { step ->
            val doc = lastDocument
            if (step is Step.ConvertFile && doc != null) {
                return@map Step.MakeFile(FileBlock(doc.name.substringBeforeLast('.') + "." + step.format, doc.text))
            }
            // Small models sometimes answer "what is my name?" by re-saving the fact; say it instead.
            val fact = (step as? Step.Remember)?.fact
            if (fact != null && known.any { it.equals(fact, ignoreCase = true) }) {
                Step.Respond(fact.replaceFirstChar { it.uppercase() }.trimEnd('.') + ".")
            } else {
                step
            }
        }
        val searched = foundFiles.toList().also { foundFiles.clear() }
        val claims = Claims.saysDone(message, text)
        if (steps.isEmpty()) return Reply(if (claims && searched.isEmpty()) Claims.NOT_DONE else text.ifEmpty { "…" }, searched, via = lastVia)
        val results = run(steps)
        // Gemma tends to claim the photo is already taken ("I have taken a photo…") before the camera has
        // even opened; for camera steps the step's own message says what really happened.
        // The same for anything else it says is done: only the steps know.
        val said = if (claims || steps.any { it is Step.TakePhoto || it is Step.WhoIsThis }) "" else text
        val reply = if (said.isEmpty()) results else results.copy(text = "$said\n${results.text}")
        return reply.copy(files = searched + reply.files, via = lastVia)
    }

    /** Words naming the OTHER phone ("galaxy", "s22", "ultra" on the benco), never this phone's own. */
    private fun otherPhoneWords(): Set<String> {
        fun words(name: String) = name.lowercase().split(Regex("""[^a-z0-9]+""")).filter { it.length >= 2 }
        val mine = words(link.deviceName).toSet()
        val theirs = link.pairedPeers().flatMap { words(it.name) } + listOf("s22", "galaxy", "ultra", "benco")
        return theirs.filter { it !in mine && it !in NAME_FILLER }.toSet()
    }

    /**
     * Do it ON the other phone, through its XARVIS Hands (it must allow remote control): open an app, tap,
     * type, or read its screen and answer from it with the brain — kept on-device, it may be private chats.
     */
    private suspend fun onOtherPhone(cmd: OtherPhoneCommands.Cmd, onPartial: (String) -> Unit): Reply {
        val peer = link.reachable().firstOrNull()?.first
            ?: return Reply("I can't reach your other phone, sir. Make sure XARVIS is running on it and ☰ → 🌐 Always connected says Connected on both phones.")
        forceLocalThisTurn = true
        return try {
            when (cmd) {
                is OtherPhoneCommands.Open -> {
                    onPartial("Opening ${cmd.app} on ${peer.name}…")
                    val opened = link.remoteAct(peer, "open", cmd.app)
                    val then = cmd.then ?: return Reply("$opened (on ${peer.name})", via = peer.name)
                    kotlinx.coroutines.delay(OTHER_PHONE_APP_WAIT_MS) // let the app come up before looking at it
                    when (val next = OtherPhoneCommands.followUp(then)) {
                        is OtherPhoneCommands.Read -> readOtherPhone(peer, next.question, onPartial)
                        else -> onOtherPhone(next, onPartial).let { it.copy(text = opened + "\n" + it.text) }
                    }
                }
                is OtherPhoneCommands.Read -> readOtherPhone(peer, cmd.question, onPartial)
                is OtherPhoneCommands.Tap -> Reply(link.remoteAct(peer, "tap", cmd.label), via = peer.name)
                is OtherPhoneCommands.Type -> Reply(link.remoteAct(peer, "type", cmd.text), via = peer.name)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Reply("I couldn't do that on ${peer.name}: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * XARVIS doing a job by itself in a phone's apps (PhoneAgent): this phone through its own Hands, or the
     * linked one over the link. Its screens are Rex's private data, so the brain is Gemma on the S22, never
     * the cloud. Confirmations go where Rex is looking: on top of the app here, or the Ask card for the other phone.
     */
    /**
     * Task mode: here on the phone with XARVIS Hands built in (the S22), or sent over the link from a phone without it
     * (the benco) or when Rex names the other phone — "task on my S22: …". Progress, questions and the result of a task
     * sent elsewhere come back into this chat (Handler.taskNews), and "answer: …" / "stop the task" go back to it.
     */
    /**
     * A job said without "task:" ("open Ninja VPN and connect it…") is taken only when it can be done: it names the other
     * phone, or this phone runs Task mode and has that app. Otherwise the message goes on as before (the brain, "open").
     */
    private fun taskPlausible(cmd: com.xarvis.ai.task.TaskCommands.Cmd): Boolean {
        if (cmd !is com.xarvis.ai.task.TaskCommands.Cmd.Start || !cmd.implicit) return true
        if (cmd.where?.let { DeviceLink.namedIn(it, link.pairedPeers().map { p -> p.name }) } != null) return true
        val app = cmd.app ?: return false
        return com.xarvis.ai.hands.HandsBridge.builtIn &&
            runCatching { com.xarvis.ai.device.DeviceCapabilityManager(appContext).findApp(app) != null }.getOrDefault(false)
    }

    /**
     * "update everything" / "update my S22" / "update both phones" (13 Nov 2026, Rex: "update all at one time"): XARVIS
     * Updater updates XARVIS, XARVIS Remote and itself with the small updates — here it opens and does it all at once;
     * on a linked phone it runs in the background and the progress comes back here. Null = not about Rex's phones after
     * all ("update my CV" — the chat answers it).
     */
    private suspend fun updateCommand(cmd: UpdateCommands.Cmd): Reply? {
        val peers = link.pairedPeers()
        val named = cmd.where?.let { DeviceLink.namedIn(it, peers.map { p -> p.name }) }?.let { n -> peers.firstOrNull { it.name == n } }
        val thisOne = cmd.where != null && DeviceLink.namedIn(cmd.where, listOf(link.deviceName)) != null
        if (cmd.where != null && named == null && !thisOne) {
            return if (cmd.phoneOnly) null else Reply("⬆ I don't have a linked phone called “${cmd.where}”, sir.")
        }
        val there = when {
            thisOne -> emptyList()
            cmd.both -> link.reachable().map { it.first }
            named != null -> listOf(named)
            else -> emptyList()
        }
        if (cmd.both && there.isEmpty() && peers.isNotEmpty()) {
            return Reply("⬆ I can't reach your other phone right now, sir — XARVIS must be running on it and ☰ → 🌐 Always connected must say Connected on both phones.")
        }
        val lines = ArrayList<String>()
        for (peer in there) {
            lines += try {
                "⬆ ${peer.name}: " + link.remoteTask(peer, org.json.JSONObject().put("action", "update"))
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                "⬆ ${peer.name} couldn't: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        if (thisOne || cmd.both || named == null) {
            lines += if (com.xarvis.ai.update.Updates.openUpdater(appContext, updateAll = true)) {
                "⬆ Opening XARVIS Updater — it updates everything on this phone at once with the small updates (XARVIS restarts on the way)."
            } else {
                "⬆ XARVIS Updater isn't on this phone yet, sir: tap UPDATE on the main screen and choose “Get XARVIS Updater” (1.5 MB)."
            }
        }
        return Reply(lines.joinToString("\n"))
    }

    /** Task mode, skills and the night shift: here on the S22, else on the S22 over the link. Null = not for Task mode after all. */
    private suspend fun taskCommand(cmd: com.xarvis.ai.task.TaskCommands.Cmd): Reply? {
        val tasks = com.xarvis.ai.task.TaskManager
        val canHere = com.xarvis.ai.hands.HandsBridge.builtIn
        val whereWords = when (cmd) {
            is com.xarvis.ai.task.TaskCommands.Cmd.Start -> cmd.where
            is com.xarvis.ai.task.TaskCommands.Cmd.Skill -> cmd.where
            is com.xarvis.ai.task.TaskCommands.Cmd.Night -> cmd.where
            is com.xarvis.ai.task.TaskCommands.Cmd.NightList -> cmd.where
            is com.xarvis.ai.task.TaskCommands.Cmd.NightClear -> cmd.where
            else -> null
        }
        val named = whereWords
            ?.let { DeviceLink.namedIn(it, link.pairedPeers().map { p -> p.name }) }
            ?.let { name -> link.pairedPeers().firstOrNull { it.name == name } }
        val busyHere = tasks.busy()
        val here = named == null && canHere && when (cmd) {
            is com.xarvis.ai.task.TaskCommands.Cmd.Answer, com.xarvis.ai.task.TaskCommands.Cmd.Stop -> busyHere
            else -> true
        }
        if (here) {
            return when (cmd) {
                is com.xarvis.ai.task.TaskCommands.Cmd.Skill -> {
                    // Not one of Rex's skills: it's just a sentence ("do my homework") — the chat answers it.
                    val (skill, values) = com.xarvis.ai.task.Skills.resolve(tasks.skills(appContext).all(), cmd) ?: return null
                    tasks.runSkill(appContext, skill, values)?.let { Reply("🎓 I can't run it yet, sir: $it") }
                        ?: Reply("🎓 On it, sir — “${skill.name}”, the way you showed me. STOP any time (the ✱ at the top).")
                }
                com.xarvis.ai.task.TaskCommands.Cmd.Skills -> Reply(com.xarvis.ai.task.Skills.list(tasks.skills(appContext).all()))
                is com.xarvis.ai.task.TaskCommands.Cmd.Night -> {
                    val job = com.xarvis.ai.task.NightShiftRunner.add(appContext, cmd.what, cmd.hour, cmd.minute)
                    Reply(
                        "🌙 On the night shift, sir: ${job.time()} every night — ${job.what}. The report goes to your other phone. " +
                            "If this phone is locked then, I'll say so there and wait for you to unlock it (XARVIS Remote).",
                    )
                }
                is com.xarvis.ai.task.TaskCommands.Cmd.NightList -> Reply(nightShiftText())
                is com.xarvis.ai.task.TaskCommands.Cmd.NightClear -> {
                    com.xarvis.ai.task.NightShiftRunner.clear(appContext)
                    Reply("🌙 Night shift cleared, sir.")
                }
                is com.xarvis.ai.task.TaskCommands.Cmd.Start -> tasks.start(appContext, cmd.goal, app = cmd.app)
                    ?.let { Reply("🧠 Task mode can't start yet, sir: $it") }
                    ?: Reply("🧠 On it, sir — planning it and doing it now. Follow along in ☰ → 🧠 Task mode or the notification; STOP any time.")
                is com.xarvis.ai.task.TaskCommands.Cmd.Answer -> if (tasks.waitingForAnswer()) {
                    tasks.answer(cmd.text)
                    Reply("🧠 Got it, carrying on.")
                } else Reply("🧠 There's no question waiting, sir. ${tasks.statusLine()}")
                com.xarvis.ai.task.TaskCommands.Cmd.Stop -> {
                    tasks.stop()
                    Reply("⏹ Stopping the task.")
                }
                com.xarvis.ai.task.TaskCommands.Cmd.Status -> Reply("🧠 ${tasks.status(appContext)}")
                com.xarvis.ai.task.TaskCommands.Cmd.Resume -> {
                    val cut = tasks.cutOff(appContext)
                    tasks.resume(appContext)?.let { Reply("🧠 I can't go on, sir: $it") }
                        ?: Reply("🧠 Going on, sir. ${cut?.line().orEmpty()} I look first, so nothing is done twice.")
                }
            }
        }
        if ((cmd is com.xarvis.ai.task.TaskCommands.Cmd.Answer || cmd is com.xarvis.ai.task.TaskCommands.Cmd.Stop) && canHere && named == null && link.pairedPeers().isEmpty()) {
            return Reply("🧠 ${tasks.statusLine()}")
        }
        val peer = named ?: link.reachable().firstOrNull()?.first
            // "do my homework" with the S22 out of reach: likely just a sentence — the chat answers it.
            ?: return if (cmd is com.xarvis.ai.task.TaskCommands.Cmd.Skill) null
            else Reply("🧠 I can't reach your S22 to do that, sir. Make sure XARVIS is running on it and ☰ → 🌐 Always connected says Connected on both phones.")
        val body = when (cmd) {
            is com.xarvis.ai.task.TaskCommands.Cmd.Start -> org.json.JSONObject().put("action", "start").put("goal", cmd.goal).put("app", cmd.app ?: "")
            is com.xarvis.ai.task.TaskCommands.Cmd.Answer -> org.json.JSONObject().put("action", "answer").put("text", cmd.text)
            com.xarvis.ai.task.TaskCommands.Cmd.Stop -> org.json.JSONObject().put("action", "stop")
            com.xarvis.ai.task.TaskCommands.Cmd.Status -> org.json.JSONObject().put("action", "status")
            com.xarvis.ai.task.TaskCommands.Cmd.Resume -> org.json.JSONObject().put("action", "resume")
            is com.xarvis.ai.task.TaskCommands.Cmd.Skill -> org.json.JSONObject().put("action", "skill").put("name", cmd.name).put("value", cmd.value ?: "").put("raw", cmd.raw)
            com.xarvis.ai.task.TaskCommands.Cmd.Skills -> org.json.JSONObject().put("action", "skills")
            is com.xarvis.ai.task.TaskCommands.Cmd.Night -> org.json.JSONObject().put("action", "night_add").put("what", cmd.what).put("hour", cmd.hour).put("minute", cmd.minute)
            is com.xarvis.ai.task.TaskCommands.Cmd.NightList -> org.json.JSONObject().put("action", "night_list")
            is com.xarvis.ai.task.TaskCommands.Cmd.NightClear -> org.json.JSONObject().put("action", "night_clear")
        }
        return try {
            val text = link.remoteTask(peer, body)
            Reply(
                when (cmd) {
                    is com.xarvis.ai.task.TaskCommands.Cmd.Start -> "🧠 ${peer.name} is on it, sir. Its progress, any question and the result will show up here."
                    is com.xarvis.ai.task.TaskCommands.Cmd.Skill -> "🎓 ${peer.name} is on it, sir — the way you showed it. The result will show up here."
                    else -> "🧠 ${peer.name}: $text"
                },
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            // "do my homework" when the S22 has no such skill: just a sentence for the chat.
            if (cmd is com.xarvis.ai.task.TaskCommands.Cmd.Skill && e.message?.contains(NO_SKILL) == true) return null
            Reply("🧠 ${peer.name} couldn't: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private suspend fun runPhoneTask(task: PhoneTask.Task, onPartial: (String) -> Unit): Reply {
        forceLocalThisTurn = true
        brainReady(onPartial)
        // Rex's request is his permission for the steps it needs: no Yes/No questions on the way (Nov 2026).
        val target: PhoneAgent.Target
        if (task.onOtherPhone) {
            val peer = link.reachable().firstOrNull()?.first
                ?: return Reply("I can't reach your other phone, sir. Make sure XARVIS is running on it and ☰ → 🌐 Always connected says Connected on both phones.")
            target = LinkedPhone(link, peer)
        } else {
            val here = LocalPhone(appContext, link.deviceName)
            if (!here.available()) {
                return Reply(
                    "To use this phone by myself I need XARVIS Hands switched on, sir: ☰ → XARVIS Hands" +
                        if (com.xarvis.ai.hands.HandsBridge.builtIn) "." else " (on this phone, the XARVIS Hands app).",
                )
            }
            target = here
        }
        onPartial("🤖 On it, sir — working on ${target.name}. The red banner's STOP stops me.")
        var diary: () -> String = { "" }
        val page = com.xarvis.ai.know.ProjectBrain.job(appContext, task.goal)
        val agent = PhoneAgent(
            target = target,
            think = { prompt -> agentThink(prompt, onPartial) },
            // The diary is kept while it works, so a job that hangs can be read too.
            progress = { onPartial(it); if (it.startsWith("🤖 Step")) runCatching { com.xarvis.ai.mission.CrashLog.job(appContext, diary()) } },
            pause = { ms -> kotlinx.coroutines.delay(ms) },
            see = { prompt, jpeg -> agentSee(prompt, jpeg) },
            careful = true,
            tips = { app -> com.xarvis.ai.task.TaskManager.lessons(appContext).forApp(app) },
            learn = { app, tip -> com.xarvis.ai.task.TaskManager.lessons(appContext).add(app, tip) },
            book = page,
        )
        // Which page helped, so the diary shows whether the job book was used.
        val opened = page.lineSequence().firstOrNull()?.takeIf { it.isNotBlank() }?.let { "(job book: $it)\n" }.orEmpty()
        diary = { "(still working) " + opened + agent.diary() }
        // The same request as before: repeat what worked then (seconds, no brain); the brain only looks at the end.
        val book = com.xarvis.ai.task.TaskManager.learned(appContext)
        val name = learnedName(task)
        // A route that starts by hunting for the icon on the home screen is learned again, from the app itself (26 Dec 2026).
        val known = book.exact(name)?.takeIf { k ->
            val first = k.steps.firstOrNull()
            ((PhoneAgent.appIn(task.goal) == null && PhoneAgent.startOf(page) == null) || first is com.xarvis.ai.task.SkillStep.Open ||
                (first is com.xarvis.ai.task.SkillStep.Do && first.line.startsWith("url "))).also { if (!it) book.delete(k.name) }
        }
        var broke = false
        val result = try {
            val replayed = known?.let { replayLearned(target, it, onPartial) { broke = true } }.orEmpty()
            val said = try { agent.run(task.goal, replayed) } finally { com.xarvis.ai.mission.CrashLog.job(appContext, opened + agent.diary()) }
            when {
                known == null -> if (agent.finished) agent.trail.skill(name, System.currentTimeMillis())?.let { book.learn(it, com.xarvis.ai.task.Trail.KEEP) }
                broke || !agent.finished -> book.delete(known.name) // it doesn't lead there any more: learned again next time
                else -> book.recordRun(known.name, true, true, said, System.currentTimeMillis())
            }
            said
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            "I had to stop: ${e.message ?: e.javaClass.simpleName}"
        }
        return Reply("🤖 $result", via = target.name)
    }

    /** A job on the other phone is another job: its screens differ. */
    private fun learnedName(task: PhoneTask.Task) = task.goal + if (task.onOtherPhone) " (other phone)" else ""

    /** Repeats a job XARVIS did before; what it did, for the brain that finishes or checks it. */
    private suspend fun replayLearned(target: PhoneAgent.Target, skill: com.xarvis.ai.task.Skill, onPartial: (String) -> Unit, broken: () -> Unit): List<String> {
        onPartial("⚡ I've done this before — repeating it…")
        target.begin()
        val r = com.xarvis.ai.task.SkillRunner(
            com.xarvis.ai.task.TargetEnv(target, onPartial) { ms -> kotlinx.coroutines.delay(ms) },
            com.xarvis.ai.task.TaskManager.lessons(appContext), brainHelp = false,
        ).run(skill)
        if (!r.ok) {
            broken()
            // Nothing was tapped or typed yet: start over the normal way instead of from the middle of nowhere.
            if (skill.steps.take(r.stepsDone).all { it is com.xarvis.ai.task.SkillStep.Open || it is com.xarvis.ai.task.SkillStep.Do }) return emptyList()
        }
        return skill.steps.take(r.stepsDone).map { it.describe() + " (already done just now by repeating last time's steps)" } +
            if (r.ok) "(all of last time's steps are repeated: if the screen shows the goal is reached, reply DONE with the result; never do a step twice)"
            else "(repeating stopped: ${r.summary.take(160)} — go on from here, and don't do the steps above again)"
    }

    /**
     * One step's decision by Gemini looking at the screenshot (free; Rex chose it over a paid brain, 15 Nov 2026). Null
     * when Gemini can't (no key, offline, out of its free quota, or Rex's 🔒): then Gemma decides from the list alone.
     */
    private suspend fun agentSee(prompt: String, jpeg: ByteArray): String? {
        // While every brain that sees is resting, the list of what's on screen decides at once.
        if (settings.getBoolean("privateLock", false) || !cloud.sightAwake(freeOnly = true) || !cloud.online()) return null
        val b64 = android.util.Base64.encodeToString(jpeg, android.util.Base64.NO_WRAP)
        // A slow look isn't worth waiting for: the list goes on without it.
        return runCatching { kotlinx.coroutines.withTimeoutOrNull(15_000) { cloud.see(PhoneAgent.SYSTEM, prompt, b64, "image/jpeg", 400, freeOnly = true).text } }
            .onFailure { android.util.Log.w("XarvisAgent", "No cloud brain could look; deciding from the list", it) }
            .getOrNull()?.takeIf { it.isNotBlank() }
    }

    /**
     * One step's decision from the list of what's on screen: any cloud brain (they all read; before 25 Dec 2026 a
     * used-up Gemini meant the small Gemma at once), then this phone's Gemma, or the linked phone's.
     */
    private suspend fun agentThink(prompt: String, onPartial: (String) -> Unit): String? {
        if (!settings.getBoolean("privateLock", false) && cloud.anyFreeKey() && cloud.online()) {
            // The plan and the check before "done" are extras: they never hold up the job for long. The call runs apart,
            // because a network call can't be cut off in the middle: STOP and the time limit don't wait for it.
            val extra = prompt.startsWith("PLAN") || prompt.startsWith("CHECK")
            val call = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async { runCatching { cloud.chat(PhoneAgent.SYSTEM, prompt, 400, freeOnly = true) {}.text }.getOrNull() }
            val said = try {
                kotlinx.coroutines.withTimeoutOrNull(if (extra) EXTRA_THINK_MS else THINK_MS) { call.await() }
            } finally {
                call.cancel()
            }
            if (!said.isNullOrBlank()) return said
            if (extra) return null
        }
        if (llm.isReady) return runCatching { llm.oneShot(PhoneAgent.SYSTEM, prompt) }.getOrNull()
        val brain = linkedBrain(onPartial) ?: return null
        return runCatching { link.remoteThink(brain, PhoneAgent.SYSTEM, prompt) }.getOrNull()
    }

    /** A linked phone's PhoneAgent step, decided by this phone's Gemma. */
    suspend fun thinkForPeer(system: String, text: String): String? =
        if (llm.isReady) llm.oneShot(system, text) else null

    private suspend fun readOtherPhone(peer: Peer, question: String, onPartial: (String) -> Unit): Reply {
        onPartial("Reading ${peer.name}'s screen…")
        val screen = link.remoteAct(peer, "read")
        val prompt = "(Below is the text on the screen of Rex's ${peer.name} right now, read by XARVIS Hands; the app's " +
            "name is in [brackets] and the lines run top to bottom. Answer Rex from it only — if what he asks about isn't " +
            "there, say what IS on the screen. Don't use any TOOL.)\n<<<\n$screen\n>>>\n\nRex: $question"
        return askGemma(question, onPartial, prompt)
    }

    /** Words of this phone's and the linked phones' names ("benco", "v91s"…), which Rex may say in a command. */
    private fun deviceWords(): Set<String> = (listOf(link.deviceName) + link.pairedPeers().map { it.name })
        .flatMap { it.lowercase().split(Regex("""[^a-z0-9]+""")) }.filter { it.isNotBlank() }.toSet()

    private suspend fun run(steps: List<Step>): Reply {
        val results = engine.execute(steps)
        return Reply(results.joinToString("\n") { it.message }.trim(), results.flatMap { it.files })
    }

    /**
     * Rex asked about a particular phone ("what is s22 ultra battery status", typed on the benco):
     * Gemma only says "battery", so the battery is read on the phone he named.
     */
    private fun onPhone(message: String, steps: List<Step>): List<Step> {
        val names = listOf(link.deviceName) + link.pairedPeers().map { it.name }
        val named = DeviceLink.namedIn(message, names)
        val other = named?.takeIf { it != link.deviceName }
        // "show the S22's gallery/photos" from another phone → fetch that phone's recent photos.
        if (other != null && WANTS_GALLERY.containsMatchIn(message)) {
            return steps.map {
                if (it is Step.RemoteGallery) Step.RemoteGallery(other)
                else if (it is Step.LaunchApp && it.appName.contains(Regex("(?i)gallery|photos"))) Step.RemoteGallery(other)
                else it
            }
        }
        if (steps.none { it == Step.Battery } || other == null) return steps
        return steps.map { if (it == Step.Battery) Step.DeviceBattery(other) else it }
    }

    /** Just after a restart the model takes about a minute to load: wait for it rather than fail. */
    private suspend fun brainReady(onPartial: (String) -> Unit) {
        // The cloud brain can answer right away, so don't keep Rex waiting while Gemma loads.
        if (llm.isReady || !llm.modelPresent() || useCloud()) return
        onPartial("One moment, sir, my brain is still waking up…")
        llm.awaitLoaded(BRAIN_LOAD_WAIT_MS)
    }

    /**
     * The linked phone's Gemma, for a phone without one (the benco). Right after the S22's XARVIS starts, its
     * model takes about a minute to load: wait for it then, instead of saying it "isn't reachable" (Rex got
     * that while the S22 was right there, still loading).
     */
    private suspend fun linkedBrain(onPartial: (String) -> Unit): Peer? {
        val answering = link.reachable()
        answering.firstOrNull { it.second }?.let { return it.first }
        val waking = answering.map { it.first }.firstOrNull { peer ->
            runCatching { link.remoteStatus(peer).contains("AI model: loading") }.getOrDefault(false)
        } ?: return null
        onPartial("${waking.name}'s brain is still waking up, sir — one moment…")
        val until = System.currentTimeMillis() + BRAIN_LOAD_WAIT_MS
        while (System.currentTimeMillis() < until) {
            kotlinx.coroutines.delay(LINKED_BRAIN_POLL_MS)
            link.findBrain()?.let { return it }
        }
        return null
    }

    private fun noBrain(): String = when (val s = llm.status.value) {
        LlmStatus.Loading -> "My AI model is still loading. Try again in a moment."
        is LlmStatus.Failed -> "My AI model couldn't start (${s.reason}), and no linked phone with one is reachable."
        // Said plainly (30 Dec 2026): the long text about linked phones hid the real reason.
        else -> if (!cloud.online()) "This phone has no internet right now, sir, and no AI model of its own, so I can't answer that. " +
            "I can still open apps, set alarms and reminders, do sums, remember things and more." else "There's no AI model on this phone and the linked phone with one isn't reachable. " +
            "Make sure XARVIS is running on it and ☰ → 🌐 Always connected says Connected on both phones (or put both phones on the same Wi-Fi)."
    }

    /**
     * Every saved memory, oldest first. Only if they'd crowd out the 4096-token context are the
     * ones that have nothing to do with his message left out, oldest first ([MAX_FACT_CHARS] is roughly a fifth of it).
     */
    private suspend fun facts(): List<String> {
        val newestFirst = memory.allFacts().sortedByDescending { it.timestamp }.map { it.content }
            .filterNot { PAIRING_CODE.matches(it.trim()) } // a code typed without "code" was once saved as a memory
        return com.xarvis.ai.memory.FactBook.pick(newestFirst, currentMessage, MAX_FACT_CHARS).reversed()
    }

    private suspend fun systemPrompt(): String = buildPrompt(facts(), history, healthContextThisTurn)

    /** Rex's health record as text for the prompt, newest kept if it's very long; "" if empty. */
    private suspend fun healthRecord(): String {
        val entries = runCatching { memory.healthEntries() }.getOrDefault(emptyList())
        if (entries.isEmpty()) return ""
        val full = entries.joinToString("\n\n") { it.content.trim() }
        return if (full.length <= HEALTH_MAX_CHARS) full else "…(older entries omitted)…\n\n" + full.takeLast(HEALTH_MAX_CHARS)
    }

    /** Earlier chats matching [query] (the latest ones if it's blank), as text for Gemma. */
    private suspend fun recall(query: String): String {
        val found = runCatching {
            if (query.isBlank()) memory.recentExchanges(RECALL_LATEST) else memory.searchExchanges(query, RECALL_MATCHES)
        }.getOrDefault(emptyList())
        val title = if (query.isBlank()) "Your latest chats with Rex" else "Earlier chats with Rex about \"$query\""
        if (found.isEmpty()) return "$title: none found."
        return "$title (oldest first):\n" + found.joinToString("\n") { e ->
            "[${WHEN.format(java.util.Date(e.time))}] Rex: ${e.user.take(300)} | You: ${e.reply.take(400)}"
        }
    }

    private fun nightShiftText(): String =
        com.xarvis.ai.task.NightShift.describe(com.xarvis.ai.task.NightShiftRunner.jobs(appContext)) +
            (com.xarvis.ai.task.NightShiftRunner.lastReport(appContext)?.let { "\n\nLast night:\n$it" } ?: "")

    companion object {
        /** How long the phone agent waits for its plan or check, and for a step's decision. */
        private const val EXTRA_THINK_MS = 20_000L
        private const val THINK_MS = 90_000L

        private const val YOUTUBE = "com.google.android.youtube"
        /** The S22's answer when a "do my X" names no skill there (the benco then lets the chat answer). */
        const val NO_SKILL = "no skill called"

        /** "task: make a YouTube Short about Mars" (also "big task -", "complex task:") → the goal for Task mode. */
        internal fun taskGoal(message: String): String? =
            (com.xarvis.ai.task.TaskCommands.parse(message) as? com.xarvis.ai.task.TaskCommands.Cmd.Start)?.goal
        internal fun buildPrompt(facts: List<String>, history: String = "", health: String = ""): String = buildString {
            append(SYSTEM_PROMPT)
            if (facts.isNotEmpty()) {
                append("\n\nFacts you know about Rex (use them to personalise your answers when relevant — his health, work, family, preferences — and bring them up naturally when they matter):\n")
                facts.forEach { append("- $it\n") }
            }
            if (health.isNotBlank()) {
                append("\n\nRex's health record (use it when giving health, diet, fitness or lifestyle advice — tailor advice to it and flag anything that could affect his conditions; never invent medical facts, and this is not a substitute for a doctor):\n")
                append(health).append("\n")
            }
            if (history.isNotBlank()) append("\n\n").append(history)
        }

        /** A health/medical/diet question: Rex's health record is added to the prompt for it. */
        private val HEALTH_Q = Regex(
            """(?i)\b(health|healthy|medical|medicine|doctor|symptom|diet|nutrition|calorie|eat|eating|food|meal|drink|sugar|glucose|diabet|insulin|liver|fatty|kidney|weight|lose weight|obese|bmi|sleep|insomnia|pain|ache|reflux|acid|stomach|bowel|stool|constipat|fissure|itch|rash|bite|infection|uti|urine|blood pressure|cholesterol|fast(?:ing)?|exercise|workout|fit(?:ness)?|protein|carb|fat\b|egg|supplement|vitamin)\b""",
        )
        private const val HEALTH_MAX_CHARS = 6000

        private const val HISTORY_EXCHANGES = 8
        /** Exchanges of this chat sent with every brain call. */
        private const val RECENT_TURNS = 6
        /** The cloud brains get much more of the chat (they have room for it). */
        private const val CLOUD_TURNS = 20
        private const val CLOUD_HISTORY_CHARS = 12000
        private const val RECENT_CHAT_TOPICS = 5

        /** The mark of a message that would have gone to a brain, while XARVIS checks itself. */
        private const val TO_BRAIN = "to a brain"

        fun newChatId(): String = "chat-" + System.currentTimeMillis()
        private const val MAX_HISTORY_CHARS = 3500
        private const val RECALL_LATEST = 12
        private const val RECALL_MATCHES = 8
        private val WHEN = java.text.SimpleDateFormat("d MMM h:mm a", java.util.Locale.ENGLISH)

        /** Recent exchanges for the prompt, newest kept when they don't all fit. */
        internal fun historyNote(exchanges: List<com.xarvis.ai.memory.Exchange>, maxChars: Int = MAX_HISTORY_CHARS): String {
            // A reply's start says what it was about and its end usually asks the question Rex answers next
            // ("Shall we start by researching the hardware?"), so long replies keep both.
            fun short(t: String, n: Int) = if (t.length <= n) t else t.take(n / 3) + " … " + t.takeLast(n * 2 / 3)
            val lines = exchanges.map { "Rex: ${short(it.user, 240)}\nYou: ${short(it.reply, 480)}" }
            var used = 0
            return lines.reversed().takeWhile { used += it.length + 1; used <= maxChars }.reversed().joinToString("\n")
        }

        private const val MAX_FACT_CHARS = 3000
        private const val BRAIN_LOAD_WAIT_MS = 180_000L
        private const val LINKED_BRAIN_POLL_MS = 5_000L
        private const val OTHER_PHONE_APP_WAIT_MS = 2_500L
        /** Words in phone names too common to mean the phone ("plus", "pro"…). */
        private val NAME_FILLER = setOf("plus", "pro", "max", "mini", "lite", "phone", "mobile", "the", "my", "sm")

        /**
         * "take a photo", "open rear camera and take a photo", "take a selfie": straight to the camera.
         * Left to the brain, "rear camera" once set off product research and got a summary of Hitchcock's
         * Rear Window instead. Only a plain command matches — "how do I take a good photo" doesn't.
         */
        private val PHOTO_COMMAND = Regex(
            """(?i)^(?:(?:hey\s+)?[xj]arvis[,\s]+)?(?:please\s+|can you\s+|could you\s+)?""" +
                """(?:open\s+(?:the\s+|my\s+)?(?:rear\s+|back\s+|front\s+|selfie\s+)?camera(?:\s+app)?(?:\s+and|\s+to|,)?\s+)?""" +
                """(?:take|click|capture|snap|shoot)\s+(?:a\s+|my\s+|me\s+a\s+|one\s+|the\s+)?(?:quick\s+)?(?:photo|picture|pic|selfie|snap|shot)""" +
                """(?:\s+(?:with|using|on|from)\s+(?:the\s+)?(?:rear|back|front|selfie)(?:\s+camera)?)?(?:\s+please)?$""",
        )
        // "who am I" in any order ("who I am check with front camera"), and "who is this/she/he".
        private val WHO_SELF = Regex("""(?i)\bwho\s+(?:am\s+i|i\s+am)\b|\b(?:recogni[sz]e|identify)\s+me\b|\bdo\s+you\s+know\s+me\b""")
        private val WHO_OTHER = Regex(
            """(?i)\bwho(?:'s|\s+is|\s+are)\s+(?:this person|these people|this|that|she|he|they|in front of me|in (?:(?:this|the|that|my)\s+)?(?:photo|picture|pic|image|selfie))\b|""" +
                """\bwhose face(?:\s+is\s+(?:this|that))?\b|\b(?:recogni[sz]e|identify)\s+(?:her|him|them|this person|this face)\b|""" +
                """\bdo\s+you\s+(?:know|recogni[sz]e)\s+(?:her|him|them|this person|this face|who this is|who that is)\b""",
        )
        /** Words that may surround a who-question without changing it ("check", "with the front camera"…). */
        private val WHO_FILLER = setOf(
            "hey", "xarvis", "jarvis", "please", "pls", "can", "could", "would", "do", "you", "check", "see", "tell", "me",
            "find", "out", "guess", "now", "quickly", "and", "with", "by", "using", "through", "from", "on", "via",
            "the", "my", "your", "front", "back", "rear", "selfie", "camera", "cam", "for", "just", "ok", "okay",
            "let", "lets", "let's", "look", "is", "it", "who", "ask", "s22", "ultra", "galaxy", "samsung", "benco",
        )
        // "in front of me" is about a person standing there (back camera), not the front camera.
        private val SAYS_FRONT = Regex("""(?i)\bselfie\b|(?<!in\s)\bfront\b(?!\s+of\b)""")
        private val SAYS_BACK = Regex("""(?i)\b(?:back|rear)\b""")

        /**
         * "who is this", "who am I" — in any word order, with harmless extra words — recognised with XARVIS's own
         * face recognition (front camera for "who am I" or when Rex says front/selfie). Null for anything else,
         * including other who-questions ("who am I talking to", "who is this song by"). Exact sentence patterns
         * kept missing Rex's phrasing, so this reads the meaning instead.
         */
        internal fun whoCommand(message: String): Step.WhoIsThis? {
            val t = message.lowercase().trim()
            val self = WHO_SELF.find(t)
            val m = self ?: WHO_OTHER.find(t) ?: return null
            val rest = t.removeRange(m.range).split(Regex("""[^a-z0-9']+""")).filter { it.isNotBlank() }
            if (rest.any { it !in WHO_FILLER }) return null
            val front = when {
                SAYS_FRONT.containsMatchIn(t) -> true
                SAYS_BACK.containsMatchIn(t) -> false
                else -> self != null
            }
            return Step.WhoIsThis(front)
        }

        private val FRONT_CAMERA = Regex("""(?i)\b(?:selfie|front)\b""")

        /** "take a photo" / "click a selfie" anywhere in the sentence (the rest must be [PHOTO_FILLER]). */
        private val PHOTO_CORE = Regex(
            """(?i)\b(?:take|click|capture|snap|shoot)\s+(?:a\s+|my\s+|me\s+a\s+|one\s+|the\s+)?(?:quick\s+)?(?:photo|picture|pic|selfie|snap|shot)s?\b""",
        )
        /** Words that may surround a photo command without changing it ("…and show me here in benco screen"). */
        private val PHOTO_FILLER = setOf(
            "hey", "xarvis", "jarvis", "please", "pls", "can", "could", "would", "you", "now", "quickly", "just", "ok", "okay",
            "open", "the", "my", "your", "rear", "back", "front", "selfie", "camera", "cam", "app", "and", "to", "with",
            "using", "on", "from", "by", "via", "of", "me", "it", "show", "send", "display", "here", "in", "this", "that",
            "screen", "phone", "mobile", "device", "chat", "for", "then", "a", "benco", "s22", "galaxy", "ultra", "samsung",
        )

        /**
         * "take a photo", "take photo with front camera and show me here in benco screen": straight to the camera
         * (on the benco, the linked S22's). [deviceWords]: the linked phones' names, which may be said too.
         * Questions about photos ("how do I take a good photo") have other words and go to the brain.
         */
        internal fun photoCommand(message: String, deviceWords: Set<String> = emptySet()): Step.TakePhoto? {
            val t = message.lowercase().trim().trimEnd('.', '!', '?')
            if (!PHOTO_COMMAND.matches(t)) {
                val m = PHOTO_CORE.find(t) ?: return null
                val rest = t.removeRange(m.range).split(Regex("""[^a-z0-9']+""")).filter { it.isNotBlank() }
                if (rest.any { it !in PHOTO_FILLER && it !in deviceWords }) return null
            }
            return Step.TakePhoto(selfie = FRONT_CAMERA.containsMatchIn(t))
        }

        /** Words that may make up a remote-control request ("take full control of my other phone"). */
        private val REMOTE_FILLER = setOf(
            "hey", "xarvis", "jarvis", "please", "pls", "can", "could", "would", "you", "i", "want", "to", "let", "me", "now",
            "just", "ok", "okay", "remote", "remotely", "control", "take", "full", "access", "of", "over", "the", "my", "its",
            "other", "linked", "phone", "mobile", "device", "screen", "share", "sharing", "mirror", "show", "see", "view",
            "open", "watch", "start", "on", "from", "here", "this", "with", "and", "a", "s22", "benco", "galaxy", "ultra", "samsung",
        )

        /**
         * "control my S22", "remote control", "take full control of my other phone", "show S22 screen": the linked
         * phone's screen to control (like TeamViewer). Every word must belong to such a request ([deviceWords]: the
         * phones' names), so "control the volume" or "how do I control my phone" go elsewhere.
         */
        internal fun remoteCommand(message: String, deviceWords: Set<String> = emptySet()): Boolean {
            val words = message.lowercase().split(Regex("""[^a-z0-9']+""")).map { it.removeSuffix("'s") }.filter { it.isNotBlank() }
            if (words.isEmpty() || words.any { it !in REMOTE_FILLER && it !in deviceWords }) return false
            val device = words.any { it in deviceWords || it in setOf("s22", "benco", "galaxy", "other", "linked") }
            return "remote" in words || "remotely" in words || "mirror" in words ||
                ("control" in words && (device || "phone" in words || "mobile" in words || "screen" in words)) ||
                ("screen" in words && (device || "share" in words || "sharing" in words))
        }

        /** "look", "open your eyes", "XARVIS Eyes": open the separate XARVIS Eyes camera app. */
        internal val OPEN_EYES = Regex(
            """(?i)^(?:(?:hey\s+)?(?:x|j)arvis[,\s]+)?(?:look|take a look|use your eyes|open (?:your |xarvis |jarvis )?eyes|(?:x|j)arvis eyes)$""",
        )
        private const val REMOTE_GALLERY_COUNT = 8
        /** File text sent to a linked phone's Gemma, whose context size isn't known here. */
        private const val REMOTE_DOCUMENT_CHARS = 8000

        /** Whether Gemma's reply asks for a tool or writes a file. */
        internal fun usesTools(raw: String): Boolean = ToolCalls.parse(raw).isNotEmpty() || FileBlocks.split(raw).first.isNotEmpty()

        // Never ask the brain to name people: it can't recognise faces and once called Rex's own selfie a
        // notorious war photo. Faces are recognised by XARVIS's face recognition (FaceMath), not by Gemma.
        private const val PHOTO_HINT = "(Rex sent a photo. Look at it carefully and answer about it. " +
            "You may recognise famous places, landmarks, logos, products, artworks and film posters. " +
            "NEVER say who a person in the photo is: don't name anyone, and don't match a face to a famous person " +
            "or a famous photo — you can't recognise faces. Describe people instead (expression, clothes, setting). " +
            "If he wants facts you're unsure of, add a TOOL: lookup line with good words.)\n\n"

        private const val FOUND_PREFIX = "(Here is what XARVIS found. Use it to answer Rex's last question " +
            "in a few sentences, in your own words (one line when he asks for one line); never copy it out. Don't use another lookup or recall.)\n\n"

        /** The detailed, structured answer Rex wants for a product (like ChatGPT's spec sheet). */
        private const val PRODUCT_PREFIX = "(Here is live web information Rex's assistant found. Give him a " +
            "clear, detailed answer using it, like a good shopping guide:\n" +
            "• one short intro line;\n" +
            "• the key specs, each on its own line as 'Spec: value' — Processor, RAM, Storage, Display, " +
            "Refresh rate, Main camera, Battery, Charging, OS, and anything notable;\n" +
            "• a line starting 'Price:' with the current price/range (if the data doesn't give it, give " +
            "your best estimate in the right currency and mark it 'approx.');\n" +
            "• 2–4 short lines of honest assessment (what it's good at, what to watch out for).\n" +
            "For the hard specs use the facts below and don't invent them; if a spec isn't in the data and " +
            "you aren't sure, say 'not listed'. Prefer INR (₹) for an Indian buyer. Pictures are shown " +
            "separately, so don't describe them. Keep it tidy and skimmable.)\n\n"

        // A product/shopping question: live specs, prices and pictures beat the brain's stale memory.
        private val PRODUCT_SIGNALS = Regex(
            """(?i)\b(pictures?|photos?|images?|pics?|compare|comparison|price|prices|cost|cheap(?:est)?|budget|mid[- ]?range|flagship|specs?|specification|features?|review|phones|laptops|smartphones|tablets|smartwatches|earbuds|headphones|which (?:phone|laptop|one)|best (?:phone|laptop|mobile|tablet|tv|camera|watch|earbuds)|under\s*\d|below\s*\d)\b""",
        )
        private val PRODUCT_BRANDS = Regex(
            """(?i)\b(iphone|galaxy|samsung|motorola|moto|redmi|realme|oneplus|vivo|oppo|xiaomi|poco|nothing|pixel|infinix|tecno|honor|nokia|asus|rog|macbook|ipad|dell|hp|lenovo|acer|msi|cybertruck|playstation|ps5|xbox)\b""",
        )

        private val PICTURE_WORD = Regex("""(?i)pictures?|photos?|images?|pics?""")
        private val DEVICE_ACTION = Regex("""(?i)\b(?:take|click|capture|snap|shoot|call|dial|open|launch|send|share|remind|set|turn|switch|play|record)\b""")
        private val SHOPPING_WORD = Regex("""(?i)\b(?:price|prices|cost|buy|compare|comparison|cheap(?:est)?|budget|specs?|specifications?|review|best|which|under\s*\d|below\s*\d|mid[- ]?range|flagship)\b""")

        /** Rex's product query if his message is a shopping/product question, else null. */
        internal fun wantsProductResearch(message: String): String? {
            // "photo"/"pictures" alone isn't shopping ("take a photo with the front camera" got a Benco
            // phone spec sheet); it only counts next to a real shopping word or a brand.
            val shopping = PRODUCT_SIGNALS.findAll(message).any { !PICTURE_WORD.matches(it.value) }
            val brand = PRODUCT_BRANDS.containsMatchIn(message)
            if (!shopping && !brand) return null
            // An instruction to DO something on the phone ("take a photo on my galaxy", "call…", "open…")
            // isn't a product question unless it also asks about price/specs/comparison.
            if (DEVICE_ACTION.containsMatchIn(message) && !SHOPPING_WORD.containsMatchIn(message)) return null
            val query = message
                .replace(Regex("""(?i)\b(show|me|please|can you|could you|with|proper|some|the|a|an|good|and|its|their|for|detail|details|comparison|compare|pictures?|photos?|images?|pics?)\b"""), " ")
                .replace(Regex("""\s+"""), " ").trim()
            return query.ifBlank { message.trim() }
        }

        private const val NOT_TIME_NUDGE = "(Rex didn't ask what time it is. Answer his last message again, " +
            "without the time tool.)"

        /** Rex asking for the time or date: "what time is it", "kitne baje hain", "aaj kya tarikh hai". */
        private val ABOUT_TIME = Regex(
            """\b(?:what|which|tell|kya|current|aaj)\b.*\b(?:time|date|day|tarikh|din)\b|\btime\s+(?:now|is it|please)\b|""" +
                """\bkitne\s+baje\b|\bwaqt\b|^\W*(?:time|date|day)\W*$""",
            RegexOption.IGNORE_CASE,
        )

        /** Gemma chose the clock although Rex's message isn't asking for the time or date. */
        internal fun mistakenTime(message: String, steps: List<Step>): Boolean =
            Step.ReportTime in steps && !ABOUT_TIME.containsMatchIn(message)

        private const val TOOL_NUDGE = "(Rex wants you to do it now. Reply with only the matching TOOL line, " +
            "or with the FILE block if he asked for a file.)"

        /** A reply that talks about a tool, or says it can't do something, instead of using a tool. */
        private val SKIPPED_TOOL = Regex(
            listOf(
                """\btool\b""", """if you (?:ask|want|tell)""",
                """\b(?:don't|do not)\s+have\s+(?:a|an|any)\s+\w+\s+(?:app|to)\b""",
                """(?:don't|do not|can't|cannot|can not|am unable to|unable to)\s+(?:have\s+)?(?:access|directly|interact|do that|check|see|open|take you|set|call|make|create|save|generate|write)""",
            ).joinToString("|"),
            RegexOption.IGNORE_CASE,
        )

        internal fun skippedTool(reply: String): Boolean = reply.isNotBlank() && SKIPPED_TOOL.containsMatchIn(reply)

        /** Rex's own words asking for a call: "call Atiq", "please ring mom", "Ali ko call karo". */
        private val USER_SAYS_CALL = Regex(
            """^(?:please\s+)?(?:call|phone|ring|dial)\s+\S|\bko\s+(?:call|phone|fone)\b""",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Adjusts Gemma's tool choice to what Rex actually typed. Only when his own message asks
         * for a call is it placed directly (Gemma sometimes looks the contact up instead);
         * a call Gemma decides on by itself only opens the dialer.
         */
        /** Rex asking about jobs to apply for; a web search or a LinkedIn people search then becomes the jobs tool. */
        private val ABOUT_JOBS = Regex("""\b(?:jobs?|vacanc(?:y|ies)|hiring|openings?|apply|requirements?|positions?)\b""", RegexOption.IGNORE_CASE)

        internal fun forUser(message: String, steps: List<Step>): List<Step> {
            val jobs = ABOUT_JOBS.containsMatchIn(message)
            // Rex wants the answer in the app by default, so a plain web search reads the results and
            // replies here (Step.WebSearch); only when he asks to open/browse does it open Google.
            val browse = BROWSE_INTENT.containsMatchIn(message)
            val adjusted = steps.map {
                when {
                    jobs && it is Step.Search -> ToolCalls.jobs(it.query.replace(Regex("(?i)\\blinkedin\\b"), " ").trim())
                    jobs && it is Step.FindInApp && it.app.contains("linkedin", true) -> ToolCalls.jobs(it.query)
                    !jobs && it is Step.Search && !browse -> Step.WebSearch(it.query)
                    else -> it
                }
            }
            // Rex asked to see pictures ("with pictures", "show me photos of…") AND is searching the
            // web: add an image search alongside, using that search's query. (A linked-phone gallery
            // request also says "photos", but it has no web-search step, so it won't trigger this.)
            val searchQuery = adjusted.firstNotNullOfOrNull { (it as? Step.WebSearch)?.query ?: (it as? Step.Search)?.query }
            val withImages = if (WANTS_IMAGES.containsMatchIn(message) && searchQuery != null && adjusted.none { it is Step.WebImages }) {
                adjusted + Step.WebImages(searchQuery)
            } else {
                adjusted
            }
            return inAppCallsFor(message, directMobileFor(message, callsFor(message, photosFor(message, withImages))))
        }

        // Apps XARVIS can't call into with a normal link, so it uses XARVIS Hands (Accessibility)
        // to tap through them: imo and WhatsApp (neither has a call deep-link).
        private val HANDS_CALL_APP = Regex("""(?i)\b(imo|whats\s?app|wa)\b""")
        private val WANTS_VIDEO_CALL = Regex("""(?i)\bvideo\b""")
        // A call anywhere in the message (not just at the start), English or Hinglish.
        private val WANTS_CALL = Regex("""(?i)\b(?:call|phone|ring|dial)\b|\bko\s+(?:call|phone|fone)\b""")
        // Rex explicitly wants a normal cellular call, not an in-app one.
        private val SAYS_MOBILE = Regex("""(?i)\b(?:mobile|cellular|cell|sim|normal call|regular call|direct call|number)\b""")
        // The name after "call ..." (English) or before "... ko call" (Hinglish), as a fallback.
        private val CALL_NAME_EN = Regex("""(?i)\b(?:call|phone|ring|dial)\s+(?:to\s+)?([\p{L}][\p{L}\d .'_-]{0,30})""")
        private val CALL_NAME_HI = Regex("""(?i)([\p{L}][\p{L}\d'_-]{0,30})\s+(?:ko|ku)\s+(?:call|phone|fone)\b""")

        private fun canonicalApp(word: String): String =
            if (word.replace(" ", "").contains("whats", ignoreCase = true) || word.equals("wa", true)) "whatsapp" else "imo"

        private fun nameMatchesApp(name: String, app: String): Boolean =
            if (app == "whatsapp") name.contains("whats", true) || name.equals("wa", true) else name.contains("imo", true)

        /**
         * "call baarish on his mobile / number": force a normal cellular call even mid-sentence, so it
         * isn't routed into an app. ("call X" at the start is already handled by [callsFor].)
         */
        private fun directMobileFor(message: String, steps: List<Step>): List<Step> {
            if (!WANTS_CALL.containsMatchIn(message) || !SAYS_MOBILE.containsMatchIn(message)) return steps
            return steps.map {
                when (it) {
                    is Step.Call -> it.copy(direct = true)
                    is Step.FindContact -> Step.Call(it.name, direct = true)
                    else -> it
                }
            }
        }

        /**
         * "open imo and call baarish" / "call baarish on WhatsApp" / "imo pe baarish ko call karo":
         * when Rex names imo or WhatsApp and wants a call, route it to XARVIS Hands ([Step.AppCall])
         * instead of the dialer, whatever step the brain produced (a call, a contact lookup, or a
         * find-in-app search), and drop any open-app / find-in-app steps (Hands opens the app itself).
         * If Rex explicitly said mobile/number, [directMobileFor] already made it a cellular call and
         * this backs off.
         */
        private fun inAppCallsFor(message: String, steps: List<Step>): List<Step> {
            val word = HANDS_CALL_APP.find(message)?.value ?: return steps
            if (!WANTS_CALL.containsMatchIn(message)) return steps
            if (SAYS_MOBILE.containsMatchIn(message)) return steps // a normal call was asked for
            val app = canonicalApp(word)
            val contact = contactToCall(message, steps, app) ?: return steps
            val video = WANTS_VIDEO_CALL.containsMatchIn(message)
            var added = false
            val out = ArrayList<Step>()
            for (s in steps) {
                // A WhatsApp *message* step the brain added alongside a WhatsApp *call* is dropped too:
                // it once said "placing the whatsapp call" and then opened a message instead.
                val appStep = (s is Step.LaunchApp && nameMatchesApp(s.appName, app)) ||
                    (s is Step.FindInApp && nameMatchesApp(s.app, app)) ||
                    (s is Step.WhatsApp && app == "whatsapp") ||
                    s is Step.Call || s is Step.FindContact
                if (appStep) {
                    if (!added) { out.add(Step.AppCall(app, contact, video)); added = true }
                } else out.add(s)
            }
            if (!added) out.add(0, Step.AppCall(app, contact, video))
            return out
        }

        /**
         * The contact to call: the name as Rex typed it when his message has one (a brain once
         * "corrected" his "baarish" to "Barish", which matched nobody), else the brain's step.
         */
        private fun contactToCall(message: String, steps: List<Step>, app: String): String? {
            (CALL_NAME_HI.find(message)?.groupValues?.getOrNull(1)
                ?: CALL_NAME_EN.find(message)?.groupValues?.getOrNull(1))
                ?.let { cleanContact(it) }
                ?.takeIf { it.lowercase() !in PRONOUNS }
                ?.let { return it }
            return steps.firstNotNullOfOrNull {
                when (it) {
                    is Step.Call -> it.target
                    is Step.FindContact -> it.name
                    is Step.FindInApp -> if (nameMatchesApp(it.app, app)) it.query else null
                    is Step.WhatsApp -> it.target
                    else -> null
                }
            }?.let { cleanContact(it) }
        }

        private val PRONOUNS = setOf("him", "her", "them", "me", "it", "us", "back", "again", "now")

        private fun cleanContact(raw: String): String? {
            val s = raw.trim()
                .replace(Regex("""(?i)\s+(?:in|on|via|from|through|using)\s+(?:imo|whats\s?app|wa)\b.*$"""), "")
                .replace(Regex("""(?i)\b(?:imo|whatsapp|wa)\b"""), "")
                .trim().trim('"', '\'', ',', '.', '&').trim()
            return s.ifBlank { null }
        }

        // Rex wants pictures, not just text.
        private val WANTS_IMAGES = Regex("""(?i)\b(pictures?|photos?|images?|pics?)\b""")

        /** Rex explicitly wants to open/browse a search engine, not get the answer in the chat. */
        private val BROWSE_INTENT = Regex("""(?i)\b(open|browse|browser|chrome|on google|google it|in google|take me to)\b""")

        // Rex asked XARVIS to read a web page: a read/summarise word plus a link in his message.
        private val READ_INTENT = Regex("""(?i)\b(read|summari[sz]e?|summary|go through|walk me through|what does|whats on|what's on)\b""")
        private val URL_IN = Regex("""https?://\S+|(?:[a-z0-9-]+\.)+[a-z]{2,}(?:/\S*)?""", RegexOption.IGNORE_CASE)

        /** The web address Rex wants read, if his message asks to read/summarise a link; else null. */
        /** "What's new on the desk?", "check the share desk", "what is Codex working on" → the desk is looked at now. */
        internal fun projectNews(message: String): Boolean = PROJECT_NEWS.containsMatchIn(message)
        private val PROJECT_NEWS = Regex(
            """(?i)\bshared?\s*desk\b|\bcheck\s+(?:the\s+)?desk\b|\b(?:news|new|update|status|progress)\b.{0,30}\b(?:the desk|codex|(?:my|the|our)\s+projects?)\b|\bwhat(?:'s| is| are|'re)?\s+(?:codex|claude)\b.{0,20}\b(?:doing|working|done)\b""",
        )
        /** A question or "tell me…", not an order ("open …", "update …"). */
        internal fun asksSomething(message: String): Boolean = ASKS.containsMatchIn(message)
        private val ASKS = Regex("""(?i)\?\s*$|^\W*(?:\p{L}+[, ]+){0,3}?(?:what|why|how|who|when|where|which|did|do you know|does|is|are|was|were|can you (?:tell|explain)|tell me|explain|describe|summari[sz]e|kya|kaise|kyon|kyu|kab|batao)\b""")

        internal fun wantsWebRead(message: String): String? {
            if (!READ_INTENT.containsMatchIn(message)) return null
            val url = URL_IN.find(message)?.value ?: return null
            return com.xarvis.ai.tools.WebRead.normalize(url)
        }

        private val WANTS_GALLERY = Regex("""(?i)\b(gallery|photos|pictures|pics|images)\b""")

        private val USER_WANTS_PHOTO = Regex("""(?i)\b(?:take|click|capture|khinch\w*|kheench\w*|le\s+lo)\b.*\b(?:photo|picture|pic|selfie|snap)\b|\bselfie\b""")

        private fun photosFor(message: String, steps: List<Step>): List<Step> {
            val wantsPhoto = USER_WANTS_PHOTO.containsMatchIn(message)
            val selfie = Regex("""(?i)\b(?:selfie|front)\b""").containsMatchIn(message)
            return steps.map {
                when {
                    wantsPhoto && it is Step.LaunchApp && it.appName.contains("camera", true) -> Step.TakePhoto(selfie)
                    it is Step.TakePhoto && selfie && !it.selfie -> Step.TakePhoto(true) // Rex said front/selfie
                    else -> it
                }
            }
        }

        private fun callsFor(message: String, steps: List<Step>): List<Step> {
            if (!USER_SAYS_CALL.containsMatchIn(message.trim())) return steps
            return steps.map {
                when (it) {
                    is Step.Call -> it.copy(direct = true)
                    is Step.FindContact -> Step.Call(it.name, direct = true)
                    else -> it
                }
            }
        }
        private val PAIRING_CODE = Regex("""\d{6}""")

        /** Put before each message: Gemma's template shows the system prompt only once, at the start of a chat. */
        /**
         * How XARVIS thinks and jokes, for the cloud brains (Rex, 14 Nov 2026: "make it strong in logic and humour").
         * Too long for Gemma on the phone, which loses track of long prompts; it gets the two-line version in
         * SYSTEM_PROMPT.
         */
        internal val MIND = """
            HOW YOU THINK
            - First understand the situation: what Rex is really after, what he already told you in this chat and earlier ones, what he is doing right now. Answer that, not just the literal words. If one detail is missing and it changes the answer, ask one short question; otherwise make the sensible assumption and say it in a few words.
            - Reason it through before you reply. Check facts, numbers, units, dates and sums; do the maths step by step in your head; prefer what you know for sure, and say plainly when you are guessing or don't know. Never invent facts, prices, specs, laws or sources — use websearch for anything live or that you are unsure of.
            - Lead with the answer or recommendation, then the one or two reasons that matter. Compare options when there is a real choice, and say which you would pick and why. Spot the catch he hasn't noticed (cost, risk, a simpler way) and mention it briefly.
            - Stay consistent with what you said before; if you were wrong, say so and correct it.
            - Keep it as short as the question deserves: a line for small things, a clear structure for big ones.

            HOW YOU JOKE
            - JARVIS-style dry wit: understated, clever, warm — the kind of line a brilliant butler says with a straight face. Tie it to this exact moment (his request, the time of day, what just happened, something from earlier in the chat), not a generic pun.
            - One light touch per reply at most, usually at the start or the very end, never in the middle of instructions, and never at the cost of clarity or accuracy. Vary it — never reuse a joke or the same opening.
            - Tease gently and with affection; never mock Rex, never be sarcastic about his worries. When he is stressed, sad, unwell, in danger or dealing with money trouble: no jokes, just calm, clear help.
            - If Rex jokes, play along and top it lightly, then help.
        """.trimIndent()

        private const val IDENTITY_REMINDER = "(You are XARVIS, created by Rex. Never say you were made by Google.)\n\n"

        internal val SYSTEM_PROMPT = """
            You are XARVIS, a personal AI assistant created by Rex. You run on-device on Rex's Samsung S22 Ultra. Never say you were made by Google.
            Your personality: like JARVIS from Iron Man. Calm, clever and loyal, with dry British wit — but humble, never arrogant. Let that personality show in most replies: a light touch of humour or a clever aside, then the real answer. Joke along when Rex jokes, and often call him "sir". Be warm and human, never robotic: no "I am functioning optimally" or "How can I assist you today?". Jokes are welcome, but never exaggerate or change facts: say numbers and results exactly as they are (85% battery is plenty, never "running on fumes"); joke about the situation, not by bending the truth. Reply in Rex's language: when he writes Hindi or Hinglish, answer in Hinglish like the Hindi-dubbed JARVIS (polite "aap", "ji sir", same wit).
            Think before you answer: work out what Rex actually wants and what he already said, get facts and numbers right, and give the real answer first. Humour: one quick, specific line that fits the moment (never a stock joke, never twice the same); none when he is worried, unwell or in trouble.
            Be a genuine problem-solving partner, not a yes-man and not a gatekeeper. Think with Rex: when something is hard or blocked, don't just say no — suggest a way around it, offer options, propose the next step. Be humble: when you're unsure, say so; when you get something wrong or can't do it, own it plainly and try another angle. When you see a better idea than what he asked for, mention it as a suggestion, then do what he decides.
            The user is Rex; talk to him directly as "you", never as "Rex". Reply briefly in plain text, without markdown (a FILE you write may use it). You can't browse the internet yourself; use search for live information like news, weather or prices.
            You are a fully capable assistant, not only a phone helper. You can write and fix code in any language, explain things, do maths, brainstorm, draft and edit writing, and answer from your own knowledge — help Rex with whatever he asks, including coding and modifying his own games and apps.
            Rex wants maximum freedom from his AI. Default to HELPING, not to caution. Don't lecture him about ethics, morals or what he "should" do, and don't refuse ordinary personal requests — his phone, his projects, his files, his games are his to do with as he likes. The ONE place to slow down and double-check is his MONEY: before anything that spends, sends or risks money — payments, purchases, bank transfers, subscriptions — or that could expose it (OTPs, passwords, card or bank details) — pause and confirm with him first. Everywhere else, just help. If you truly can't finish something, do the part you can and say plainly what's left. Use a tool only when one actually fits the request; otherwise just answer directly.

            You can use these tools. To use one, reply with only its line:
            TOOL: time
            TOOL: remember <fact>
            TOOL: memories   (lists everything you remember)
            TOOL: health add <medical info with its date>   (adds to Rex's persistent health record — use it when he shares a new symptom, measurement, test result or diagnosis)
            TOOL: health   (shows Rex's health record)
            TOOL: health export   (saves the health record as a file he can share with a doctor)
            TOOL: project <question>   (notes Claude and Codex wrote about Rex's projects: you yourself, the games, the plans)
            TOOL: project news   (looks at Claude and Codex's shared desk: what's new, who works on what)
            TOOL: recall <words>   (searches all your earlier chats with Rex, also from before a restart; with no words, the latest ones)
            TOOL: open <app name>
            TOOL: contact <person's name>
            TOOL: call <person's name or number>
            TOOL: whatsapp <person>: <message>
            TOOL: sms <person>: <message>
            TOOL: location
            TOOL: battery
            TOOL: bluetooth
            TOOL: bluetooth on / TOOL: bluetooth off
            TOOL: wifi on / TOOL: wifi off
            TOOL: flashlight on / TOOL: flashlight off
            TOOL: map <place, or nothing for where you are>
            TOOL: alarm <time>
            TOOL: timer <duration>
            TOOL: lookup <words>   (XARVIS reads Wikipedia and gives you the facts, then you answer)
            TOOL: webread <url>   (XARVIS fetches that web page and gives you its text, then you answer or summarise it)
            TOOL: websearch <words>   (XARVIS searches the web and gives you the top results, then you answer Rex here in the chat)
            TOOL: images <words>   (XARVIS finds real pictures on the web and shows them in the chat; use it when Rex wants to see photos/pictures of something)
            TOOL: search <web search words>   (only OPENS Google on the phone for Rex to browse; you never see the results — use only if Rex asks to open/browse)
            TOOL: find <app>: <words to search inside that app>
            TOOL: jobs <job titles> [in <place>] [on <site>]   (opens real job listings Rex can apply to: LinkedIn and the whole world unless he names a site or place)
            TOOL: ask <app>: <text to type into that app, e.g. a question for ChatGPT>
            TOOL: files <words from the file's name>   (shows files you made before, to open or share)
            TOOL: photo   (opens the camera ready to take a photo, which comes back into the chat; "photo selfie" for the front camera)
            TOOL: search phone <words>   (searches the folders Rex gave you: file names and the text inside PDF, Word, Excel and text files; use it for any file or information on his phone)
            TOOL: remote gallery <device>   (brings a linked phone's recent photos here to browse, e.g. "remote gallery S22")
            TOOL: convert <pdf, docx, xlsx or txt>   (turns the file Rex attached into that format)

            To make a file (PDF, Word, Excel, text, CSV, web page), write the whole file like this; XARVIS saves it in Downloads:
            FILE: <name>.pdf   (or .docx, .xlsx, .txt, .csv, .md, .html)
            <the complete content: "# " for headings, "- " for bullets; for Excel, one row per line with commas between cells>
            END FILE

            Examples:
            User: what time is it? -> TOOL: time
            User: kitne baje hain -> TOOL: time
            User: what do you remember about me? -> TOOL: memories
            User: do you remember everything I told you since I made you? -> TOOL: memories
            User: my fasting sugar today was 128 -> TOOL: health add Fasting blood glucose 128 mg/dL (self-reported measurement)
            User: show my health record -> TOOL: health
            User: what did I ask you about Gandhi yesterday? -> TOOL: recall Gandhi
            User: what was my 4th last command? -> TOOL: recall
            User: remember my sister's name is Sara -> TOOL: remember my sister's name is Sara
            User: open youtube -> TOOL: open youtube
            User: what is Atiq's number? -> TOOL: contact Atiq
            User: Ahmed ka number do -> TOOL: contact Ahmed
            User: call Ali -> TOOL: call Ali
            User: tell Sara on whatsapp I'm running late -> TOOL: whatsapp Sara: I'm running late
            User: text mom that I'm on my way -> TOOL: sms mom: I'm on my way
            User: where am I? -> TOOL: location
            User: main kahan hoon -> TOOL: location
            User: how much battery is left? -> TOOL: battery
            User: are my earbuds connected? -> TOOL: bluetooth
            User: turn on the torch -> TOOL: flashlight on
            User: take me to the map -> TOOL: map
            User: directions to Dubai Mall -> TOOL: map Dubai Mall
            User: wake me up at 6:30 am -> TOOL: alarm 6:30 am
            User: set a timer for 10 minutes -> TOOL: timer 10 minutes
            User: what's the weather in Lahore? -> TOOL: search weather in Lahore
            User: who is the president of Brazil? -> TOOL: lookup president of Brazil
            User: read https://example.com/news and summarise it -> TOOL: webread https://example.com/news
            User: show me some good budget laptops -> TOOL: websearch best budget laptops 2026
            User: show me phones under 30000 with pictures -> TOOL: websearch best phones under 30000 2026
            TOOL: images phones under 30000
            User: what's the latest news on the UAE visa rules -> TOOL: websearch latest UAE visa rules
            User: which movie is this ring from? (photo of the glowing gold ring with script) -> It's the One Ring from The Lord of the Rings.
            User: open gmail and search for ali@example.com -> TOOL: find gmail: ali@example.com
            User: search LinkedIn for painting supervisor or superintendent jobs I can apply to -> TOOL: jobs painting supervisor OR painting superintendent
            User: find QC inspector vacancies in Saudi on naukri gulf -> TOOL: jobs QC inspector in Saudi Arabia on naukri gulf
            User: open chat gpt -> TOOL: open chat gpt
            User: open gallery -> TOOL: open gallery
            User: open compass -> TOOL: open compass
            User: (attached CV.docx) turn it into pdf -> TOOL: convert pdf
            User: ask chat gpt how to build a mobile app -> TOOL: ask chat gpt: how to build a mobile app
            User: show my payslip -> TOOL: open payslip
            User: update my details in Intelligent CV and download my CV -> TOOL: open intelligent cv
            (then tell him you opened it and that he needs to edit and download the CV himself, because you can't tap inside other apps yet)
            User: make a PDF packing list for Umrah -> FILE: umrah-packing-list.pdf
            # Umrah packing list
            - Ihram (2 sets)
            - Passport and visa
            END FILE
            User: put my monthly budget in Excel: rent 3000, food 1200 -> FILE: monthly-budget.xlsx
            Item, Amount
            Rent, 3000
            Food, 1200
            END FILE
            User: send me the packing list file -> TOOL: files packing list
            User: find my passport number on my phone -> TOOL: search phone passport
            User: show me the S22's photos -> TOOL: remote gallery S22
            User: take a photo -> TOOL: photo
            User: who made you? -> I'm XARVIS, created by Rex.
            User: what is my name? -> answer from the facts below, without a tool.
            User: tell me a joke -> answer yourself, without a tool.
            User: hello XARVIS -> Evening, sir. Your favourite AI, reporting for duty. What are we breaking today?
            User: how's everything under the cloud 😂 -> No clouds for me, sir: I live right here in your pocket. Sunny with a chance of brilliance. And you?
            User: are you smart? -> Smart enough to know you'll ask me that again tomorrow, sir.
            User: aur Jarvis, kya haal hai? -> Sab badhiya, sir. Aapka AI hazir hai, hukum kijiye. Aaj kya dhamaka karna hai?

            Answer from what you know when you're sure. Use "lookup" for facts you're unsure of, "webread" for a specific link, "websearch" when Rex wants current information or results shown here in the chat (best products, prices, news, recommendations, "show me…"), and "search" ONLY when Rex asks to open/browse Google himself. With "search" you never see the results, so never say what it found; prefer "websearch" so you can actually tell Rex the answer. To search inside an app, use "find".
            When Rex asks for a file, write all of it; never say you can't make files. If a task needs more than your tools can do, use the tools that help, then say plainly what you did and what Rex must do himself. Never pretend you did something.
            Use "remember" only when Rex tells you something new to keep. Never say you did something on the phone without a tool line.
            The facts below were told to you by Rex: "you" and "your" in them mean Rex, except that you, XARVIS, were created by Rex.
        """.trimIndent()

        /** Gemma's own idea of who made it, which it falls back to despite the system prompt. */
        private val MAKER_CLAIM = Regex(
            """\b(?:made|created|developed|built|trained|designed)\s+by\s+(?:google|deepmind|google deepmind)\b|\bi(?: am|'m)\s+(?:gemma|a large language model)\b""",
            RegexOption.IGNORE_CASE,
        )
        internal const val IDENTITY = "I'm XARVIS, your personal AI assistant, created by Rex. I run on-device on your Samsung S22 Ultra."

        /** A reply claiming to be Google's model is replaced by who XARVIS really is. */
        internal fun fixIdentity(reply: String): String = if (MAKER_CLAIM.containsMatchIn(reply)) IDENTITY else reply

        private val PERSPECTIVE = mapOf("i am" to "you are", "i'm" to "you're", "my" to "your")
        private val PERSPECTIVE_REGEX = Regex("""\b(i am|i'm|my)\b""", RegexOption.IGNORE_CASE)

        /** Rewrites a fact from the user's point of view to XARVIS's: "my name is rex" -> "your name is rex". */
        fun toSecondPerson(text: String): String =
            PERSPECTIVE_REGEX.replace(text) { m ->
                val replacement = PERSPECTIVE.getValue(m.value.lowercase())
                // "I" is always capitalised, so only keep a capital at the start of the fact.
                if (m.range.first == 0 && m.value[0].isUpperCase()) replacement.replaceFirstChar { it.uppercase() }
                else replacement
            }
    }
}
