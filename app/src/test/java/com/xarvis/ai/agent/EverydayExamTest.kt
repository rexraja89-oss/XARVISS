package com.xarvis.ai.agent

import com.xarvis.ai.agent.EverydayExam.Cmd
import com.xarvis.ai.agent.EverydayExam.Row
import com.xarvis.ai.agent.EverydayExam.Verdict
import com.xarvis.ai.memory.MemoryCommands
import com.xarvis.ai.workflow.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalTime

class EverydayExamTest {
    @Test fun words() {
        for (t in listOf("offline check", "Run the offline test", "xarvis, test yourself without internet", "Do an offline check.")) assertEquals(t, Cmd.OFFLINE, EverydayExam.parse(t))
        for (t in listOf("everyday check", "check your everyday commands", "Start the everyday test!")) assertEquals(t, Cmd.CHECK, EverydayExam.parse(t))
        for (t in listOf("show me the last offline check", "last everyday check", "show the last everyday check report")) assertEquals(t, Cmd.LAST, EverydayExam.parse(t))
        for (t in listOf("check my email", "is my S22 offline", "check", "test the camera", "offline")) assertNull(t, EverydayExam.parse(t))
    }

    /** Every sentence the check says must be one XARVIS understands without a brain. */
    @Test fun saysOnlyWhatIsUnderstood() {
        for (t in listOf(
            "what time is it", "what is the date", "how much battery", "how much storage is left", "bluetooth status", "what is 17 times 23", "15% of 240",
            "10 km in miles", "set the volume to 40%", "volume up", "volume down", "mute", "pause the music", "open display settings", "show my notifications", "go home",
            "play the music", "pause the song", "next song", "previous song",
        )) assertNotNull(t, EverydayCommands.parse(t))
        assertEquals("391", Regex("391").find((EverydayCommands.parse("what is 17 times 23") as Step.Respond).text)?.value)
        assertTrue(EverydayExam.near((EverydayCommands.parse("15% of 240") as Step.Respond).text, 36.0, 0.001))
        assertTrue(EverydayExam.near((EverydayCommands.parse("10 km in miles") as Step.Respond).text, 6.21, 0.02))
        assertTrue(MemoryCommands.parse("remember my zebra test kite is orange") is MemoryCommands.Cmd.Remember)
        assertTrue(MemoryCommands.parse("what do you remember") is MemoryCommands.Cmd.List)
        val c = MemoryCommands.parse("correct memory about zebra test kite to my zebra test kite is green") as MemoryCommands.Cmd.Correct
        assertEquals("zebra test kite", c.words)
        assertEquals("my zebra test kite is green", c.fact)
        assertTrue(MemoryCommands.parse("forget about my zebra test kite") is MemoryCommands.Cmd.Forget)
        assertTrue(RemindCommands.parse("remind me to fold the zebra test kite tomorrow at 11:47 pm") is Step.Remind)
        assertTrue(RemindCommands.parse("my reminders") is Step.ListReminders)
        assertEquals("zebra test kite", (RemindCommands.parse("cancel the zebra test kite reminder") as Step.CancelReminders).query)
        assertTrue(TorchCommand.parse("turn on the flashlight") == true && TorchCommand.parse("turn off the flashlight") == false)
        assertEquals("Calculator", OpenCommand.parse("open Calculator"))
        assertEquals(Step.Alarm(6, 45, null), EverydayCommands.parse("set an alarm for 6:45 am"))
        assertEquals(Step.Alarm(22, 15, null), EverydayCommands.parse("wake me up at 10:15 pm"))
        assertEquals(Step.Timer(420), EverydayCommands.parse("set a timer for 7 minutes"))
        assertEquals(Step.Timer(5400), EverydayCommands.parse("set a timer for 1 hour 30 minutes"))
        assertEquals("Zebra Test Kite", EverydayCommands.callee("call Zebra Test Kite"))
    }

    @Test fun aClaimAloneNeverPasses() {
        assertEquals(Verdict.PASS, EverydayExam.judge(claimed = true, seen = true).first)
        assertEquals(Verdict.FAIL, EverydayExam.judge(claimed = true, seen = false).first)
        assertEquals(Verdict.FAIL, EverydayExam.judge(claimed = false, seen = true).first)
        assertEquals(Verdict.FAIL, EverydayExam.judge(claimed = false, seen = false).first)
        assertEquals(Verdict.UNSEEN, EverydayExam.judge(claimed = true, seen = null).first)
    }

    @Test fun readsAnswers() {
        assertTrue(EverydayExam.rightTime("It's 2:05 PM, sir.", LocalTime.of(14, 5, 3)))
        assertTrue(EverydayExam.rightTime("It's 1:59 PM, sir.", LocalTime.of(14, 0, 0)))
        assertFalse(EverydayExam.rightTime("It's 12:05 PM, sir.", LocalTime.of(14, 5)))
        assertTrue(EverydayExam.near("Battery: 81%, charging", 80.0, 1.0))
        assertFalse(EverydayExam.near("Battery: 81%", 60.0, 1.0))
    }

    @Test fun leftOutAndOnlineAreNeverCountedAsOfflinePasses() {
        val rows = listOf(
            Row("what time is it", Verdict.PASS, "", 5, offline = true), Row("mute", Verdict.PASS, "", 200, offline = false),
            Row("open Clock", Verdict.UNSEEN, "I couldn't look at the result", 400, offline = true),
        ) + EverydayExam.LEFT_OUT
        assertEquals("1 of 1 passed, 1 of 1 without internet, middle 5 ms, slowest 5 ms", EverydayExam.summary(rows.take(1)))
        assertEquals("2 of 3 passed, 2 of 3 without internet, middle 200 ms, slowest 400 ms", EverydayExam.summary(rows))
        val text = EverydayExam.report(rows, "Offline check")
        assertTrue(text, "✅ mute · 200 ms · online" in text && "➖ someone's number — it would show a real contact" in text)
    }

    @Test fun rehearsedIsCountedApart() {
        val rows = listOf(Row("mute", Verdict.PASS, "", 200), Row("set an alarm for 6:45 am", Verdict.PASS, "", 9, rehearsed = true), Row("call Zebra Test Kite", Verdict.FAIL, "x", 9, rehearsed = true))
        assertEquals("1 of 1 passed, 0 of 1 without internet, middle 200 ms, slowest 200 ms, rehearsed 1 of 2", EverydayExam.summary(rows))
        assertTrue("✅ set an alarm for 6:45 am · 9 ms · online · rehearsed" in EverydayExam.report(rows, "x"))
    }
}
