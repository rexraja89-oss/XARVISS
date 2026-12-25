package com.xarvis.ai.task

import com.xarvis.ai.agent.PhoneAgent
import com.xarvis.ai.mission.Mission

/*
 * Learning without being shown (Rex, 25 Dec 2026: "Learn from you…", because Claude may not always be there): a job a
 * clever brain worked out once becomes steps that the phone repeats by itself.
 *
 * - [Trail]: XARVIS's own finished jobs (the phone agent, Task mode). The next time Rex asks for exactly the same, the
 *   steps are replayed and the brain only looks at the end to say how it went: one look instead of one for every tap.
 * - [SkillScript]: a job Claude (or Codex) wrote for the phone (a mission with a "SKILL: name" line) becomes one of
 *   Rex's skills: "do my <name>".
 */
class Trail {
    private val steps = ArrayList<SkillStep>()
    /** Steps since the last look at the screen, with the screen they were done on. */
    private val fresh = ArrayList<SkillStep>()
    private var last: PhoneAgent.Screen? = null
    private var waited = 0L
    private var spoiled = false

    /** Something a replay can't repeat (Rex answered a question, a file was written): this job isn't learned. */
    fun spoil() { spoiled = true }

    /** The screen as it is now: a tap that changed nothing isn't worth repeating. */
    fun look(screen: PhoneAgent.Screen) {
        val before = last
        if (fresh.isNotEmpty()) {
            val same = before != null && PhoneAgent.signature(before) == PhoneAgent.signature(screen)
            val keep = if (same) fresh.filterNot { it is SkillStep.Tap } else fresh.toList()
            steps += keep.mapIndexed { i, s ->
                if (s is SkillStep.Tap && i == keep.lastIndex) s.copy(expect = Teach.fresh(s.before, screen.elements.map { it.label })) else s
            }
            fresh.clear()
        }
        last = screen
    }

    fun open(app: String) { if (steps.lastOrNull() != SkillStep.Open(app)) fresh += SkillStep.Open(app) }

    fun tap(e: PhoneAgent.Element, s: PhoneAgent.Screen, long: Boolean = false) = tapAt(e.label, e.id, e.x, e.y, s, long)

    fun tapAt(label: String, id: String, x: Int, y: Int, s: PhoneAgent.Screen, long: Boolean = false) {
        val t = SkillTarget(label.trim(), id, x / s.width.coerceAtLeast(1).toFloat(), y / s.height.coerceAtLeast(1).toFloat(), s.app)
        fresh += SkillStep.Tap(t, long, s.elements.map { it.label }.filter { it.isNotBlank() }.take(40), emptyList(), Teach.waitFor(waited))
        waited = 0
    }

    fun type(e: PhoneAgent.Element?, text: String, s: PhoneAgent.Screen) {
        val w = s.width.coerceAtLeast(1).toFloat()
        val h = s.height.coerceAtLeast(1).toFloat()
        // The box is found by its hint: its label may be what was typed in it last time.
        val t = SkillTarget((e?.hint?.ifBlank { e.label } ?: "").trim(), e?.id.orEmpty(), (e?.x ?: 0) / w, (e?.y ?: 0) / h, s.app)
        fresh += SkillStep.Type(t, text)
    }

    /** "back", "home", "enter", "scroll down", "url https://…": a mission line. */
    fun line(line: String) { fresh += SkillStep.Do(line) }

    fun waited(ms: Long) { waited += ms }

    /** The job as a skill called [goal]; null when there's nothing worth replaying. */
    fun skill(goal: String, now: Long): Skill? {
        val all = steps + fresh
        if (spoiled || all.size > MAX || all.count { it !is SkillStep.Open } == 0) return null
        if (all.any { TaskRunner.Safety.moneyApp(it.app()) }) return null
        return Skill(goal.trim(), all, now, by = ITSELF)
    }

    companion object {
        const val ITSELF = "XARVIS"
        const val MAX = 30
        /** How many jobs XARVIS keeps that it worked out by itself. */
        const val KEEP = 60
    }
}

/** A mission's steps as a skill. Pure, unit-tested. */
object SkillScript {
    /** [skill] null: [problems] say why. */
    data class Made(val skill: Skill?, val problems: List<String>)

