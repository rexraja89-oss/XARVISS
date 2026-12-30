package com.xarvis.ai.workflow

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.app.SearchManager
import android.content.ClipData
import android.content.ClipboardManager
import com.xarvis.ai.device.AppNames
import com.xarvis.ai.device.DeviceCapabilityManager
import com.xarvis.ai.device.InstalledApp
import com.xarvis.ai.files.FileBlock
import com.xarvis.ai.files.FileStore
import com.xarvis.ai.files.SavedFile
import com.xarvis.ai.hands.ExternalHands
import com.xarvis.ai.hands.HandsBridge
import com.xarvis.ai.hands.ScreenHost
import com.xarvis.ai.memory.MemorySync
import com.xarvis.ai.net.DeviceLink
import com.xarvis.ai.net.Peer
import com.xarvis.ai.policy.Answer
import com.xarvis.ai.policy.Category
import com.xarvis.ai.policy.Decision
import com.xarvis.ai.policy.Level
import com.xarvis.ai.policy.PolicyLayer
import com.xarvis.ai.policy.PolicyRules
import com.xarvis.ai.tools.BatteryTool
import com.xarvis.ai.tools.BluetoothTool
import com.xarvis.ai.tools.ContactFinder
import com.xarvis.ai.tools.LocationTool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

sealed interface Step {
    // Gemma's tools
    data class Respond(val text: String) : Step
    data object ReportTime : Step
    data class Remember(val fact: String) : Step
    data class LaunchApp(val appName: String) : Step
    data class FindContact(val name: String) : Step
    data object Location : Step
    data object Battery : Step
    /** The battery of a linked phone ("what's the S22's battery?" asked on the benco). */
    data class DeviceBattery(val device: String) : Step
    data object BluetoothStatus : Step
    data class Bluetooth(val on: Boolean) : Step
    data class Wifi(val on: Boolean) : Step
    /** [direct] places the call at once (Rex typed "call ..."); otherwise the dialer opens. */
    data class Call(val target: String, val direct: Boolean = false) : Step
    /** Place a call to [contact] inside [app] (e.g. imo) using the XARVIS Hands helper app. */
    data class AppCall(val app: String, val contact: String, val video: Boolean = false) : Step
    /** Open XARVIS Eyes (the camera that asks Gemma what it sees): built in on the S22, else the separate app. */
    data object OpenEyes : Step
    /** "Who is this?" / "who am I?": open Eyes and recognise the face ([front]: the selfie camera). */
    data class WhoIsThis(val front: Boolean = false) : Step
    /** Guard mode: "guard my phone" arms the intruder alarm ([on]); "guard mode off" needs Rex's fingerprint. */
    data class Guard(val on: Boolean) : Step
    /** The other phone's alarm, from here: "stop" (after this phone's lock), "panic" (sound it now), "say" [text] out loud there. */
    data class GuardRemote(val action: String, val text: String? = null) : Step
    /** Job Hunter (Rex's own worldwide job search): hunt, show the drafts, send approved ones, trust lists, replies. */
    data class JobHunt(val country: String?, val full: Boolean) : Step
    data object JobDrafts : Step
    data class JobSend(val count: Int?) : Step
    data object JobStopSending : Step
    data class JobTrust(val name: String, val trust: Boolean?) : Step
    data object JobInfo : Step
    data object JobReplies : Step
    data class JobLinkedIn(val country: String?) : Step
    /** "Control my S22": the linked phone's screen, live, to tap and swipe on (like TeamViewer). */
    data class RemoteScreen(val device: String? = null) : Step
    /** Dial an emergency service (police/ambulance/fire) directly and handsfree. [label] e.g. "the police". */
    data class EmergencyCall(val number: String, val label: String) : Step
    data class WhatsApp(val target: String, val text: String?) : Step
    data class Sms(val target: String, val text: String) : Step
    data class Flashlight(val on: Boolean) : Step
    data class Alarm(val hour: Int, val minute: Int, val label: String?) : Step
    data class Timer(val seconds: Int) : Step
    /** The music and video volume: up, down or to [percent]. */
    data class Volume(val how: How, val percent: Int = 0) : Step { enum class How { UP, DOWN, SET } }
    /** A media button, for whatever music app played last. */
    data class Music(val key: Key) : Step { enum class Key { PLAY, PAUSE, NEXT, PREVIOUS } }
    /** "home", "recents" or "notifications". */
    data class Show(val what: String) : Step
    /** A page of Android's Settings, by its name in EverydayCommands.PAGES. */
    data class SettingsPage(val name: String) : Step
    /** Free space on this phone. */
    data object Storage : Step
    data class Search(val query: String) : Step
    data class ShowMap(val place: String?) : Step
    /** Read Wikipedia about [query] and give the facts back to Gemma (handled by the agent). */
    data class Lookup(val query: String) : Step
    /** Fetch a web page ([url]) and give its readable text back to the brain (handled by the agent). */
    data class WebRead(val url: String) : Step
    /** Search the web for [query] and give the results back to the brain to answer in-app (handled by the agent). */
    data class WebSearch(val query: String) : Step
    /** Search the web for pictures of [query] and show them in the chat (handled by the agent). */
    data class WebImages(val query: String) : Step
    /** Search for [query] inside [app] ("find in Gmail: Adarsh"), rather than on the web. */
    data class FindInApp(val app: String, val query: String) : Step
    /** Give [text] to [app] as shared text, e.g. a question typed into ChatGPT, ready to send. */
    data class AskApp(val app: String, val text: String) : Step
    /** Save a file Gemma wrote (PDF, Word, Excel, text) to Downloads/XARVIS. */
    data class MakeFile(val block: FileBlock) : Step
    /** Open real job listings for [titles] on [site] (LinkedIn unless named), in [place] (worldwide unless named). */
    data class Jobs(val titles: String, val place: String? = null, val site: String? = null) : Step
    /** Search earlier chats for [query] and give them back to Gemma (handled by the agent). */
    data class Recall(val query: String) : Step
    /** What Claude's and Codex's notes say about Rex's projects (handled by the agent). */
    data class Project(val question: String) : Step
    /** Looks at the shared desk now: what's new and what's being worked on (handled by the agent). */
    data object ProjectNews : Step
    /** List everything XARVIS remembers. */
    data object ListMemories : Step
    /** Forget one remembered fact, by Rex's words or its number in the list. */
    data class ForgetFact(val words: String, val number: Int?) : Step
    /** Replace one remembered fact by [fact]. */
    data class CorrectFact(val words: String, val number: Int?, val fact: String) : Step

