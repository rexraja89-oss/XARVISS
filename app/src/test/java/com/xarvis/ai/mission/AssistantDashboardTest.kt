package com.xarvis.ai.mission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantDashboardTest {
    private val ready = AssistantDashboard("nobody", 0, false, "online over Wi-Fi")

    @Test fun connectionIsSeparateFromPermission() {
        assertEquals("Off", ready.line(false, true))
        assertEquals("On · waiting for connection", ready.line(true, false))
        assertEquals("Connected", ready.line(true, true))
        assertEquals("Offline", ready.copy(network = "offline").line(true, true))
        assertEquals("Connected · phone locked", ready.copy(locked = true).line(true, true))
    }

    @Test fun stopAndLeaseExpiry() {
        val lock = DriveLock(holdMs = 60000)
        lock.take("Codex", 1000)
        assertTrue(ready.copy(driver = lock.who(1001)).heading.contains("Codex"))
        assertEquals("Nobody is driving", ready.copy(driver = lock.who(61000)).heading)
        val paused = ready.copy(pausedSeconds = 13, locked = true)
        assertTrue(paused.heading.contains("13s"))
        assertEquals("Paused by STOP", paused.line(true, true))
        assertEquals("Off", paused.line(false, false))
    }
}
