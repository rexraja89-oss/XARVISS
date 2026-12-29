package com.xarvis.ai.memory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileTest {
    @Test fun commands() {
        assertEquals(Profile.Cmd.Show, Profile.parse("show my profile", "2026-12-29"))
        assertEquals(Profile.Cmd.Decision("You approved the blue plane (2026-12-29)"), Profile.parse("note that I approved the blue plane.", "2026-12-29"))
        assertEquals(Profile.Cmd.Decision("You rejected the red one because it looks cheap (d)"), Profile.parse("remember I refused the red one because it looks cheap", "d"))
        for (s in listOf("open my profile picture", "I approved it", "show my photos")) assertNull(s, Profile.parse(s, "d"))
    }

    @Test fun groupsKeepTheNumbersTheOtherCommandsUse() {
        val t = Profile.text(listOf("Your car is white", "You approved the blue plane (d)", "You like short answers"), listOf("Calls" to true, "Calls" to false, "Calls" to true))
        assertTrue(t, "Approved and rejected:\n2. You approved" in t && "How you like answers:\n3. You like" in t && "Everything else:\n1. Your car" in t)
        assertTrue(t, "• Calls: allowed 2×, refused 1×" in t)
        assertTrue(Profile.text(emptyList(), emptyList()).startsWith("I have no facts"))
    }
}
