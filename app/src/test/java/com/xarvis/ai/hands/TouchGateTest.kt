package com.xarvis.ai.hands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchGateTest {
    private fun acts(out: List<TouchGate.Out>) = out.map { it.action }

    @Test
    fun aTapSendsDownAndUpTogetherWhereItStarted() {
        val g = TouchGate(slop = 10f)
        assertTrue(g.down(100f, 100f, 0.5, 0.5, 0).isEmpty())
        assertTrue(g.move(104f, 103f, 0.51, 0.51).isEmpty()) // a wobble, not a scroll
        val out = g.up(0.51, 0.51)
        assertEquals(listOf("down", "up"), acts(out))
        assertEquals(0.5, out[1].x, 0.0)
    }

    @Test
    fun aScrollSendsDownAndTheMoveAtOnce() {
        val g = TouchGate(slop = 10f)
        g.down(100f, 300f, 0.5, 0.6, 0)
        val first = g.move(100f, 250f, 0.5, 0.5)
        assertEquals(listOf("down", "move"), acts(first))
        assertEquals(0.6, first[0].y, 0.0) // down where the finger started
        assertEquals(listOf("move"), acts(g.move(100f, 200f, 0.5, 0.4)))
        assertTrue(g.hold(10_000).isEmpty()) // already moving: no long-press
        assertEquals(listOf("up"), acts(g.up(0.5, 0.4)))
    }

    @Test
    fun aHeldFingerIsALongPress() {
        val g = TouchGate(slop = 10f, holdMs = 400)
        g.down(50f, 50f, 0.2, 0.2, 1_000)
        assertTrue(g.hold(1_200).isEmpty())
        assertEquals(listOf("down"), acts(g.hold(1_400)))
        assertTrue(g.hold(1_800).isEmpty()) // only once
        assertEquals(listOf("up"), acts(g.up(0.2, 0.2)))
    }

    @Test
    fun nothingAfterTheTouchEnds() {
        val g = TouchGate(slop = 10f)
        g.down(0f, 0f, 0.0, 0.0, 0)
        g.up(0.0, 0.0)
        assertTrue(g.move(50f, 50f, 0.3, 0.3).isEmpty())
        assertTrue(g.up(0.3, 0.3).isEmpty())
    }
}