    fun from(mission: Mission, by: String, now: Long): Made {
        val name = mission.skill.trim()
        val problems = ArrayList<String>()
        if (name.length < 2 || name.split(Regex("""\s+""")).size > 6) problems += "a skill's name has 1 to 6 words"
        var app = ""
        val steps = mission.steps.mapNotNull { s ->
            val special = s.optional || s.onlyIf.isNotBlank()
            when (s.kind) {
                Mission.Kind.OPEN -> { app = s.arg; SkillStep.Open(s.arg) }
                Mission.Kind.TAP, Mission.Kind.LONG ->
                    if (special) SkillStep.Do(s.text)
                    else SkillStep.Tap(SkillTarget(s.arg, "", 0.5f, 0.5f, app), s.kind == Mission.Kind.LONG, emptyList(), emptyList(), TAP_WAIT_MS)
                Mission.Kind.TYPE -> SkillStep.Type(SkillTarget(s.arg2, "", 0.5f, 0.5f, app), s.arg, s.variable.ifBlank { null })
                Mission.Kind.WAIT_FOR -> if (special) SkillStep.Do(s.text) else SkillStep.Check(listOf(s.arg), s.seconds * 1000L)
                Mission.Kind.CHECK -> if (special) null else SkillStep.Check(listOf(s.arg), 5_000)
                Mission.Kind.ENTER, Mission.Kind.SCROLL, Mission.Kind.SWIPE, Mission.Kind.KEY, Mission.Kind.WAIT, Mission.Kind.URL, Mission.Kind.TAPXY -> SkillStep.Do(s.text)
                // Only for whoever wrote the mission: a skill doesn't need them.
                Mission.Kind.LOOK, Mission.Kind.READ, Mission.Kind.NOTE, Mission.Kind.STATE, Mission.Kind.RELEASE, Mission.Kind.EXPECT, Mission.Kind.CRASHES -> null
                Mission.Kind.CLEAR, Mission.Kind.DOWNLOAD, Mission.Kind.UPLOAD, Mission.Kind.UNLINK, Mission.Kind.KEEP, Mission.Kind.CODEX, Mission.Kind.DRAG, Mission.Kind.PICK -> {
                    problems += "`${s.text}` can't be part of a skill"
                    null
                }
            }
        }
        if (steps.none { it !is SkillStep.Open }) problems += "there's nothing to do in it"
        if (steps.any { TaskRunner.Safety.moneyApp(it.app()) }) problems += "banking and payment apps are never used"
        return Made(if (problems.isEmpty()) Skill(name, steps, now, by = by) else null, problems)
    }

    private const val TAP_WAIT_MS = 20_000L
}

/** Any phone XARVIS can use (this one, also through the Hands app, or the linked one) for [SkillRunner]; no brain. */
class TargetEnv(private val target: PhoneAgent.Target, private val say: (String) -> Unit, private val pauseMs: suspend (Long) -> Unit) : TaskRunner.Env {
    @Volatile private var stop = false

    override suspend fun screen(): PhoneAgent.Screen {
        stop = target.stopped()
        return target.screen()
    }
    override suspend fun screenshot(screen: PhoneAgent.Screen): String? = null
    override suspend fun tap(x: Int, y: Int, long: Boolean) = if (long) target.longPress(x, y) else target.tap(x, y)
    override suspend fun type(text: String): Boolean = target.type(text)
    override suspend fun setText(x: Int, y: Int, text: String): Boolean = target.setText(x, y, text)
    override suspend fun enter(): Boolean = target.enter()
    override suspend fun swipe(direction: String) {
        when (direction) {
            "left" -> target.swipe(0.8f, 0.5f, 0.2f, 0.5f)
            "right" -> target.swipe(0.2f, 0.5f, 0.8f, 0.5f)
            else -> target.scroll(direction != "up")
        }
    }
    override suspend fun key(name: String) = target.key(name)
    override suspend fun open(app: String): String = target.open(app)
    override suspend fun openUrl(url: String): String = if (target.openUrl(url)) "opened in the browser" else "couldn't open it"
    override suspend fun save(name: String, text: String): String = throw IllegalStateException("nothing is saved here")
    override suspend fun think(system: String, prompt: String, imageB64: String?): String = throw IllegalStateException("no brain in a replay")
    override suspend fun ask(question: String, yesNo: Boolean): String? = null
    override fun progress(line: String) = say(line)
    override fun stopped(): Boolean = stop
    override suspend fun pause(ms: Long) = pauseMs(ms)
    override fun now(): Long = System.currentTimeMillis()
}
