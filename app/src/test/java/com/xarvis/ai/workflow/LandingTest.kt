package com.xarvis.ai.workflow

import com.xarvis.ai.workflow.Landing.Arrival
import com.xarvis.ai.workflow.Landing.Front
import java.util.Calendar
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** "Open Calculator": XARVIS only says it's open when it sees it in front. */
class LandingTest {
    private val xarvis = Front("XARVIS", "com.xarvis.ai", own = true)
    private val calculator = Front("Calculator", "com.sec.android.app.popupcalculator")
    private val wanted = Landing.Wanted(listOf(calculator.pkg), listOf("Calculator"))

    /** The screens seen one after the other (the last one stays), on a clock of its own. */
    private fun open(vararg screens: Front?, canSee: Boolean = true): StepResult = runBlocking {
        var t = 0L
        var i = 0
        val landed = Landing.watch(
            now = { t }, pause = { t += it }, look = { screens[minOf(i++, screens.lastIndex)] }, isIt = wanted::isIt,
        )
        Landing.report("Calculator", landed, canSee)
    }

    @Test fun openIsSaidWhenItIsSeen() {
        val r = open(xarvis, xarvis, null, calculator)
        assertTrue(r.success); assertFalse(r.unseen)
        assertEquals("Calculator is open.", r.message)
    }

    @Test fun nothingOpened() {
        val r = open(xarvis)
        assertFalse(r.success)
        assertEquals("I tried to open Calculator, but it didn't come up: XARVIS is still in front.", r.message)
    }

    @Test fun theWrongAppIsNamed() {
        val r = open(xarvis, Front("Chrome", "com.android.chrome"))
        assertFalse(r.success)
        assertTrue(r.message.contains("Chrome is in front"))
    }

    @Test fun aPassingScreenDoesNotCount() {
        // Another app for a moment (an ad, a lock), then the right one.
        assertTrue(open(Front("Chrome", "com.android.chrome"), calculator).success)
    }

    @Test fun notSeeingIsNeverCalledOpen() {
        for (r in listOf(open(null), open(xarvis, null), open(Front("", "")), open(null, canSee = false))) {
            assertTrue(r.unseen)
            assertTrue(r.message, r.message.contains("couldn't check"))
            assertFalse(r.message.contains("is open"))
        }
        assertTrue(open(null, canSee = false).message.contains("Hands is off"))
    }

    @Test fun byNameWhereNoPackageIsKnown() {
        assertTrue(wanted.isIt(Front("calculator")))
        assertFalse(wanted.isIt(Front("Calculator Plus")))
        // The same name but another package is another app.
        assertFalse(wanted.isIt(Front("Calculator", "com.fake.calculator")))
        assertFalse(Landing.Wanted(listOf("a.b"), listOf("")).isIt(Front("")))
    }

    /** When an app that comes up after [ms] is seen, on a clock of its own. */
    private fun seenAfter(ms: Long, settle: Long = Landing.QUICK_MS): Long = runBlocking {
        var t = 0L
        val landed = Landing.watch(settle = settle, now = { t }, pause = { t += it }, look = { if (t >= ms) calculator else xarvis }, isIt = wanted::isIt)
        assertEquals(Arrival.THERE, landed.arrival)
        t
    }

    @Test fun aQuickAppIsSeenQuickly() {
        for (ms in listOf(0L, 90L, 310L, 700L)) assertTrue("$ms", seenAfter(ms) - ms <= 40)
        assertTrue(seenAfter(4_000) - 4_000 <= 300) // a slow one is looked for less often, but found
        assertEquals(300L, seenAfter(0, settle = 300))
    }

    @Test fun stopEndsTheLooking() {
        var looks = 0
        val stopped = runCatching {
            runBlocking {
                Landing.watch(pause = { if (looks == 2) throw CancellationException("STOP") }, look = { looks++; xarvis }, isIt = wanted::isIt)
            }
        }
        assertTrue(stopped.exceptionOrNull() is CancellationException)
        assertEquals(2, looks)
    }

    @Test fun alarms() {
        val now = Calendar.getInstance().apply { set(2026, Calendar.DECEMBER, 29, 21, 30, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
        val six = Landing.nextAt(6, 0, now)
        assertEquals(8 * 3_600_000L + 30 * 60_000L, six - now)
        assertEquals(60_000L, Landing.nextAt(21, 31, now) - now)
        assertEquals(24 * 3_600_000L, Landing.nextAt(21, 30, now) - now)
        assertEquals(Arrival.THERE, Landing.alarm(six, six))
        assertEquals(Arrival.ELSEWHERE, Landing.alarm(six, null))
        assertEquals(Arrival.ELSEWHERE, Landing.alarm(six, six + 3_600_000L))
        assertEquals(Arrival.UNSEEN, Landing.alarm(six, six - 3_600_000L))
    }

    /** "Open Calculator, then press play": what really ran when Calculator was asked for and [first] is what came of it. */
    private fun ran(first: StepResult): Pair<List<String>, List<StepResult>> = runBlocking {
        val done = mutableListOf<String>()
        val r = Landing.inOrder(listOf("open Calculator", "press play", "say done"), { it.startsWith("open") }) {
            done += it
            if (it.startsWith("open")) first else StepResult(true, it)
        }
        done to r
    }

    @Test fun theNextStepNeverRunsAfterAnUnseenOrWrongApp() {
        assertEquals(3, ran(open(xarvis, calculator)).first.size) // seen: all three run
        // An unreadable screen, no Hands, the wrong app, nothing came up: only the opening was tried.
        for (r in listOf(open(null), open(null, canSee = false), open(xarvis, Front("Chrome", "com.android.chrome")), open(xarvis))) {
            assertEquals(listOf("open Calculator"), ran(r).first)
            assertFalse(ran(r).second.last().success)
        }
        assertEquals("So I didn't do the rest.", ran(open(null)).second.last().message)
    }

    @Test fun anUnseenLastStepIsLeftAsItIs() = runBlocking {
        val r = Landing.inOrder(listOf("open Calculator"), { true }) { open(null) }
        assertEquals(1, r.size); assertTrue(r[0].unseen)
    }

    /** Hands watched by itself (30 Dec 2026): the same three verdicts from its last look, never a guess. */
    @Test fun verdictFromHandsOwnWatching() {
        val wanted = Landing.Wanted(listOf("com.calc"), listOf("Calculator"))
        assertEquals(Landing.Arrival.THERE, Landing.of(Landing.Front("Calculator", "com.calc"), wanted::isIt).arrival)
        assertEquals(Landing.Arrival.ELSEWHERE, Landing.of(Landing.Front("Chrome", "com.chrome"), wanted::isIt).arrival)
        assertEquals(Landing.Arrival.UNSEEN, Landing.of(Landing.Front("", ""), wanted::isIt).arrival)
        assertEquals(Landing.Arrival.UNSEEN, Landing.of(null, wanted::isIt).arrival)
    }
}
