package com.xarvis.ai.task

import com.xarvis.ai.agent.PhoneAgent
import com.xarvis.ai.mission.Mission
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** XARVIS learning by itself and from Claude's missions (25 Dec 2026). */
class LearnTest {
    private fun el(n: Int, label: String, edit: Boolean = false, hint: String = "") = PhoneAgent.Element(n, label, !edit, edit, false, n * 100, n * 200, hint = hint)

    /** A little chat app that really changes: home → chats → Ali's chat → the text in the box → sent. */
    private class Chat(private val deadSend: Boolean = false) : PhoneAgent.Target {
        override val name = "Test phone"
        var at = "home"
        var box = ""
        val sent = ArrayList<String>()
        var looks = 0
        private fun e(n: Int, label: String, edit: Boolean = false, hint: String = "") = PhoneAgent.Element(n, label, !edit, edit, false, n * 100, n * 200, hint = hint)
        override suspend fun begin() {}
        override suspend fun end() {}
        override suspend fun screen(): PhoneAgent.Screen = when (at) {
            "home" -> PhoneAgent.Screen("One UI Home", listOf(e(1, "Phone")), 1000, 2000)
            "chats" -> PhoneAgent.Screen("WhatsApp", listOf(e(1, "Ali"), e(2, "Mom")), 1000, 2000)
            else -> PhoneAgent.Screen("WhatsApp", sent.mapIndexed { i, s -> e(10 + i, s) } + e(3, box.ifBlank { "Message" }, true, "Message") + e(4, if (box.isBlank()) "Voice note" else "Send"), 1000, 2000)
        }
        override suspend fun tap(x: Int, y: Int) {
            when {
                at == "chats" && x == 100 -> at = "ali"
                at == "ali" && x == 400 && box.isNotBlank() && !deadSend -> { sent += box; box = "" }
            }
        }
        override suspend fun type(text: String): Boolean { box = text; return true }
        override suspend fun scroll(down: Boolean) {}
        override suspend fun key(name: String) { if (name == "home") at = "home" }
        override suspend fun open(app: String): String { at = "chats"; return "opened $app" }
        override suspend fun stopped() = false
    }

    private val goal = "send good morning to Ali on WhatsApp"

    @Test fun aFinishedJobIsRepeatedWithoutTheBrain() = runBlocking {
        val phone = Chat()
        val answers = ArrayDeque(listOf("OPEN WhatsApp", "TAP 1", "TYPE 3 good morning", "TAP 4", "DONE Sent", "YES"))
        val agent = PhoneAgent(phone, think = { answers.removeFirstOrNull() }, progress = {}, pause = {}, careful = true)
        assertEquals("Sent", agent.run(goal))
        assertTrue(agent.finished)
        assertEquals(listOf("good morning"), phone.sent.toList())

        val book = SkillBook(File.createTempFile("learned", ".json").apply { delete() })
        book.learn(agent.trail.skill(goal, 1)!!, Trail.KEEP)
        assertNull(book.exact("send good night to Ali on WhatsApp")) // only the very same words
        val skill = book.exact("Send good morning to Ali on WhatsApp!")!!
        assertEquals(Trail.ITSELF, skill.by)

        val again = Chat()
        var clock = 0L
        val env = object : TaskRunner.Env by TargetEnv(again, {}, { clock += it }) { override fun now() = clock }
        val r = SkillRunner(env, LessonBook(File.createTempFile("lessons", ".json").apply { delete() }), brainHelp = false).run(skill)
        assertTrue(r.summary, r.ok)
        assertEquals(listOf("good morning"), again.sent.toList())
        // The brain only looks at the end and answers; it is told that the steps are done.
        var asked = ""
        val end = PhoneAgent(again, think = { asked = it; "DONE Sent" }, progress = {}, pause = {})
        assertEquals("Sent", end.run(goal, listOf("Tap “Send” (already done just now by repeating last time's steps)")))
        assertTrue(asked.contains("already done just now"))
        assertEquals(1, again.sent.size)
    }

    @Test fun tapsThatDidNothingArentRepeated() {
        val s = PhoneAgent.Screen("Settings", listOf(el(1, "Wi-Fi"), el(2, "Display")), 1000, 2000)
        val t = Trail()
        t.look(s); t.tap(s.elements[0], s); t.look(s) // nothing changed
        t.tap(s.elements[1], s); t.look(PhoneAgent.Screen("Settings", listOf(el(1, "Dark mode")), 1000, 2000))
        val skill = t.skill("dark mode", 1)!!
        assertEquals(listOf("Tap “Display” in Settings"), skill.steps.map { it.describe() })
        assertEquals(listOf("Dark mode"), (skill.steps[0] as SkillStep.Tap).expect)
        t.spoil()
        assertNull(t.skill("dark mode", 1))
    }

