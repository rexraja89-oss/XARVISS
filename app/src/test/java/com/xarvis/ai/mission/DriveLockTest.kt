package com.xarvis.ai.mission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DriveLockTest {
    @Test fun oneDriverAtATime() {
        val d = DriveLock(holdMs = 60_000)
        val t = 1_000_000L
        assertEquals("nobody", d.who(t))
        assertNull(d.take("Claude", t))
        assertNull(d.take("Claude", t + 5_000)) // its own next command
        val no = d.take("Codex", t + 10_000)!!
        assertTrue(no, no.startsWith("Claude is driving this phone (since "))
        assertTrue(no, no.endsWith("try again in 55 s"))
        assertTrue(d.who(t + 10_000).startsWith("Claude (since "))
        // A command ending renews the hold from then.
        d.keep("Claude", t + 50_000)
        assertTrue(d.take("Codex", t + 100_000)!!.endsWith("try again in 10 s"))
        // It lapses by itself when Claude goes quiet.
        assertNull(d.take("Codex", t + 110_000))
        assertTrue(d.who(t + 110_000).startsWith("Codex"))
        assertTrue(d.take("Claude", t + 111_000)!!.startsWith("Codex is driving"))
    }

    @Test fun givesBackAndStopClears() {
        val d = DriveLock(holdMs = 60_000)
        assertNull(d.take("Codex", 0))
        assertFalse(d.release("Claude")) // not Claude's to give back
        assertTrue(d.take("Claude", 1_000) != null)
        assertTrue(d.release("Codex"))
        assertNull(d.take("Claude", 2_000)) // free at once
        d.keep("Codex", 3_000) // Codex no longer holds it: nothing changes
        assertTrue(d.take("Codex", 4_000)!!.startsWith("Claude is driving"))
        d.clear() // Rex's STOP
        assertEquals("nobody", d.who(5_000))
        assertNull(d.take("Codex", 5_000))
    }
}
