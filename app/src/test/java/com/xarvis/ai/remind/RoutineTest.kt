package com.xarvis.ai.remind

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class RoutineTest {
    private val now = ZonedDateTime.of(2026, 12, 29, 18, 50, 0, 0, ZoneId.of("Asia/Dubai"))
    private fun at(daysAgo: Long, h: Int, m: Int, what: String = "Open Maps") =
        Routine.Did(now.minusDays(daysAgo).withHour(h).withMinute(m).toInstant().toEpochMilli(), what)
    private val four = listOf(at(1, 19, 0), at(2, 19, 10), at(3, 18, 55), at(5, 19, 5))

    @Test fun fourDaysAreAHabitThreeAreNot() {
        assertEquals("Open Maps", Routine.due(four, emptySet(), now)!!.action)
        assertNull(Routine.due(four.drop(1), emptySet(), now))
        assertNull("several times on one day is one day", Routine.due(four.take(3) + at(1, 19, 1), emptySet(), now))
        assertNull("far apart", Routine.due(listOf(at(1, 9, 0), at(2, 19, 10), at(3, 13, 0), at(5, 22, 0)), emptySet(), now))
    }

    @Test fun notWhenDoneDismissedEarlyOrLate() {
        assertNull(Routine.due(four + at(0, 18, 0), emptySet(), now))
        assertNull(Routine.due(four, setOf("Open Maps"), now))
        assertNull(Routine.due(four, emptySet(), now.withHour(12)))
        assertNull(Routine.due(four, emptySet(), now.withHour(20)))
    }

    @Test fun callsAndSettingsAreNeverSuggested() =
        assertNull(Routine.due(four.map { it.copy(action = "Call Someone") }, emptySet(), now))

    @Test fun itSaysWhy() = assertTrue(Routine.why(Routine.due(four, emptySet(), now)!!).contains("on 4 of the 7 days before"))

    @Test fun commands() {
        assertEquals(Routine.Cmd.On, Routine.parse("suggest things for me"))
        assertEquals(Routine.Cmd.Off, Routine.parse("Xarvis, stop suggestions."))
        assertEquals(Routine.Cmd.Off, Routine.parse("turn suggestions off"))
        assertEquals(Routine.Cmd.Dismiss, Routine.parse("don't suggest that again"))
        assertEquals(Routine.Cmd.Why, Routine.parse("why did you suggest that?"))
        assertNull(Routine.parse("suggest a good movie"))
        assertNull(Routine.parse("don't suggest a movie"))
    }
}
