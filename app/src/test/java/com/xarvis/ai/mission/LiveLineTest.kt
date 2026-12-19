package com.xarvis.ai.mission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveLineTest {
    @Test fun sealsAndOpens() {
        val key = LiveLine.newKey()
        val sealed = LiveLine.seal(key, "tap Wi-Fi")
        assertEquals("tap Wi-Fi", LiveLine.open(key, sealed))
        assertNull(LiveLine.open(LiveLine.newKey(), sealed)) // another key: nothing
        val bent = sealed.copyOf().also { it[20] = (if (it[20] == 'A'.code.toByte()) 'B' else 'A').code.toByte() }
        assertNull(LiveLine.open(key, bent)) // changed on the way: nothing
        assertNull(LiveLine.open(key, "hello".toByteArray()))
    }

    @Test fun takesEachFreshCommandOnce() {
        val g = LiveLine.Guard()
        val now = 1_000_000_000L
        val cmd = """{"id":"a1","t":$now,"do":"tap Wi-Fi\nread"}"""
        assertNotNull(g.accept(cmd, now + 500))
        assertNull(g.accept(cmd, now + 600)) // the same again: replayed
        assertNull(g.accept("""{"id":"a2","t":$now,"do":"read"}""", now + LiveLine.WINDOW_MS + 1)) // too old
        assertNull(g.accept("""{"id":"a3","t":$now,"do":""}""", now))
        assertEquals("read", g.accept("""{"id":"a4","t":$now,"do":"read","shots":false}""", now)!!.steps)
    }

    @Test fun leavesTheScreenOutWhenAsked() {
        val g = LiveLine.Guard()
        val now = 1_000_000_000L
        assertTrue(g.accept("""{"id":"b1","t":$now,"do":"tap OK"}""", now)!!.screen) // older senders: as before
        assertFalse(g.accept("""{"id":"b2","t":$now,"do":"tap OK","screen":false}""", now)!!.screen)
    }
}
