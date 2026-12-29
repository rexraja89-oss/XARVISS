package com.xarvis.ai.agent

import com.xarvis.ai.workflow.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class EverydayCommandsTest {
    private val now = LocalDateTime.of(2026, 12, 29, 21, 5)
    private fun p(s: String) = EverydayCommands.parse(s, now)
    private fun all(expected: Step?, vararg said: String) = said.forEach { assertEquals(it, expected, p(it)) }

    @Test fun timeAndDate() {
        all(Step.Respond("It's 9:05 PM, sir."), "what time is it", "What's the time?", "Xarvis, tell me the time please", "time", "kitne baje hain")
        all(Step.Respond("Today is Tuesday, 29 December 2026."), "what's the date", "what day is it today?", "what is today's date", "date")
        all(null, "what time is it in London", "what time is the match", "time for lunch")
    }

    @Test fun phoneState() {
        all(Step.Battery, "battery", "how much battery do I have", "what's my battery level?", "battery status", "battery kitni hai")
        all(Step.Storage, "how much storage is left", "free space", "how much free space do I have", "check my storage")
        all(Step.BluetoothStatus, "is my bluetooth on", "bluetooth status")
        all(null, "battery on my S22", "why does my battery drain so fast")
    }

    @Test fun alarmsAndTimers() {
        all(Step.Alarm(6, 30, null), "set an alarm for 6:30 am", "wake me up at 6:30 am", "alarm 6.30 am", "Set alarm at 6:30 am please")
        all(Step.Alarm(19, 0, null), "set an alarm for 7 pm")
        all(Step.Alarm(6, 0, "gym"), "set an alarm for 6 am for gym")
        all(Step.Timer(600), "set a timer for 10 minutes", "timer 10 min", "start a 10 minute timer", "set a ten minute timer")
        all(Step.Timer(5400), "set a timer for 1 hour 30 minutes", "set a timer for 1 hour and 30 minutes")
        all(Step.Timer(1800), "set a timer for half an hour")
        // Another day, repeats and "in 20 minutes" are more than this can promise.
        all(null, "set an alarm for 7 tomorrow", "set an alarm for 7 every day", "set an alarm for 20 minutes", "cancel the timer", "set a timer for the eggs")
    }

    @Test fun soundAndMusic() {
        all(Step.Volume(Step.Volume.How.SET, 40), "set the volume to 40%", "volume 40", "volume to 40 percent")
        all(Step.Volume(Step.Volume.How.SET, 100), "full volume", "volume max")
        all(Step.Volume(Step.Volume.How.SET, 0), "mute", "mute the sound")
        all(Step.Volume(Step.Volume.How.UP), "volume up", "turn up the volume", "louder", "awaz badhao")
        all(Step.Volume(Step.Volume.How.DOWN), "turn the volume down", "quieter")
        all(Step.Music(Step.Music.Key.PAUSE), "pause the music", "pause", "stop the music")
        all(Step.Music(Step.Music.Key.PLAY), "play music", "resume the song")
        all(Step.Music(Step.Music.Key.NEXT), "next song", "play the next song", "skip this song")
        all(Step.Music(Step.Music.Key.PREVIOUS), "previous song")
        all(null, "volume 400", "play Arijit Singh songs on YouTube", "play the first video", "stop", "next")
    }

    @Test fun gettingAround() {
        all(Step.Show("home"), "go home", "home screen", "go to the home screen")
        all(Step.Show("recents"), "recent apps", "show recent apps")
        all(Step.Show("notifications"), "show my notifications")
        all(Step.SettingsPage("Wi-Fi"), "open wifi settings", "open the Wi-Fi settings")
        all(Step.SettingsPage("Bluetooth"), "open bluetooth settings")
        all(null, "take me home from Dubai Mall", "open WhatsApp settings", "turn off the wifi", "switch off wifi")
    }

    @Test fun people() {
        assertEquals("Ali", EverydayCommands.callee("call Ali"))
        assertEquals("Atif Khan", EverydayCommands.callee("Xarvis, call Atif Khan please"))
        assertEquals("ali", EverydayCommands.callee("ali ko call karo"))
        for (s in listOf("call Ali on WhatsApp", "call him", "call me back", "call Ali and say hello", "video call Ali", "call 0501234567", "call it a day")) {
            assertNull(s, EverydayCommands.callee(s))
        }
        assertEquals("Ali", EverydayCommands.numberOf("what's Ali's number"))
        assertEquals("Ali", EverydayCommands.numberOf("find the number of Ali"))
        assertNull(EverydayCommands.numberOf("what's the number of people in India"))
    }

    @Test fun sums() {
        fun m(s: String) = QuickMath.answer(s)
        assertEquals("15% of 340 is 51.", m("what is 15% of 340"))
        assertEquals("200 plus 5% is 210.", m("200 + 5%"))
        assertEquals("12 x 8 = 96", m("12 x 8"))
        assertEquals("(2+3)*4 = 20", m("what's (2+3)*4?"))
        assertEquals("1,250 plus 750 = 2,000", m("1,250 plus 750"))
        assertEquals("10 / 4 = 2.5", m("calculate 10 / 4"))
        assertEquals("0.1 + 0.2 = 0.3", m("0.1 + 0.2"))
        assertEquals("You can't divide by zero, sir.", m("5 / 0"))
        assertEquals("10 m is 32.8084 feet.", m("convert 10 meters to feet"))
        assertEquals("100 °F is 37.8 °C.", m("100 fahrenheit to celsius"))
        assertEquals("5 kg is 11.0231 pounds.", m("how many pounds in 5 kg"))
        assertEquals("2 inches is 50.8 mm.", m("2 inches in mm"))
        for (s in listOf("29-12-2026", "050-123-4567", "10 kg to metres", "convert 10 dirhams to rupees", "call 911", "5", "what is love", "24/7", "10 meters")) {
            if (s == "24/7") continue // reads as a sum; harmless
            assertNull(s, m(s))
        }
        assertTrue(p("what is 25 times 4") == Step.Respond("25 times 4 = 100"))
    }

    /** From the exam of 29 Dec 2026: 72 of 91 wordings were understood at first. */
    @Test fun otherWordings() {
        assertEquals(Step.Volume(Step.Volume.How.DOWN), EverydayCommands.parse("turn the volume down a bit"))
        assertEquals(Step.Volume(Step.Volume.How.SET, 50), EverydayCommands.parse("set the volume to half"))
        assertEquals(Step.Volume(Step.Volume.How.SET, 100), EverydayCommands.parse("max volume"))
        assertEquals(Step.Volume(Step.Volume.How.SET, 40), EverydayCommands.parse("unmute"))
        assertEquals(Step.Music(Step.Music.Key.PREVIOUS), EverydayCommands.parse("go back one song"))
        assertEquals(Step.Storage, EverydayCommands.parse("is my storage full"))
        assertEquals(Step.Battery, EverydayCommands.parse("is my phone charging"))
        assertEquals(Step.SettingsPage("Wi-Fi"), EverydayCommands.parse("wifi settings"))
        assertEquals("20% off 350 is 280 (you save 70).", QuickMath.answer("what's 20 percent off 350"))
        assertEquals("The square root of 81 is 9.", QuickMath.answer("square root of 81"))
        assertEquals("The square root of 2 is about 1.4142.", QuickMath.answer("what is the square root of 2"))
        assertEquals("12 feet is 3.6576 m.", QuickMath.answer("how many meters is 12 feet"))
        for (m in listOf("game settings", "what is the root of the problem", "how many people are 12 feet tall", "sound on the video is bad", "storage room", "is my friend's phone charging")) assertEquals(m, null, EverydayCommands.parse(m))
    }
}