    @Test fun aStuckAgentTriesAnotherWay() = runBlocking {
        val phone = Chat(deadSend = true)
        val prompts = ArrayList<String>()
        val answers = ArrayDeque(listOf("OPEN WhatsApp", "TAP 1", "TYPE 3 hi", "TAP 4", "TAP 4", "TAP 4", "TAP 4", "FAIL the send button is dead", "FAIL no way"))
        val agent = PhoneAgent(phone, think = { prompts += it; if (it.startsWith("PLAN")) "1. Open WhatsApp\n2. Send" else answers.removeFirstOrNull() }, progress = {}, pause = {}, careful = true)
        val said = agent.run("send hi to Ali on WhatsApp right now please")
        assertTrue(said, said.startsWith("I couldn't finish"))
        assertFalse(agent.finished)
        assertTrue(prompts.any { it.contains("STUCK") })
        assertTrue(prompts[1].contains("1. Open WhatsApp"))
    }

    @Test fun doneTooEarlyIsQuestioned() = runBlocking {
        val phone = Chat()
        val answers = ArrayDeque(listOf("OPEN WhatsApp", "TAP 1", "TYPE 3 hi", "DONE Sent", "NO, it is still in the box", "TAP 4", "DONE Sent", "YES"))
        val agent = PhoneAgent(phone, think = { answers.removeFirstOrNull() }, progress = {}, pause = {}, careful = true)
        assertEquals("Sent", agent.run("send hi to Ali on WhatsApp"))
        assertEquals(listOf("hi"), phone.sent.toList())
    }

    @Test fun newActionsAreRead() {
        assertEquals(PhoneAgent.Action.Enter, PhoneAgent.parse("ENTER"))
        assertEquals(PhoneAgent.Action.Wait(8), PhoneAgent.parse("WAIT 8 loading"))
        assertEquals(PhoneAgent.Action.Long(4), PhoneAgent.parse("LONG 4"))
        assertEquals(PhoneAgent.Action.Url("https://a.com/x"), PhoneAgent.parse("URL https://a.com/x"))
        assertEquals(PhoneAgent.Action.Remember("price 40"), PhoneAgent.parse("REMEMBER price 40"))
    }

    @Test fun enterNeverSendsWhatRexDidntAskToSend() = runBlocking {
        val phone = Chat().apply { at = "ali"; box = "draft" }
        val prompts = ArrayList<String>()
        val answers = ArrayDeque(listOf("ENTER", "DONE ok"))
        PhoneAgent(phone, think = { prompts += it; answers.removeFirstOrNull() }, progress = {}, pause = {}).run("open the chat with Ali")
        assertTrue(prompts.last().contains("ENTER → skipped"))
    }

    // ---- Claude's missions as skills ----

    @Test fun aMissionBecomesASkill() {
        val m = Mission.parse("SKILL: Morning message\nopen WhatsApp\ntap Ali\ntype {message=Good morning} into Message\ntap Send\nif Skip ad: tap Skip ad\nlook sent\nwait for Delivered 20")
        assertTrue(m.problems.toString(), m.problems.isEmpty())
        assertEquals("Good morning", m.steps[2].arg)
        val made = SkillScript.from(m, "Claude", 7)
        val s = made.skill!!
        assertEquals(listOf("message"), s.variables)
        assertEquals("Claude", s.by)
        assertEquals(listOf("Open WhatsApp", "Tap “Ali” in WhatsApp", "Type “Good morning” (changes each time: {message})", "Tap “Send” in WhatsApp", "If Skip ad: tap Skip ad", "Check it shows “Delivered”"), s.steps.map { it.describe() })
        assertEquals(s, Skill.from(JSONObject(s.toJson().toString())))
    }

    @Test fun aSkillFromClaudeKeepsTheRules() {
        assertNull(SkillScript.from(Mission.parse("SAVE SKILL: Balance\nopen HDFC Bank\ntap Accounts"), "Claude", 1).skill)
        assertNull(SkillScript.from(Mission.parse("SAVE SKILL: Key\nopen Chrome\nkeep ably"), "Claude", 1).skill)
        assertNull(SkillScript.from(Mission.parse("SAVE SKILL: Nothing\nopen Chrome"), "Claude", 1).skill)
        assertNotNull(SkillScript.from(Mission.parse("SAVE SKILL: Wi-Fi page\nopen Settings\ntap Connections"), "Claude", 1).skill)
    }

    @Test fun simpleLinesAreReplayed() = runBlocking {
        val did = ArrayList<String>()
        val chat = Chat()
        chat.at = "chats"
        val phone = object : PhoneAgent.Target by chat {
            override suspend fun key(name: String) { did += name }
            override suspend fun scroll(down: Boolean) { did += "scroll $down" }
            override suspend fun openUrl(url: String): Boolean { did += url; return true }
            override suspend fun enter(): Boolean { did += "enter"; return true }
        }
        var clock = 0L
        val env = object : TaskRunner.Env by TargetEnv(phone, {}, { clock += it }) { override fun now() = clock }
        val runner = SkillRunner(env, LessonBook(File.createTempFile("lessons", ".json").apply { delete() }), brainHelp = false)
        val lines = listOf("scroll down", "back", "url https://example.com", "enter", "if Skip ad: tap Skip ad", "try tap Nothing here", "wait 2")
        val r = runner.run(Skill("x", lines.map { SkillStep.Do(it) }, 1))
        assertTrue(r.summary, r.ok)
        assertEquals(listOf("scroll true", "back", "https://example.com", "enter"), did)
        assertFalse(runner.run(Skill("y", listOf(SkillStep.Do("url https://shop.com/checkout")), 1)).ok)
    }
}
