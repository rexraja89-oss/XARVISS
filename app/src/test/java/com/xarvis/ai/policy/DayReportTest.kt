package com.xarvis.ai.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class DayReportTest {
    private val now = ZonedDateTime.of(2026, 12, 30, 8, 0, 0, 0, ZoneId.of("Asia/Dubai"))
    private fun t(day: Int, h: Int, m: Int = 0) = now.withDayOfMonth(day).withHour(h).withMinute(m).toInstant().toEpochMilli()

    @Test fun questions() {
        assertEquals(DayReport.Span.TODAY, DayReport.parse("What did you do today?"))
        assertEquals(DayReport.Span.TODAY, DayReport.parse("xarvis, what have you done"))
        assertEquals(DayReport.Span.NIGHT, DayReport.parse("what did you do last night"))
        assertEquals(DayReport.Span.NIGHT, DayReport.parse("what did you do while I was sleeping"))
        assertEquals(DayReport.Span.NIGHT, DayReport.parse("morning report"))
        assertEquals(DayReport.Span.WEEK, DayReport.parse("what did you do this week"))
        assertEquals(DayReport.Span.YESTERDAY, DayReport.parse("show me the work report for yesterday"))
        for (s in listOf("what did you do to my file", "what did you say", "write a work report about painting", "weather report")) assertNull(s, DayReport.parse(s))
    }

    @Test fun onlyWhatTheLogSays() {
        val e = listOf(
            DayReport.Entry(t(29, 20), "Open Maps", "done", null), // before the night
            DayReport.Entry(t(29, 23), "Open Clock", "done", null),
            DayReport.Entry(t(30, 1), "Open Clock", "done", null),
            DayReport.Entry(t(30, 2), "Open Music", "failed", "Music didn't come up."),
            DayReport.Entry(t(30, 3), "Set a timer", "not checked", null),
        )
        val s = DayReport.text(DayReport.Span.NIGHT, e, listOf(DayReport.Task(t(30, 4), "VPN", false, "Stopped at step 1\nmore")), now)
        assertTrue(s, s.startsWith("What I did last night, from the activity log: 2 done, 1 not checked, 1 not done."))
        assertTrue(s, "✗ 2:00 AM Open Music: Music didn't come up." in s && "? 3:00 AM Set a timer" in s)
        assertTrue(s, "✓ 1:00 AM Open Clock (2 times)" in s && "✗ 4:00 AM VPN: Stopped at step 1" in s)
        assertFalse(s, "Maps" in s)
    }

    @Test fun nothingIsSaidPlainly() {
        assertTrue(DayReport.text(DayReport.Span.TODAY, emptyList(), emptyList(), now).startsWith("I did nothing on this phone today"))
    }
}