    // Health record: a persistent, growing medical history (Rex asked for ChatGPT-like health memory).
    /** Add [text] as a dated entry in Rex's health record. */
    data class HealthAdd(val text: String) : Step
    /** Show the whole health record. */
    data object HealthShow : Step
    /** Save the health record as a file to share (e.g. with a doctor). */
    data object HealthExport : Step
    /** Delete the whole health record. */
    data object HealthClear : Step
    /** Turn the file Rex attached into [format] (pdf, docx, xlsx, txt...); the agent fills it in. */
    data class ConvertFile(val format: String) : Step
    /** Open the camera ready to shoot ([selfie]: the front one); the photo comes back into the chat. */
    data class TakePhoto(val selfie: Boolean = false) : Step
    /** Browse a linked phone's recent photos ("show s22's photos"); handled by the agent over the link. */
    data class RemoteGallery(val device: String) : Step
    /** Search the folders Rex gave XARVIS (names and text inside files); handled by the agent. */
    data class SearchPhone(val query: String) : Step
    /** Show files XARVIS made earlier whose names match [query], to open or share again. */
    data class ShowFiles(val query: String) : Step

    // Proactive: spoken reminders XARVIS reads back at the chosen time.
    /** Set a spoken reminder at [atMillis]; [text] is what to say, [whenLabel] is for the confirmation. */
    data class Remind(val atMillis: Long, val text: String, val whenLabel: String) : Step
    /** List the reminders currently set. */
    data object ListReminders : Step
    /** Cancel reminders matching [query] (blank cancels all). */
    data class CancelReminders(val query: String) : Step

    // Linking phones (exact commands)
    data object ListDevices : Step
    data class PairWith(val target: String) : Step
    data class PairCode(val code: String) : Step
    data class Unlink(val device: String) : Step
}

/** [unseen]: it was asked for, but XARVIS couldn't check that it happened (and [message] says so). */
data class StepResult(val success: Boolean, val message: String, val files: List<SavedFile> = emptyList(), val unseen: Boolean = false)

