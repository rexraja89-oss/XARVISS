package com.xarvis.ai.mission

import com.xarvis.ai.agent.PhoneAgent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MissionTest {
    private fun el(n: Int, label: String, y: Int, editable: Boolean = false, password: Boolean = false, hint: String = "") =
        PhoneAgent.Element(n, label, tappable = !editable, editable = editable, password = password, x = 500, y = y, hint = hint)

    /** A phone whose screen changes as it's tapped: each label leads to the next screen. */
    private class Phone(val screens: Map<String, PhoneAgent.Screen>, start: String) : PhoneAgent.Target {
        override val name = "Test S22"
        var now: PhoneAgent.Screen = screens.getValue(start)
        val did = ArrayList<String>()
        var typed = ""
        override suspend fun begin() {}
        override suspend fun end() {}
        override suspend fun screen() = now
        override suspend fun tap(x: Int, y: Int) {
            val hit = now.elements.first { it.x == x && it.y == y }
            did += "tap ${hit.label.ifBlank { hit.hint }}"
            screens[hit.label]?.let { now = it }
        }
        override suspend fun type(text: String): Boolean { typed = text; did += "type $text"; return true }
        override suspend fun scroll(down: Boolean) { did += "scroll"; screens[if (down) "down" else "up"]?.let { now = it } }
        override suspend fun enter(): Boolean { did += "enter"; return true }
        override suspend fun key(name: String) { did += "key $name"; screens[name]?.let { now = it } }
        override suspend fun open(app: String): String { did += "open $app"; screens[app]?.let { now = it }; return "opened $app" }
        override suspend fun stopped() = false
        override suspend fun look(): ByteArray = byteArrayOf(1, 2, 3)
        override suspend fun fullText(): String = "[Samsung Notes]\n" + "RCU blueprint line ".repeat(500)
    }

    private class Clock : MissionRunner.Io {
        var t = 0L
        override suspend fun pause(ms: Long) { t += ms }
        override fun now() = t
        override fun progress(line: String) {}
        override suspend fun crashes() = "java.lang.IllegalStateException: boom"
    }

    @Test fun readsTheLanguage() {
        val m = Mission.parse(
            """
            MISSION: Check Galaxy AI
            PHONE: S22
            # a comment
            open Settings
            tap "Galaxy AI"
            try tap Call assist
            long Photo 1
            tapxy 50% 30
            type hello into Search
            type plain text
            scroll down
            back
            wait 3
            wait for Connected 20
            look Galaxy page
            read
            note done here
            url https://example.com
            crashes
            dance wildly
            """.trimIndent(),
        )
        assertEquals("Check Galaxy AI", m.title)
        assertEquals("S22", m.phone)
        assertEquals(listOf("line 20: I don't understand \"dance wildly\""), m.problems)
        val k = m.steps.map { it.kind }
        assertEquals(
            listOf(
                Mission.Kind.OPEN, Mission.Kind.TAP, Mission.Kind.TAP, Mission.Kind.LONG, Mission.Kind.TAPXY, Mission.Kind.TYPE,
                Mission.Kind.TYPE, Mission.Kind.SCROLL, Mission.Kind.KEY, Mission.Kind.WAIT, Mission.Kind.WAIT_FOR,
                Mission.Kind.LOOK, Mission.Kind.READ, Mission.Kind.NOTE, Mission.Kind.URL, Mission.Kind.CRASHES,
            ),
            k,
        )
        assertEquals("Galaxy AI", m.steps[1].arg)
        assertTrue(m.steps[2].optional)
        assertEquals("0.5", m.steps[4].arg); assertEquals("0.3", m.steps[4].arg2)
        assertEquals("hello", m.steps[5].arg); assertEquals("Search", m.steps[5].arg2)
        assertEquals("Connected", m.steps[10].arg); assertEquals(20, m.steps[10].seconds)
        assertEquals("2026-11-24-galaxy", Mission.missionId("2026-11-24-galaxy.txt"))
        assertNull(Mission.missionId("../evil.sh"))
    }

    // 6 Dec 2026: Rex's 56-page RCU note came back cut at 80 characters a line.
    @Test fun readFullGivesTheWholeText() = runBlocking {
        val m = Mission.parse("read full")
        assertEquals(Mission.Kind.READ, m.steps.single().kind)
        assertEquals("full", m.steps.single().arg)
        val home = PhoneAgent.Screen("Samsung Notes", emptyList(), 1080, 2316)
        val r = MissionRunner(Phone(mapOf("home" to home), "home"), Clock()).run(m)
        assertTrue(r.finished)
        assertTrue(r.lines.joinToString("\n").contains("RCU blueprint line ".repeat(500).trim()))
    }

    @Test fun runsTheStepsAndReports() = runBlocking {
        val settings = PhoneAgent.Screen("com.android.settings", listOf(el(1, "Connections", 200), el(2, "Galaxy AI", 400)), 1080, 2316)
        val galaxy = PhoneAgent.Screen("com.android.settings", listOf(el(1, "Call assist", 300), el(2, "Live translate", 500)), 1080, 2316)
        val phone = Phone(mapOf("Settings" to settings, "Galaxy AI" to galaxy, "home" to settings), "home")
        val m = Mission.parse("MISSION: Galaxy\nopen Settings\ntap galaxy ai\nlook Galaxy page\ntry tap Bixby\ntap Live translate\ncrashes")
        val r = MissionRunner(phone, Clock()).run(m)
        assertTrue(r.summary, r.finished)
        assertEquals(listOf("open Settings", "tap Galaxy AI", "tap Live translate"), phone.did)
        assertEquals(1, r.looks.size)
        assertTrue(r.looks[0].text, Regex("""\d+,\d+ Call assist\n\d+,\d+ Live translate""").containsMatchIn(r.looks[0].text))
        assertTrue(r.lines[3].startsWith("4. ➖")) // the "try" that missed didn't stop it
        val md = MissionRunner.markdown(r, "m1", "Rex's S22", "1.0.371", "2026-11-24 10:00")
        assertTrue(md.contains("![shot 1](shot-1.jpg)"))
        assertTrue(md.contains("boom"))
    }

    @Test fun aMissStopsWithALookAtTheScreen() = runBlocking {
        val home = PhoneAgent.Screen("launcher", listOf(el(1, "Chrome", 300)), 1080, 2316)
        val r = MissionRunner(Phone(mapOf("home" to home), "home"), Clock()).run(Mission.parse("tap Galaxy AI\nnote never reached"))
        assertFalse(r.finished)
        assertTrue(r.summary.contains("isn't on screen"))
        assertEquals("Where it stopped (step 1)", r.looks.single().title)
        assertEquals(1, r.lines.size)
    }

    @Test fun rexsRulesHold() = runBlocking {
        val pay = PhoneAgent.Screen("shop", listOf(el(1, "Pay now", 300), el(2, "Password", 600, editable = true, password = true)), 1080, 2316)
        val phone = Phone(mapOf("home" to pay), "home")
        assertFalse(MissionRunner(phone, Clock()).run(Mission.parse("tap Pay now")).finished)
        assertFalse(MissionRunner(phone, Clock()).run(Mission.parse("type secret into Password")).finished)
        assertFalse(MissionRunner(phone, Clock()).run(Mission.parse("type 4821")).finished)
        val bank = MissionRunner(phone, Clock()).run(Mission.parse("open PhonePe"))
        assertFalse(bank.finished)
        assertTrue(phone.did.isEmpty()) // nothing was pressed, typed or opened
    }

    @Test fun typesIntoTheRightBox() = runBlocking {
        val form = PhoneAgent.Screen(
            "chrome",
            listOf(el(1, "Full name", 300), el(2, "", 360, editable = true), el(3, "", 600, editable = true, hint = "Search")),
            1080, 2316,
        )
        val phone = Phone(mapOf("home" to form), "home")
        val r = MissionRunner(phone, Clock()).run(Mission.parse("type Rex into Full name\ntype jobs into Search"))
        assertTrue(r.summary, r.finished)
        assertEquals(listOf("tap ", "type Rex", "tap Search", "type jobs"), phone.did)
        assertNotNull(MissionRunner.findBox(form, "search"))
    }

    @Test fun clearsReplacesAndDownloads() = runBlocking {
        val form = PhoneAgent.Screen("chrome", listOf(el(1, "TheFreeVersion-r5c", 400, editable = true)), 1080, 2316)
        val set = ArrayList<String>()
        val phone = object : PhoneAgent.Target by Phone(mapOf("home" to form), "home") {
            override suspend fun setText(x: Int, y: Int, text: String): Boolean { set += text; return true }
        }
        val io = object : MissionRunner.Io by Clock() {
            override suspend fun download(path: String) = "saved $path"
        }
        val m = Mission.parse("clear TheFreeVersion\ntype TheFreeVersionTech into TheFreeVersion\ndownload channel/logo.png")
        assertTrue(m.problems.isEmpty())
        val r = MissionRunner(phone, io).run(m)
        assertTrue(r.summary, r.finished)
        assertEquals(listOf("", "TheFreeVersionTech"), set) // emptied, then exactly the new text: nothing added on
        assertTrue(r.lines[2].contains("saved channel/logo.png"))
        assertNull(Mission.step(1, "download ../secret"))
    }

    @Test fun ifStepsLookOnceAndTryTapsWaitLess() = runBlocking {
        val m = Mission.parse("if Skip ad: tap Skip ad\nif \"Connect\": tap Connect\ntry tap Missing\ntap Missing")
        assertTrue(m.problems.isEmpty())
        assertEquals("Skip ad", m.steps[0].onlyIf); assertEquals(Mission.Kind.TAP, m.steps[0].kind); assertTrue(m.steps[0].optional)
        assertEquals("Connect", m.steps[1].onlyIf)
        val screen = PhoneAgent.Screen("vpn", listOf(el(1, "Connect", 300)), 1080, 2316)
        val phone = Phone(mapOf("home" to screen), "home")
        val clock = Clock()
        val r = MissionRunner(phone, clock).run(m)
        // The absent "Skip ad" was skipped without a tap; the plain "tap Missing" scrolled once and saw nothing move.
        assertEquals(listOf("tap Connect", "scroll"), phone.did)
        assertTrue(r.lines[0], r.lines[0].contains("skipped"))
        assertTrue(r.lines[2], r.lines[2].contains("waited 3 s"))
        assertTrue(r.lines[3], r.lines[3].contains("waited 8 s"))
        assertFalse(r.finished)
        assertTrue(clock.t < 16_000) // skipped step 1 cost no wait at all
    }

    @Test fun tapScrollsDownToFindItsLabel() = runBlocking {
        val top = PhoneAgent.Screen("Settings", listOf(el(1, "Wi-Fi", 300)), 1080, 2316)
        val below = PhoneAgent.Screen("Settings", listOf(el(1, "Missions panel", 1800)), 1080, 2316)
        val phone = Phone(mapOf("home" to top, "down" to below), "home")
        val clock = Clock()
        val r = MissionRunner(phone, clock).run(Mission.parse("tap Missions panel\nenter"))
        assertTrue(r.summary, r.finished)
        assertEquals(listOf("scroll", "tap Missions panel", "enter"), phone.did)
        assertTrue(r.lines[0], r.lines[0].contains("after scrolling down 1×"))
        assertTrue(clock.t < 6_000) // no 8-second wait first
        assertEquals(Mission.Kind.ENTER, Mission.parse("enter").steps.single().kind)
        assertNull(Mission.step(1, "enter the room"))
    }

    @Test fun keysAreKeptButNeverReported() = runBlocking {
        val secret = "AbCdE1.FgHiJ2:abcdefghijklmnopqrstuvwxyz0123"
        val s = PhoneAgent.Screen("Chrome", listOf(el(1, "Root key", 300), el(2, secret, 400), el(3, "Copy", 500)), 1080, 2316)
        val phone = Phone(mapOf("home" to s), "home")
        var kept = ""
        val io = object : MissionRunner.Io by Clock() {
            override suspend fun keep(name: String, value: String): String { kept = value; return "kept the $name key" }
        }
        val r = MissionRunner(phone, io).run(Mission.parse("read\nkeep ably\nlook keys page"))
        assertTrue(r.summary, r.finished)
        assertEquals(secret, kept)
        val md = MissionRunner.markdown(r, "t", "G-Tab", "1", "now")
        assertFalse(md, md.contains(secret))
        assertTrue(md.contains("key hidden"))
        assertNull(r.looks.single().jpeg) // no picture of a screen with a key on it
        assertNull(Mission.step(1, "keep my password"))
    }

    @Test fun quietStepsDontTouchTheScreen() = runBlocking {
        var began = false
        val phone = object : PhoneAgent.Target by Phone(mapOf("home" to PhoneAgent.Screen("x", emptyList(), 1080, 2316)), "home") {
            override suspend fun begin() { began = true }
        }
        var gone = ""
        val io = object : MissionRunner.Io by Clock() {
            override suspend fun unlink(name: String): String { gone = name; return "unlinked $name" }
        }
        val r = MissionRunner(phone, io).run(Mission.parse("unlink benco\nnote done"))
        assertTrue(r.summary, r.finished)
        assertEquals("benco", gone)
        assertFalse(began) // no banner over what Rex is doing
        assertNull(Mission.step(1, "unlink ab"))
    }

    @Test fun layoutGivesEverySpot() {
        val s = PhoneAgent.Screen(
            "Chrome",
            listOf(el(1, "Search", 1158, editable = true, hint = "Search").copy(value = "hello"), el(2, "Done", 2200), el(3, "Title", 100).copy(tappable = false)),
            1000, 2316,
        )
        assertEquals("[Chrome]\n50,4 · Title\n50,50 Search [box: hello]\n50,94 Done", MissionRunner.layout(s))
        val many = PhoneAgent.Screen("x", (1..300).map { el(it, "Item $it", it * 7) }, 1080, 2316)
        assertTrue(MissionRunner.screenText(many).contains("Item 300")) // no cap: the bottom of a long list is there
    }

    @Test fun swipesSidewaysAndUploads() = runBlocking {
        val m = Mission.parse("swipe left at 30%\nswipe right\nswipe 80% 50% 20% 50%\nupload recording\nupload newest screenshot\nswipe sideways\nupload my bank app")
        assertEquals(listOf("line 6: I don't understand \"swipe sideways\"", "line 7: I don't understand \"upload my bank app\""), m.problems)
        assertEquals("0.85,0.3", m.steps[0].arg); assertEquals("0.15,0.3", m.steps[0].arg2)
        assertEquals("0.15,0.5", m.steps[1].arg)
        assertEquals("0.8,0.5", m.steps[2].arg); assertEquals("0.2,0.5", m.steps[2].arg2)
        assertEquals("recording", m.steps[3].arg); assertEquals("1", m.steps[3].arg2); assertEquals("screenshot", m.steps[4].arg)
        assertEquals("3", Mission.parse("upload recording 3").steps.single().arg2)
        val swiped = ArrayList<String>()
        val phone = object : PhoneAgent.Target by Phone(mapOf("home" to PhoneAgent.Screen("x", emptyList(), 1080, 2316)), "home") {
            override suspend fun swipe(x: Float, y: Float, x2: Float, y2: Float): Boolean { swiped += "$x,$y>$x2,$y2"; return true }
        }
        val io = object : MissionRunner.Io by Clock() {
            override suspend fun upload(what: String, nth: Int) = "uploaded the newest $what #$nth"
        }
        val r = MissionRunner(phone, io).run(Mission.parse("swipe left\nupload recording 2"))
        assertTrue(r.summary, r.finished)
        assertEquals(listOf("0.85,0.5>0.15,0.5"), swiped)
        assertTrue(r.lines[1].contains("uploaded the newest recording #2"))
    }

    @Test fun uploadsOneFileByNameAndListsWithoutUploading() = runBlocking {
        val m = Mission.parse("list videos\nlist screen recordings 5\nupload video named Rag_doll_falling\nupload the picture called \"cover art\"\nlist my bank\nupload video 3")
        assertEquals(listOf("line 5: I don't understand \"list my bank\""), m.problems)
        assertEquals(Mission.Kind.LIST, m.steps[0].kind); assertEquals("video", m.steps[0].arg); assertEquals("15", m.steps[0].arg2)
        assertEquals("recording", m.steps[1].arg); assertEquals("5", m.steps[1].arg2)
        assertEquals(Mission.Kind.UPLOAD, m.steps[2].kind); assertEquals("video", m.steps[2].arg); assertEquals("name:Rag_doll_falling", m.steps[2].arg2)
        assertEquals("picture", m.steps[3].arg); assertEquals("name:cover art", m.steps[3].arg2)
        assertEquals("3", m.steps[4].arg2)
        assertEquals(listOf("voice", "shell"), Mission.parse("calls voice\ncalls shell").steps.map { it.arg })
        // Android's audio reports (now, or saved during a call) and which way answers first.
        val d = Mission.parse("calls dump policy Telephony|incall\ncalls dumps\ncalls dump 2 call_screen\ncalls way bixby\ncalls dump\ncalls way")
        assertEquals(listOf("line 5: I don't understand \"calls dump\"", "line 6: I don't understand \"calls way\""), d.problems)
        assertEquals(listOf("dump", "dumps", "dump", "way"), d.steps.map { it.arg })
        assertEquals(listOf("policy Telephony|incall", "", "2 call_screen", "bixby"), d.steps.map { it.arg2 })
        // The routing test with no call, the phone-call rule, an app's code strings.
        val rt = Mission.parse("calls route\ncalls way phone on\ncalls dump apk com.example.app incall|music")
        assertEquals(emptyList<String>(), rt.problems)
        assertEquals(listOf("route", "way", "dump"), rt.steps.map { it.arg })
        assertEquals(listOf("", "phone on", "apk com.example.app incall|music"), rt.steps.map { it.arg2 })
        val k = Mission.parse("calls log\ncalls answer Test\ncalls from Mum, Sara\ncalls answer\ncalls dance")
        assertEquals(listOf("line 4: I don't understand \"calls answer\"", "line 5: I don't understand \"calls dance\""), k.problems)
        assertEquals(Mission.Kind.CALLS, k.steps[0].kind); assertEquals("log", k.steps[0].arg)
        assertEquals("answer", k.steps[1].arg); assertEquals("Test", k.steps[1].arg2); assertEquals("Mum, Sara", k.steps[2].arg2)
        val calls = ArrayList<String>()
        val phone = Phone(mapOf("home" to PhoneAgent.Screen("x", emptyList(), 1080, 2316)), "home")
        val io = object : MissionRunner.Io by Clock() {
            override suspend fun upload(what: String, nth: Int): String { calls += "nth $what $nth"; return "ok" }
            override suspend fun uploadNamed(what: String, part: String): String { calls += "named $what $part"; return "ok" }
            override suspend fun listMedia(what: String, n: Int): String { calls += "list $what $n"; return "1. a.mp4" }
        }
        val r = MissionRunner(phone, io).run(Mission.parse("list videos 3\nupload video named Rag\nupload video 2"))
        assertTrue(r.summary, r.finished)
        assertEquals(listOf("list video 3", "named video Rag", "nth video 2"), calls)
    }

    @Test fun dragsAnIconOntoTheHomeScreen() = runBlocking {
        val m = Mission.parse("drag King Ludo to 50% 60%\ndrag nowhere")
        assertEquals(listOf("line 2: I don't understand \"drag nowhere\""), m.problems)
        assertEquals("King Ludo", m.steps[0].arg); assertEquals("0.5,0.6", m.steps[0].arg2)
        val dragged = ArrayList<String>()
        val phone = object : PhoneAgent.Target by Phone(mapOf("apps" to PhoneAgent.Screen("Quickstep", listOf(el(1, "King Ludo", 700)), 1080, 2316)), "apps") {
            override suspend fun drag(x: Int, y: Int, x2: Float, y2: Float): Boolean { dragged += "$x,$y>$x2,$y2"; return true }
        }
        val r = MissionRunner(phone, Clock()).run(Mission.parse("drag King Ludo to 50% 60%"))
        assertTrue(r.summary, r.finished)
        assertEquals(listOf("500,700>0.5,0.6"), dragged)
        assertTrue(r.lines[0].contains("dragged \"King Ludo\""))
    }

    @Test fun neverTapsItsOwnProgressLine() {
        val s = PhoneAgent.Screen("com.xarvis.ai", listOf(el(1, "🟢 On — looking every 30 s. ▶ 3/12: tap Edit", 200), el(2, "Edit", 900)), 1080, 2316)
        assertEquals(900, MissionRunner.find(s, "Edit")!!.y)
        assertNull(MissionRunner.find(PhoneAgent.Screen("x", listOf(el(1, "▶ 34/41: try tap Cancel", 200)), 1080, 2316), "Cancel"))
        assertNull(MissionRunner.find(PhoneAgent.Screen("x", listOf(el(1, "🧹 38/43: try tap Cancel", 200)), 1080, 2316), "Cancel"))
    }

    @Test fun finallyStepsRunAfterAFailure() = runBlocking {
        val m = Mission.parse("tap Connect\ntap Missing\ntap Never reached\nFINALLY:\ntap Connect\nback")
        assertTrue(m.problems.isEmpty())
        assertEquals(listOf(false, false, false, true, true), m.steps.map { it.always })
        val screen = PhoneAgent.Screen("vpn", listOf(el(1, "Connect", 300)), 1080, 2316)
        val phone = Phone(mapOf("home" to screen), "home")
        val r = MissionRunner(phone, Clock()).run(m)
        assertFalse(r.finished)
        assertEquals(listOf("tap Connect", "scroll", "tap Connect", "key back"), phone.did)
        assertTrue(r.lines.any { it.startsWith("4. 🧹✅") })
    }

    @Test fun typeTakesTheLastIntoAndNewLines() {
        val st = Mission.parse("type grief turning into resolve\\nnext line into text box").steps.single()
        assertEquals(Mission.Kind.TYPE, st.kind)
        assertEquals("grief turning into resolve\nnext line", st.arg)
        assertEquals("text box", st.arg2)
    }
}
