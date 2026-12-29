package com.xarvis.ai.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class SpeedTest {
    @Test fun middleAndSlowEnd() {
        Speed.clear()
        assertEquals("none since XARVIS started", Speed.report())
        for (i in 1L..100L) Speed.add(i)
        assertEquals("100 since XARVIS started, middle 51 ms, 95 of 100 within 95 ms, slowest 100 ms, first 1 ms", Speed.report())
        Speed.clear(); Speed.add(7)
        assertEquals("1 since XARVIS started, middle 7 ms, 95 of 100 within 7 ms, slowest 7 ms, first 7 ms", Speed.report())
        Speed.clear()
    }
}
