package com.xarvis.ai.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeedTest {
    @Test fun middleAndSlowEnd() {
        Speed.clear()
        assertEquals("none since XARVIS started · opening or switching something: none since XARVIS started", Speed.report())
        for (i in 1L..100L) Speed.add(i)
        assertEquals("100 since XARVIS started, middle 51 ms, 95 of 100 within 95 ms, slowest 100 ms, first 1 ms · opening or switching something: none since XARVIS started", Speed.report())
        Speed.clear(); Speed.add(900, job = true)
        assertEquals("none since XARVIS started · opening or switching something: 1 since XARVIS started, middle 900 ms, 95 of 100 within 900 ms, slowest 900 ms, first 900 ms", Speed.report())
        Speed.clear(); Speed.opened(20, 180, 4)
        assertEquals("none since XARVIS started · opening or switching something: none since XARVIS started (last app: asked in 20 ms, seen after 180 ms, 4 looks)", Speed.report())
        Speed.clear()
    }
}