/** Runs steps in order, stopping at the first failure. */
class WorkflowEngine(
    context: Context,
    private val device: DeviceCapabilityManager,
    private val link: DeviceLink,
    private val memorySync: MemorySync,
    private val contacts: ContactFinder,
    private val files: FileStore,
    private val policy: PolicyLayer,
) {
    /**
     * Shows Rex an "Ask me" card for an action and waits for his answer (set by XarvisCore).
     * Without a screen to ask on, the answer is no.
     */
    var confirm: suspend (Category, String) -> Answer = { _, _ -> Answer.NO_ANSWER }

    /** Opens the camera from the screen (set by XarvisCore; only the screen can get the photo back). */
    var takePhoto: (Boolean) -> Boolean = { false }

    /** "Working on it" lines for the chat while a slow step runs (set by the agent for each message). */
    var progress: (String) -> Unit = {}

    private val appContext = context.applicationContext
    // The XARVIS Hands helper app (separate app, Accessibility) that taps inside other apps for us.
    private val HANDS_PKG = "com.xarvis.hands"
    private val HANDS_ACTION = "com.xarvis.hands.action.CALL_IN_APP"
    private val phone = PhoneActions(appContext)
    private val everyday = EverydayActions(appContext)
    private val location = LocationTool(appContext)
    private val battery = BatteryTool(appContext)
    private val bluetoothInfo = BluetoothTool(appContext)

    /** Runs [work] with alarms, timers and calls only rehearsed ([PhoneActions.Rehearsal]). */
    suspend fun <T> rehearsing(r: PhoneActions.Rehearsal, work: suspend () -> T): T {
        phone.rehearsal = r
        try { return work() } finally { phone.rehearsal = null }
    }

    /** What XARVIS remembers, in the order "what do you remember" numbers it. */
    suspend fun facts(): List<String> = memorySync.facts()

    /** The activity log, newest first. */
    suspend fun activity(): List<com.xarvis.ai.policy.AuditRow> = policy.audit(null).first()

    suspend fun execute(steps: List<Step>): List<StepResult> = Landing.inOrder(steps, { it is Step.LaunchApp }) { guarded(it) }

    /**
     * Every action goes through Rex's permissions (PolicyLayer) and into the activity log.
     * Steps with no category (answers, readouts, pairing) run as before, unlogged.
     */
    private suspend fun guarded(step: Step): StepResult = guarded(step) { run(step) }

    /**
     * For work the agent does itself (searching Rex's folders): the same permission check and
     * activity log as any other step, around [work].
     */
    suspend fun guarded(step: Step, work: suspend () -> StepResult): StepResult {
        // A rehearsal does nothing, so it asks nothing and isn't in the activity log either.
        if (phone.rehearsal != null && (step is Step.Alarm || step is Step.Timer || step is Step.Call)) return work()
        val category = PolicyRules.categoryOf(step) ?: return work()
        val action = PolicyRules.describe(step)
        val target = PolicyRules.targetOf(step)
        val level = policy.level(category)
        val used: String = when (PolicyRules.decide(level)) {
            Decision.ALLOW -> "ALLOW"
            Decision.BLOCK -> {
                policy.log(target, action, category, level.name, "blocked")
                return StepResult(false, "I didn't: \"${category.title}\" is set to ${level.label} in ☰ → Permissions.")
            }
            Decision.ASK -> when (confirm(category, action)) {
                Answer.ONCE -> "ASK → allowed once"
                Answer.ALWAYS -> {
                    policy.setLevel(category, Level.ALLOW)
                    "ASK → always allowed"
                }
                Answer.NO -> {
                    policy.log(target, action, category, "ASK", "declined")
                    return StepResult(false, "Okay, I won't.")
                }
                Answer.NO_ANSWER -> {
                    policy.log(target, action, category, "ASK", "no answer")
                    return StepResult(
                        false,
                        "I need your OK on the screen for that (${action.lowercase()}). Open XARVIS and ask again, " +
                            "or set \"${category.title}\" to Allow in ☰ → Permissions.",
                    )
                }
            }
        }
        val result = try {
            currentCoroutineContext().ensureActive() // STOP pressed while the question was open: don't start
            work()
        } catch (e: kotlinx.coroutines.CancellationException) {
            policy.log(target, action, category, used, "stopped")
            throw e
        } catch (e: Exception) {
            StepResult(false, "That didn't work: ${e.message ?: e.javaClass.simpleName}")
        }
        policy.log(target, action, category, used, if (!result.success) "failed" else if (result.unseen) "not checked" else "done", result.message.takeIf { !result.success })
        return result
    }

    /** The one remembered fact Rex means, or a plain answer: none like that, or which of these. */
    private suspend fun oneFact(words: String, number: Int?, again: String, then: suspend (String) -> StepResult): StepResult {
        val facts = memorySync.facts()
        if (number != null) {
            val fact = facts.getOrNull(number - 1)
                ?: return StepResult(false, "There's no number $number: I remember ${facts.size} things. Say \"what do you remember\" to see them.")
            return then(fact)
        }
        val found = com.xarvis.ai.memory.FactBook.find(facts, words)
        return when (found.size) {
            0 -> StepResult(false, "I have nothing saved like \"$words\", so I changed nothing.")
            1 -> then(facts[found[0]])
            else -> StepResult(false, "Which one? I changed nothing yet:\n" + found.joinToString("\n") { "${it + 1}. ${facts[it]}" } + "\nSay \"$again ${found[0] + 1}\"" + if (again.startsWith("correct")) " to …" else ".")
        }
    }

    private suspend fun run(step: Step): StepResult = when (step) {
        is Step.Respond -> StepResult(true, step.text)

        Step.ReportTime -> StepResult(true, DateFormat.getDateTimeInstance(DateFormat.FULL, DateFormat.SHORT).format(Date()))

        is Step.Remember ->
            if (memorySync.remember(step.fact)) StepResult(true, "Got it. I'll remember: ${step.fact}")
            else StepResult(true, "I already know that: ${step.fact}")

        is Step.LaunchApp -> {
            val app = device.findApp(step.appName)
            val intent = app?.let { device.launchIntent(it) }
            val web = AppNames.webApp(step.appName)
            if (app == null && web != null) {
                checked(step.appName, emptyList()) { openUrl(web, null, "${step.appName} (${Uri.parse(web).host}) is open.") }
            } else if (app == null || intent == null) {
                val similar = AppNames.similar(step.appName, device.launchableApps())
                StepResult(
                    false,
                    "I couldn't find an app called \"${step.appName}\" on this phone." +
                        if (similar.isNotEmpty()) " Did you mean: ${similar.joinToString()}?" else " Is it installed?",
                )
            } else {
                launch(app, intent)
            }
        }

        is Step.FindContact -> findContact(step.name)
        is Step.FindInApp -> device.findApp(step.app).let { app ->
            checked(app?.label ?: step.app, listOfNotNull(app?.packageName)) { findInApp(step.app, step.query) }
        }
        is Step.AskApp -> device.findApp(step.app).let { app ->
            checked(app?.label ?: step.app, listOfNotNull(app?.packageName)) { askApp(step.app, step.text) }
        }
        is Step.Lookup -> StepResult(true, "") // done by the agent before the reply is shown
        is Step.WebRead -> StepResult(true, "") // done by the agent before the reply is shown
        is Step.WebSearch -> StepResult(true, "") // done by the agent before the reply is shown
        is Step.WebImages -> StepResult(true, "") // done by the agent before the reply is shown
        is Step.Project, Step.ProjectNews -> StepResult(true, "") // done by the agent before the reply is shown
        is Step.Recall -> StepResult(true, "") // done by the agent before the reply is shown
        is Step.SearchPhone -> StepResult(true, "") // done by the agent before the reply is shown
        is Step.RemoteGallery -> StepResult(true, "") // done by the agent before the reply is shown
        is Step.TakePhoto -> {
            // XARVIS's own camera (built-in Eyes, S22): it counts down and shoots by itself — Rex asked
            // for XARVIS to press the shutter, not just open the camera app.
            val eyes = Intent().setClassName(appContext, EYES_SCREEN)
                .putExtra("snap", true).putExtra("front", step.selfie)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            when {
                hasScreen(appContext, EYES_SCREEN) -> {
                    appContext.startActivity(eyes)
                    StepResult(true, backgroundNote("XARVIS Eyes", eyes)
                        ?: "Smile, sir — taking it in 3 seconds${if (step.selfie) " with the front camera" else ""}. It goes into your Gallery (Pictures/XARVIS).")
                }
                // The benco has no camera: the linked S22's Eyes takes it and sends it back to this screen.
                !hasCamera() -> remoteSnap(step.selfie)
                takePhoto(step.selfie) ->
                    StepResult(true, "Camera ready${if (step.selfie) " (front)" else ""}: tap the shutter, then ✓. The photo comes back here and into your Gallery (Pictures/XARVIS).")
                else -> StepResult(false, "Open XARVIS on screen first, then ask me to take the photo.")
            }
        }
        is Step.Jobs -> {
            val site = JobSites.pick(step.site)
            val app = device.findApp(site.appName)
            checked(site.label, emptyList()) { openUrl(
                JobSites.url(site, step.titles, step.place), app?.packageName,
                "Opening ${site.label} jobs for \"${step.titles}\" ${step.place?.let { "in $it" } ?: "worldwide"}. " +
                    "Tap a job to see it, and Apply (or Easy Apply) to apply; I can't press it for you yet.",
            ) }
        }
        is Step.ForgetFact -> oneFact(step.words, step.number, "forget number") { old ->
            if (memorySync.forget(old)) StepResult(true, "Forgotten: $old" + (if (link.pairedPeers().isEmpty()) "." else ". Your linked phone forgets it too the next time the two compare memories."))
            else StepResult(false, "I couldn't delete that, so I still remember: $old")
        }
        is Step.CorrectFact -> oneFact(step.words, step.number, "correct memory") { old ->
            if (memorySync.correct(old, step.fact)) StepResult(true, "Corrected. I now remember: ${step.fact} (before: $old)")
            else StepResult(false, "I couldn't correct that. Please look in ☰ → 🧠 Brain → What I remember.")
        }
        Step.ListMemories -> {
            val facts = memorySync.facts()
            if (facts.isEmpty()) StepResult(true, "I don't remember anything yet. Tell me something to keep, e.g. \"remember my car is white\".")
            else StepResult(
                true,
                "I remember ${facts.size} things you told me (shared with your linked phone):\n" +
                    facts.mapIndexed { i, f -> "${i + 1}. $f" }.joinToString("\n") +
                    "\n\nTo change one: \"forget number 3\" or \"correct memory 3 to …\", or ☰ → 🧠 Brain → What I remember." +
                    "\n\nI also remember our conversations, even after XARVIS restarts: ask me about anything we talked about.",
            )
        }
        is Step.HealthAdd -> {
            memorySync.addHealth(step.text.trim())
            StepResult(true, "✓ Added to your health record (saved on your phone).")
        }
        Step.HealthShow -> {
            val record = healthText(memorySync.healthEntries())
            if (record.isBlank()) StepResult(true, "Your health record is empty. Add to it with \"add to my health record: …\".")
            else StepResult(true, "Your health record:\n\n$record")
        }
        Step.HealthExport -> {
            val record = healthText(memorySync.healthEntries())
            if (record.isBlank()) StepResult(false, "Your health record is empty, so there's nothing to export yet.")
            else try {
                val saved = files.save(com.xarvis.ai.files.FileBlock("My Health Record.pdf", "My Health Record\n\n$record"))
                StepResult(true, "I saved your health record as ${saved.name} (Downloads › XARVIS). Tap OPEN or SHARE.", listOf(saved))
            } catch (e: Exception) {
                StepResult(false, "I couldn't export it: ${e.message ?: e.javaClass.simpleName}")
            }
        }
        Step.HealthClear -> {
            memorySync.clearHealth()
            StepResult(true, "Your health record has been deleted.")
        }
        is Step.ConvertFile -> StepResult(false, "Attach the file first: tap + and choose File, then ask me to convert it.")
        is Step.MakeFile -> try {
            val saved = files.save(step.block)
            StepResult(true, "I made ${saved.name} (saved in Downloads › XARVIS). Tap OPEN or SHARE below.", listOf(saved))
        } catch (e: Exception) {
            StepResult(false, "I couldn't save ${step.block.name}: ${e.message ?: e.javaClass.simpleName}")
        }
        is Step.ShowFiles -> {
            val found = files.find(step.query)
            when {
                found.isNotEmpty() -> StepResult(true, "Here ${if (found.size == 1) "it is" else "they are"}. Tap OPEN or SHARE.", found)
                step.query.isBlank() -> StepResult(false, "I haven't made any files yet. Ask me, e.g. \"make a PDF of my shopping list\".")
                else -> StepResult(
                    false,
                    "None of the files I made matches \"${step.query}\". For other files on your phone, say " +
                        "\"search my phone for ${step.query}\" (after giving me folders in ☰ → Search folders).",
                )
            }
        }
        Step.Location -> StepResult(true, location.read())
        Step.Battery -> StepResult(true, battery.read())
        is Step.DeviceBattery ->
            if (DeviceLink.sameDevice(step.device, link.deviceName)) StepResult(true, battery.read())
            else withPeer(step.device) { StepResult(true, "${it.name}: " + link.remoteBattery(it)) }
        Step.BluetoothStatus -> StepResult(true, bluetoothInfo.read())
        is Step.Bluetooth -> phone.bluetooth(step.on)
        is Step.Wifi -> phone.wifi(step.on)
        is Step.Call -> phone.call(step.target, step.direct)
        is Step.AppCall -> appCall(step)
        Step.OpenEyes -> openEyes()
        is Step.WhoIsThis -> {
            val eyes = Intent().setClassName(appContext, EYES_SCREEN)
                .putExtra("who", true).putExtra("front", step.front).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (hasScreen(appContext, EYES_SCREEN)) {
                appContext.startActivity(eyes)
                StepResult(true, backgroundNote("XARVIS Eyes", eyes)
                    ?: if (step.front) "Let me have a look at you, sir — face the screen." else "Let me have a look, sir — point the camera at their face.")
            } else {
                StepResult(false, "This phone has no camera, sir. Attach a photo (tap +) and ask \"who is this?\" — the S22 will recognise the faces in it.")
            }
        }
        is Step.Guard -> when {
            !com.xarvis.ai.guard.GuardMode.available(appContext) -> StepResult(false, "Guard mode needs the S22's camera, sir — ask me there.")
            step.on -> StepResult(true, com.xarvis.ai.guard.GuardMode.arm(appContext))
            com.xarvis.ai.guard.GuardMode.state == com.xarvis.ai.guard.GuardMode.State.OFF -> StepResult(true, "Guard mode is already off, sir.")
            else -> {
                com.xarvis.ai.guard.GuardMode.launch(appContext, "disarm")
                StepResult(true, "Touch the fingerprint sensor, sir, to turn guard mode off.")
            }
        }
        is Step.GuardRemote -> if (step.action == "say") {
            val peer = link.reachable().firstOrNull()?.first
            if (peer == null) {
                StepResult(false, "I can't reach your other phone, sir. Make sure XARVIS is running on it and ☰ → 🌐 Always connected says Connected on both phones.")
            } else {
                runCatching { link.remoteGuard(peer, "say", org.json.JSONObject().put("text", step.text.orEmpty())).optString("text", "Said it.") }
                    .fold({ StepResult(true, "🗣 $it") }, { StepResult(false, "I couldn't say it on ${peer.name}: ${it.message}") })
            }
        } else {
            val open = Intent().setClassName(appContext, "com.xarvis.ai.GuardRemoteActivity")
                .putExtra("action", step.action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(open)
            StepResult(
                true,
                backgroundNote("the Guard remote", open)
                    ?: if (step.action == "stop") "Unlock this phone to confirm it's you, sir — then I'll stop the alarm." else "Confirm on the screen, sir.",
            )
        }
        is Step.JobHunt -> StepResult(true, com.xarvis.ai.jobs.JobHunter.startHunt(appContext, step.country, step.full))
        Step.JobDrafts -> {
            val open = Intent().setClassName(appContext, "com.xarvis.ai.JobHunterActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(open)
            StepResult(true, backgroundNote("the Job Hunter", open) ?: "Here are your job drafts, sir. Tick ✓ the ones to send, then tell me how many.")
        }
        is Step.JobSend -> StepResult(true, com.xarvis.ai.jobs.JobHunter.startSend(appContext, step.count))
        Step.JobStopSending -> {
            val was = com.xarvis.ai.jobs.JobHunter.sending()
            com.xarvis.ai.jobs.JobHunter.stopSending()
            StepResult(true, if (was) "Stopped sending, sir. The rest stay approved for later." else "Nothing is being sent right now, sir.")
        }
        is Step.JobTrust -> {
            com.xarvis.ai.jobs.JobStore(appContext).setTrust(step.name, step.trust)
            com.xarvis.ai.jobs.JobHunter.retrust(appContext)
            StepResult(
                true,
                when (step.trust) {
                    true -> "\"${step.name}\" is on your trusted list, sir: its jobs show as ✅ authentic."
                    false -> "\"${step.name}\" is blocked, sir: its jobs show as 🚫 and are never emailed."
                    null -> "\"${step.name}\" is off both lists, sir."
                },
            )
        }
        Step.JobInfo -> StepResult(true, com.xarvis.ai.jobs.JobHunter.status(appContext))
        Step.JobReplies -> {
            val lines = runCatching { com.xarvis.ai.jobs.JobHunter.checkReplies(appContext, force = true) }.getOrElse { listOf("I couldn't check Gmail: ${it.message}") }
            StepResult(true, lines.joinToString("\n\n").ifBlank { "No new replies to your applications yet, sir." })
        }
        is Step.JobLinkedIn -> StepResult(
            true,
            "Browsing the LinkedIn app myself (slow, human-paced, read-only) comes in the next update, sir. " +
                "Your LinkedIn job-alert emails are already read in every hunt — say \"hunt jobs\"" +
                (step.country?.let { " or \"hunt jobs in $it\"" } ?: "") + ".",
        )
        is Step.RemoteScreen -> {
            val view = Intent().setClassName(appContext, "com.xarvis.ai.RemoteScreenActivity")
                .putExtra("device", step.device).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(view)
            StepResult(true, backgroundNote("remote control", view)
                ?: "Connecting to ${step.device ?: "your linked phone"}'s screen, sir. Touch to tap, drag to swipe; ✖ End when you're done.")
        }
        is Step.EmergencyCall -> phone.callNumber(step.number, step.label, handsfree = true)
            .let { it.copy(message = "Stay calm, sir. ${it.message}") }
        is Step.ShowMap -> checked("the map", emptyList()) { try {
            val uri = step.place?.let { "geo:0,0?q=${Uri.encode(it)}" } ?: "geo:0,0"
            appContext.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            StepResult(true, step.place?.let { "Opening the map for $it." } ?: "Opening the map.")
        } catch (e: ActivityNotFoundException) {
            StepResult(false, "There's no maps app on this phone.")
        } }
        is Step.WhatsApp -> checked("WhatsApp", PhoneActions.WHATSAPP_PACKAGES) { phone.whatsApp(step.target, step.text) }
        is Step.Sms -> phone.sms(step.target, step.text)
        is Step.Flashlight -> phone.flashlight(step.on)
        is Step.Alarm -> phone.alarm(step.hour, step.minute, step.label)
        is Step.Timer -> phone.timer(step.seconds)
        is Step.Volume -> everyday.volume(step)
        is Step.Music -> everyday.music(step.key)
        is Step.Show -> everyday.show(step.what, hands())
        is Step.SettingsPage -> checked("the ${step.name} page", listOf("com.android.settings", "com.samsung.android.lool", "com.samsung.android.app.telephonyui")) { everyday.open(everyday.settingsIntent(step.name), "${step.name} settings are open.") }
        Step.Storage -> everyday.storage()
        is Step.Search -> checked("the browser", emptyList()) { try {
            appContext.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=${Uri.encode(step.query)}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            StepResult(true, "Searching for \"${step.query}\".")
        } catch (e: ActivityNotFoundException) {
            StepResult(false, "There's no web browser on this phone.")
        } }

        Step.ListDevices -> StepResult(true, link.describeDevices())
        is Step.Remind -> {
            com.xarvis.ai.remind.Reminders.add(appContext, step.atMillis, step.text)
            StepResult(true, "Done, sir — I'll remind you ${step.whenLabel}: ${step.text}.")
        }
        Step.ListReminders -> {
            val list = com.xarvis.ai.remind.Reminders.all(appContext)
            if (list.isEmpty()) StepResult(true, "You have no reminders set, sir.")
            else StepResult(true, "Your reminders:\n" + list.joinToString("\n") { "• ${com.xarvis.ai.remind.Reminders.describe(it)}" })
        }
        is Step.CancelReminders -> {
            val n = com.xarvis.ai.remind.Reminders.cancel(appContext, step.query)
            StepResult(true, when {
                n == 0 && step.query.isBlank() -> "You had no reminders to cancel, sir."
                n == 0 -> "I didn't find a reminder matching \"${step.query}\", sir."
                else -> "Cleared $n reminder${if (n == 1) "" else "s"}, sir."
            })
        }

        is Step.PairWith -> linkStep { link.startPairing(step.target) }
        is Step.PairCode -> linkStep { link.finishPairing(step.code) }
        is Step.Unlink -> withPeer(step.device) {
            link.unpair(it)
            StepResult(true, "Unlinked ${it.name}.")
        }
    }

    /**
     * Searches inside an app: the app's own search if it accepts one from other apps, or its
     * search web page (which Android opens in the app); otherwise opens the app with the words
     * copied, ready to paste into its search box.
     */
    /** The health record as readable text, oldest entry first. */
    private fun healthText(entries: List<com.xarvis.ai.memory.MemoryEntry>): String =
        entries.joinToString("\n\n") { it.content.trim() }

    private fun findInApp(appName: String, query: String): StepResult {
        val app = device.findApp(appName)
        val q = Uri.encode(query)
        val page = when (app?.packageName ?: AppNames.normalize(appName)) {
            "com.linkedin.android", "linkedin" -> "https://www.linkedin.com/search/results/all/?keywords=$q"
            "com.google.android.apps.docs", "drive" -> "https://drive.google.com/drive/search?q=$q"
            "com.github.android", "github" -> "https://github.com/search?q=$q"
            "com.google.android.youtube", "youtube" -> "https://www.youtube.com/results?search_query=$q"
            else -> null
        }
        if (page != null) return openUrl(page, app?.packageName, "Searching ${app?.label ?: appName} for \"$query\".")
        if (app == null) return StepResult(false, "I couldn't find an app called \"$appName\" on this phone.")
        try {
            appContext.startActivity(
                Intent(Intent.ACTION_SEARCH).setPackage(app.packageName).putExtra(SearchManager.QUERY, query)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return StepResult(true, "Searching ${app.label} for \"$query\".")
        } catch (e: Exception) {
            // This app doesn't take searches from other apps.
        }
        val launch = device.launchIntent(app) ?: return StepResult(false, "${app.label} couldn't be opened.")
        appContext.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("search", query))
        return try {
            appContext.startActivity(launch)
            StepResult(true, "Opened ${app.label}. It doesn't accept searches from other apps, so I copied \"$query\": tap its search box and paste.")
        } catch (e: ActivityNotFoundException) {
            StepResult(false, "${app.label} couldn't be opened.")
        }
    }

    /**
     * Shares [text] to the app, which is how other apps hand text to ChatGPT, Gemini, WhatsApp
     * and similar: it opens with the text typed in and Rex taps send. Apps that don't take
     * shared text are opened with the text copied, ready to paste.
     */
    private fun askApp(appName: String, text: String): StepResult {
        val app = device.findApp(appName) ?: return StepResult(false, "I couldn't find an app called \"$appName\" on this phone.")
        try {
            appContext.startActivity(
                Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                    .setPackage(app.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            return StepResult(true, "I've put your message into ${app.label}. Tap send there.")
        } catch (e: Exception) {
            // This app doesn't take shared text.
        }
        val launch = device.launchIntent(app) ?: return StepResult(false, "${app.label} couldn't be opened.")
        appContext.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("message", text))
        return try {
            appContext.startActivity(launch)
            StepResult(true, "Opened ${app.label} and copied your message: tap its text box, paste, and send.")
        } catch (e: ActivityNotFoundException) {
            StepResult(false, "${app.label} couldn't be opened.")
        }
    }

    /** Opens [url], in [pkg]'s app when it's given and can, otherwise wherever Android sends it. */
    private fun openUrl(url: String, pkg: String?, success: String): StepResult {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val label = Uri.parse(url).host ?: "the link"
        if (pkg != null) {
            try {
                val inApp = Intent(intent).setPackage(pkg)
                appContext.startActivity(inApp)
                return StepResult(true, backgroundNote(label, inApp) ?: success)
            } catch (e: ActivityNotFoundException) {
                // that app doesn't open these links; use the browser
            }
        }
        return try {
            appContext.startActivity(intent)
            StepResult(true, backgroundNote(label, intent) ?: success)
        } catch (e: ActivityNotFoundException) {
            StepResult(false, "There's no web browser on this phone.")
        }
    }

    // ---- Honest results: look before saying "open" (Landing) ----

    private fun hands(): HandsBridge.Hands? = HandsBridge.service ?: runCatching { ExternalHands.get(appContext) }.getOrNull()

    /** [packages]: the apps that count, when they are known; Hands may then watch for them by itself. */
    private suspend fun landing(
        hands: HandsBridge.Hands?, settle: Long = Landing.QUICK_MS, packages: List<String> = emptyList(), isIt: (Landing.Front) -> Boolean,
    ): Landing.Landed =
        if (hands == null) Landing.Landed(Landing.Arrival.UNSEEN)
        else (if (packages.isEmpty()) null else ScreenHost.awaitFront(appContext, hands, packages, isIt))
            ?: withContext(Dispatchers.IO) { Landing.watch(settle = settle, look = { ScreenHost.frontOf(appContext, hands) }, isIt = isIt) }

    /** Opens [app] and looks whether it came up. In the background only Hands may open apps; without it, a notification to tap. */
    private suspend fun launch(app: InstalledApp, intent: Intent): StepResult {
        val began = android.os.SystemClock.elapsedRealtime()
        val hands = hands()
        val inFront = LaunchNotice.inForeground()
        if (!inFront && hands == null) return StepResult(false, backgroundNote(app.label, intent) ?: "${app.label} couldn't be opened.")
        try {
            if (inFront || hands == null) appContext.startActivity(intent)
            else if (!withContext(Dispatchers.IO) { hands.openApp(app.packageName) }) return StepResult(false, "${app.label} couldn't be opened.")
        } catch (e: ActivityNotFoundException) {
            return StepResult(false, "${app.label} couldn't be opened.")
        }
        val wanted = Landing.Wanted(listOf(app.packageName), listOf(app.label, device.appName(app.packageName)))
        val asked = android.os.SystemClock.elapsedRealtime()
        var looks = 0
        val landed = landing(hands, packages = listOf(app.packageName)) { looks++; wanted.isIt(it) }
        if (landed.arrival == Landing.Arrival.THERE) com.xarvis.ai.agent.Speed.opened(asked - began, android.os.SystemClock.elapsedRealtime() - asked, looks)
        return Landing.report(app.label, landed, canSee = hands != null)
    }

    /**
     * Runs [open], which starts another app, and looks whether one came up: one of [packages], or, for a link that any
     * app may take (empty), anything but XARVIS and the home screen. Its own message stays when it did.
     */
    private suspend fun checked(label: String, packages: List<String>, open: suspend () -> StepResult): StepResult {
        val hands = hands()
        val inFront = LaunchNotice.inForeground()
        val result = open()
        if (!result.success) return result
        // From the background Android lets only the build with Hands inside open things.
        if (!inFront && HandsBridge.service == null) return result.copy(
            success = false,
            message = result.message.takeIf { it.startsWith(BACKGROUND) }
                ?: "$BACKGROUND $label while I'm in the background, sir. Ask me again with XARVIS on the screen.",
        )
        val home = appContext.packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), android.content.pm.PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo?.packageName.orEmpty()
        val isHome = Landing.Wanted(listOf(home, "com.android.systemui"), listOf(device.appName(home), "System UI"))
        val wanted = Landing.Wanted(packages, packages.map(device::appName) + label)
        // Any app counts for a link, so the one that was in front before gets a moment to go away first.
        val landed = landing(hands, if (packages.isEmpty()) Landing.POLL_MS else Landing.QUICK_MS, packages) { if (packages.isEmpty()) !it.own && !isHome.isIt(it) else wanted.isIt(it) }
        return Landing.report(label, landed, canSee = hands != null, there = result.message.takeUnless { it.startsWith(BACKGROUND) } ?: "$label is open.")
    }

    /**
     * When no XARVIS screen is in front, Android silently ignores the launch we just tried, so also
     * post a "Tap to open" notification and say so. Null when XARVIS is in front (the launch works).
     */
    private fun backgroundNote(label: String, intent: Intent): String? {
        if (LaunchNotice.inForeground()) return null
        LaunchNotice.show(appContext, label, intent)
        return "$BACKGROUND $label while I'm in the background, sir — tap the \"Tap to open $label\" notification."
    }

    /**
     * Calls a contact inside an app (imo) by asking the separate XARVIS Hands helper app, which taps
     * through the app with its Accessibility service (the main app can't ship one — the S22 refuses
     * it). Hands opens the app, finds the contact and taps the call button; we only send the request.
     */
    private fun appCall(step: Step.AppCall): StepResult {
        val kindWord = if (step.video) "video-call" else "call"
        // 1. Hands built into XARVIS (the S22 build), when it's switched on.
        com.xarvis.ai.hands.HandsBridge.service?.let { hands ->
            hands.startCallInApp(step.app, step.contact, step.video)
            return StepResult(
                true,
                "I'm going to $kindWord ${step.contact} in ${step.app} now, sir — I'll tap through it, watch the screen. " +
                    "If I can't find them, ☰ → XARVIS Hands shows what I saw.",
            )
        }
        // 2. Built in but switched off: remember the call (it runs as soon as Hands is on) and say how.
        if (com.xarvis.ai.hands.HandsBridge.builtIn && !externalHandsOn()) {
            com.xarvis.ai.hands.HandsBridge.pendingCall = Triple(step.app, step.contact, step.video)
            return StepResult(
                false,
                "XARVIS Hands is switched off, so I can't tap inside ${step.app} yet. Switch it on: ☰ → XARVIS Hands → " +
                    "\"Open Accessibility settings\" → Installed apps → XARVIS Hands → On. I'll place the call to ${step.contact} " +
                    "as soon as it's on. Or say \"call ${step.contact}\" for a normal phone call.",
            )
        }
        // 3. The separate XARVIS Hands app (the benco).
        return externalAppCall(step)
    }

    /** XARVIS Eyes: the built-in screen (S22 build), else the separate Eyes app if it's installed. */
    private fun openEyes(): StepResult {
        val builtIn = Intent().setClassName(appContext, EYES_SCREEN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (hasScreen(appContext, EYES_SCREEN)) {
            appContext.startActivity(builtIn)
            return StepResult(true, backgroundNote("XARVIS Eyes", builtIn) ?: "Opening my eyes, sir. Point the camera and ask.")
        }
        val external = appContext.packageManager.getLaunchIntentForPackage("com.xarvis.eyes")
            ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ?: return StepResult(false, "This phone has no XARVIS Eyes (it needs a camera).")
        appContext.startActivity(external)
        return StepResult(true, backgroundNote("XARVIS Eyes", external) ?: "Opening XARVIS Eyes, sir.")
    }

    /** Whether the separate XARVIS Hands app is installed and switched on. */
    private fun externalHandsOn(): Boolean =
        runCatching { appContext.packageManager.getPackageInfo(HANDS_PKG, 0) }.isSuccess && handsSwitchedOn()

    private fun externalAppCall(step: Step.AppCall): StepResult {
        val installed = try {
            appContext.packageManager.getPackageInfo(HANDS_PKG, 0); true
        } catch (e: Exception) { false }
        if (!installed) {
            return StepResult(
                false,
                "To call inside ${step.app} I need the XARVIS Hands helper app installed and turned on. " +
                    "For now, say \"call ${step.contact}\" for a normal phone call.",
            )
        }
        // Installed isn't enough: after Hands is reinstalled/updated, Android switches its Accessibility
        // service off (and greys it out). XARVIS used to say "placing the call" into nothing.
        if (!handsSwitchedOn()) {
            return StepResult(
                false,
                "XARVIS Hands is installed on this phone, but its Accessibility switch is off, so I can't tap inside ${step.app}. " +
                    "Turn it on: Settings → Accessibility → Installed apps → XARVIS Hands → On. If it's greyed out, tap it once, " +
                    "then Settings → Apps → XARVIS Hands → ⋮ → Allow restricted settings, and try again. " +
                    "Or say \"call ${step.contact}\" for a normal phone call.",
            )
        }
        appContext.sendBroadcast(
            Intent(HANDS_ACTION).apply {
                setPackage(HANDS_PKG)
                putExtra("contact", step.contact)
                putExtra("app", step.app)
                putExtra("video", step.video)
            },
        )
        val kind = if (step.video) "video call" else "call"
        // Honest wording: Hands does the tapping and doesn't report back yet, so don't claim it's done.
        return StepResult(
            true,
            "I've asked XARVIS Hands to ${kind} ${step.contact} in ${step.app}, sir. Watch the screen; " +
                "if nothing happens, open XARVIS Hands to see its log.",
        )
    }

    /** Whether the XARVIS Hands Accessibility service is switched on (any app can read this list). */
    private fun handsSwitchedOn(): Boolean = runCatching {
        android.provider.Settings.Secure.getString(
            appContext.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ).orEmpty().contains("$HANDS_PKG/", ignoreCase = true)
    }.getOrDefault(true)

    /** This phone's contacts first; if nobody matches, the linked phones' contacts. */
    private suspend fun findContact(name: String): StepResult {
        val here = contacts.find(name)
        if (!here.isNullOrEmpty()) return StepResult(true, here.joinToString("\n"))
        val elsewhere = link.pairedPeers().flatMap { p ->
            runCatching { link.remoteContacts(p, name) }.getOrDefault(emptyList()).map { "$it (saved on ${p.name})" }
        }
        if (elsewhere.isNotEmpty()) return StepResult(true, elsewhere.joinToString("\n"))
        return if (here == null) {
            StepResult(false, "I need permission to read your contacts. Tap Allow when I ask, or turn it on in Settings > Apps > XARVIS > Permissions.")
        } else {
            StepResult(false, "I couldn't find \"$name\" in your contacts.")
        }
    }

    private suspend fun linkStep(block: suspend () -> String): StepResult = try {
        StepResult(true, block())
    } catch (e: Exception) {
        StepResult(false, "Device link failed: ${e.message ?: e.javaClass.simpleName}")
    }

    private companion object {
        const val BACKGROUND = "Android doesn't let me open"
    }

    private fun hasCamera(): Boolean =
        appContext.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY)

    /**
     * This phone has no camera (the benco): the linked phone's XARVIS Eyes takes the photo and sends it
     * over the link, and it shows here in the chat. Android only lets the S22 open its camera while
     * XARVIS is on its screen; otherwise it shows "Tap to open XARVIS Eyes" there and waits for the tap.
     */
    private suspend fun remoteSnap(front: Boolean): StepResult {
        if (link.pairedPeers().isEmpty()) return StepResult(
            false, "This phone has no camera, sir, and it isn't linked to one that has. Type \"devices\" to check.",
        )
        progress("📸 Finding the S22…")
        // Only phones that answer (this also drops a stale old pairing, whose BAD_DECRYPT once hid the real error).
        val peers = link.reachable().map { it.first }
        if (peers.isEmpty()) return StepResult(
            false, "This phone has no camera, and I can't reach the linked phone right now, sir. Make sure XARVIS is running on it and ☰ → 🌐 Always connected says Connected on both phones.",
        )
        val lens = if (front) "front" else "back"
        val problems = mutableListOf<String>()
        for (peer in peers) {
            progress("📸 Asking ${peer.name} to take it with its $lens camera… (its screen wakes if it's locked; if another app is open on it, tap the notification there)")
            val jpeg = try {
                link.remoteSnap(peer, front)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                problems += "${peer.name}: ${e.message ?: e.javaClass.simpleName}"
                continue
            }
            val name = "XARVIS-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(Date()) + ".jpg"
            val saved = com.xarvis.ai.files.CameraShots.saveReceived(appContext, name, jpeg, DeviceLink.shortName(peer.name))
                ?: return StepResult(false, "${peer.name} took the photo (it's in its Gallery), but I couldn't save it on this phone.")
            return StepResult(true, "Here it is, sir — taken just now with ${peer.name}'s $lens camera (it's in its Gallery too).", listOf(saved))
        }
        return StepResult(false, "This phone has no camera, so I asked the linked phone, but it couldn't take it. " + problems.joinToString("\n"))
    }

    private suspend fun withPeer(name: String, block: suspend (Peer) -> StepResult): StepResult {
        val peer = link.findPeer(name)
            ?: return StepResult(false, "I'm not linked to a device called \"$name\". Type \"devices\" to see linked devices.")
        return try {
            block(peer)
        } catch (e: Exception) {
            StepResult(false, "Couldn't reach ${peer.name}: ${e.message ?: e.javaClass.simpleName}")
        }
    }
}

/** XARVIS Eyes, built into the S22 build only. */
const val EYES_SCREEN = "com.xarvis.ai.EyesActivity"

/**
 * Whether this build has the screen [className]. Intent.resolveActivity can't tell: for an intent naming
 * a class it just hands the name back, so the benco "found" Eyes and then crashed opening it.
 */
fun hasScreen(context: Context, className: String): Boolean = runCatching {
    context.packageManager.getActivityInfo(android.content.ComponentName(context, className), 0)
}.isSuccess
