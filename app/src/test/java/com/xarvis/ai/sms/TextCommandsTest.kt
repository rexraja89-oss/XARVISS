package com.xarvis.ai.sms

import com.xarvis.ai.sms.TextCommands.Job
import com.xarvis.ai.sms.TextCommands.Read
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextCommandsTest {
    private val app = "com.samsung.android.messaging"
    private val mine = "+971 50 000 1234"
    private val word = TextCommands.hash("mango77")
    private fun read(text: String, from: String = "+971500001234", pkg: String = app) = TextCommands.read(pkg, from, text, mine, word)

    @Test fun theFiveJobs() {
        assertEquals(Read.Do(Job.WIFI_ON), read("XARVIS mango77 wifi on"))
        assertEquals(Read.Do(Job.WIFI_ON), read("Xarvis Mango77 turn on wi-fi."))
        assertEquals(Read.Do(Job.WHERE), read("xarvis, mango77 where are you?"))
        assertEquals(Read.Do(Job.BATTERY), read("XARVIS mango77 battery"))
        assertEquals(Read.Do(Job.RING), read("XARVIS mango77 ring loudly"))
        assertEquals(Read.Do(Job.RING_STOP), read("XARVIS mango77 stop ringing"))
        assertEquals(Read.Do(Job.REMIND, "remind me to call Atiq at 6 pm"), read("XARVIS mango77 remind me to call Atiq at 6 pm"))
    }

    @Test fun strangersGetSilenceEvenWithTheWord() {
        assertEquals(Read.NotForMe, read("XARVIS mango77 battery", from = "+971509999999"))
        assertEquals(Read.NotForMe, read("XARVIS mango77 battery", from = "Atif"))
        assertEquals(Read.NotForMe, read("XARVIS mango77 battery", pkg = "com.whatsapp"))
        assertEquals(Read.NotForMe, read("Hello, call me"))
    }

    @Test fun theWordIsNeeded() {
        assertEquals(Read.WrongWord, read("XARVIS battery"))
        assertEquals(Read.WrongWord, read("XARVIS mango78 battery"))
        assertEquals(Read.NotForMe, TextCommands.read(app, "+971500001234", "XARVIS mango77 battery", mine, ""))
        assertEquals(Read.NotForMe, TextCommands.read(app, "+971500001234", "XARVIS mango77 battery", "", word))
    }

    @Test fun nothingDangerousIsEverAJob() {
        for (t in listOf("send 500 to Atif", "unlock", "read my messages", "open bank", "what is my otp", "delete photos", "wifi off", "call Atif"))
            assertEquals(t, Read.Unknown, read("XARVIS mango77 $t"))
    }

    @Test fun senders() {
        assertTrue(TextCommands.sameSender("050 000 1234", mine))
        assertFalse(TextCommands.sameSender("1234", "1234"))
        assertTrue(TextCommands.sameSender("Rex G-Tab", "rex g-tab"))
        assertFalse(TextCommands.sameSender("Bank 500001234", mine))
        val two = "+971 50 000 1234, +91 98000 05678, Rex S22"
        for (s in listOf("0500001234", "+919800005678", "rex s22")) assertTrue(s, TextCommands.sameSender(s, two))
        for (s in listOf("+971509999999", "", "Rex")) assertFalse(s, TextCommands.sameSender(s, two))
        assertTrue(TextCommands.sameSender("Raja, Rex  S22", "+971500001234,Raja  Rex S22"))
        assertFalse(TextCommands.sameSender("", " , "))
    }

    @Test fun repliesAreOnePlainMessageAndNeverACommand() {
        assertEquals("Battery 92 % - charging", TextCommands.reply("🔋 Battery 92 % – charging"))
        assertEquals(155, TextCommands.reply("a".repeat(400)).length)
        assertEquals(Read.NotForMe, read(TextCommands.reply("Battery 92 percent")))
    }

    @Test fun limits() {
        val c = TextCommands.Count(5, 10, 5)
        assertFalse(c.on(5).mayReply)
        assertTrue(c.on(5).blocked)
        assertTrue(c.on(6).mayReply)
        assertFalse(c.on(6).blocked)
    }

    @Test fun words() {
        assertNull(TextCommands.wordProblem("mango77"))
        for (w in listOf("abc", "two words", "xarvis")) assertNotNull(TextCommands.wordProblem(w))
    }
}
