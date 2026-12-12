package com.xarvis.ai.calls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeeperLogicTest {
    private val watched = listOf("Sara", "Mum")

    @Test fun recognisesIncomingCallsFromWatchedPeopleOnEachApp() {
        assertEquals(KeeperLogic.Ring("imo", "Sara", false), KeeperLogic.ring("com.imo.android.imoim", "Sara", "Incoming voice call", "call", watched))
        assertEquals(KeeperLogic.Ring("WhatsApp", "Mum", false), KeeperLogic.ring("com.whatsapp", "Mum", "Incoming voice call", "call", watched))
        assertEquals(KeeperLogic.Ring("phone", "Mum", false), KeeperLogic.ring("com.samsung.android.incallui", "Mum", "Incoming call", "call", watched))
        assertEquals("Sara", KeeperLogic.ring("com.whatsapp", "sara ❤", "", "call", watched)?.name) // category alone, emoji in the name
        assertEquals(true, KeeperLogic.ring("com.imo.android.imoim", "Missed call", "Sara", null, watched)?.missed)
    }

    @Test fun ignoresOtherPeopleAppsAndOwnCalls() {
        assertNull(KeeperLogic.ring("com.whatsapp", "Atiq", "Incoming voice call", "call", watched))
        assertNull(KeeperLogic.ring("com.whatsapp", "Sara", "Hi, how are you?", "msg", watched)) // a chat message
        assertNull(KeeperLogic.ring("com.facebook.orca", "Sara", "Incoming call", "msg", watched)) // another app, not a call notification
        assertNull(KeeperLogic.ring("com.whatsapp", "Sara", "Ongoing voice call", "call", watched))
        assertNull(KeeperLogic.ring("com.whatsapp", "Sara", "Calling…", "call", watched)) // Rex calling her
        assertNull(KeeperLogic.ring("com.whatsapp", "Sarakhan", "Incoming voice call", "call", watched)) // whole word only
    }

    @Test fun recognisesSamsungsRingingScreen() {
        val screen = "Sara Mobile 050 123 4567 Answer Decline Send message"
        assertEquals(KeeperLogic.Ring("phone", "Sara", false), KeeperLogic.ringingScreen("com.samsung.android.incallui", screen, watched))
        assertNull(KeeperLogic.ringingScreen("com.samsung.android.incallui", "Sara 00:12 End call Speaker Mute", watched)) // already talking
        assertNull(KeeperLogic.ringingScreen("com.samsung.android.incallui", "Atiq Answer Decline", watched))
        assertNull(KeeperLogic.ringingScreen("com.whatsapp", "Sara Answer Decline", watched)) // WhatsApp's chats aren't call screens
        assertEquals("com.example.voip", KeeperLogic.ring("com.example.voip", "Mum", "Incoming call", "call", watched)?.app) // any app's call notification
    }

    @Test fun knowsARingingScreen() {
        assertTrue(KeeperLogic.looksRinging("Incoming call My Etisalat 2nd Non Cam United Arab Emirates Bixby text call"))
        assertFalse(KeeperLogic.looksRinging("00:12 My Etisalat 2nd Non Cam End call Speaker Mute Keypad"))
    }

    @Test fun countsSeparateRingsInTenMinutes() {
        val k = KeeperLogic.Counter()
        assertEquals(1, k.add("Sara", 0))
        assertEquals(1, k.add("Sara", 5_000)) // same ring (update, then "missed")
        assertEquals(2, k.add("Sara", 60_000))
        assertEquals(1, k.add("Mum", 70_000)) // each person counts alone
        assertEquals(3, k.add("sara", 120_000))
        assertEquals(1, k.add("Sara", 120_000 + 11 * 60_000L)) // the old ones left the window
    }

    @Test fun aLongRingIsOneCall() {
        // The phone test of 12 Dec: ring reports every 1.5 s for 30 s, "missed", a pause, the next call.
        val k = KeeperLogic.Counter()
        var t = 0L
        while (t <= 30_000) { assertEquals(1, k.add("Sara", t)); t += 1_500 }
        assertEquals(1, k.add("Sara", 31_000, missed = true))
        assertEquals(2, k.add("Sara", 41_000))
        t = 41_000; while (t <= 72_000) { assertEquals(2, k.add("Sara", t)); t += 1_500 }
        assertEquals(2, k.add("Sara", 73_000, missed = true))
        assertEquals(3, k.add("Sara", 80_000))
        // A call only seen as "missed" notices (screen never seen) still counts each one.
        val m = KeeperLogic.Counter()
        assertEquals(1, m.add("Mum", 0, missed = true)); assertEquals(2, m.add("Mum", 50_000, missed = true))
        // imo: one "incoming" notice, "missed" 45 s later = one call.
        val i = KeeperLogic.Counter()
        assertEquals(1, i.add("Mum", 0)); assertEquals(1, i.add("Mum", 45_000, missed = true))
    }

    @Test fun findsTheAnswerButton() {
        assertTrue(KeeperLogic.isAnswerAction("Answer")); assertTrue(KeeperLogic.isAnswerAction("ACCEPT"))
        assertTrue(KeeperLogic.isAnswerAction("Answer as audio"))
        assertFalse(KeeperLogic.isAnswerAction("Decline")); assertFalse(KeeperLogic.isAnswerAction("Reject"))
        assertFalse(KeeperLogic.isAnswerAction("Reply"))
    }

    @Test fun readsTheBrainsTurn() {
        val t = KeeperLogic.parseTurn("```json\n{\"say\": \"ठीक है\", \"intent\": \"Emergency\", \"message\": \"Mother is unwell\"}\n```")
        assertEquals("emergency", t.intent); assertEquals("ठीक है", t.say); assertEquals("Mother is unwell", t.message)
        assertEquals("talk", KeeperLogic.parseTurn("{\"say\":\"हाँ\",\"intent\":\"dance\"}").intent)
        assertEquals("kya woh theek hain", KeeperLogic.parseTurn("{\"heard\":\"kya woh theek hain\",\"say\":\"जी हाँ\",\"intent\":\"talk\"}").heard)
        assertEquals(KeeperLogic.Turn("just words", "talk", ""), KeeperLogic.parseTurn("just words"))
    }

    @Test fun parsesPeopleAndCommands() {
        assertEquals(listOf(KeeperLogic.Person("Sara", "सारा जी"), KeeperLogic.Person("Mum", "Mum")), KeeperLogic.people("Sara=सारा जी and Mum"))
        assertEquals(KeeperLogic.Cmd.Watch("Sara and Mum"), KeeperLogic.parseCommand("Answer calls from Sara and Mum"))
        assertEquals(KeeperLogic.Cmd.Off, KeeperLogic.parseCommand("stop answering calls"))
        assertEquals(KeeperLogic.Cmd.Status, KeeperLogic.parseCommand("call keeper"))
        assertEquals(KeeperLogic.Cmd.Messages, KeeperLogic.parseCommand("call messages"))
        assertNull(KeeperLogic.parseCommand("call Sara"))
        assertTrue(KeeperLogic.greeting("सारा जी").startsWith("अस्सलाम-ओ-अलैकुम सारा जी"))
    }

    @Test fun speaksInRomanLettersWhenNoHindiVoice() {
        assertEquals("Mam", KeeperLogic.roman("मैम"))
        assertEquals("Ammaa", KeeperLogic.roman("अम्मा"))
        assertEquals("Saaraa ji", KeeperLogic.roman("सारा जी"))
        assertEquals("Mum", KeeperLogic.roman("Mum"))
        assertEquals("Namaste", KeeperLogic.roman("नमस्ते"))
        val r = KeeperLogic.Lines("मैम", roman = true)
        assertTrue(r.greeting.startsWith("Assalam-o-Alaikum Mam. Main Rex ka assistant XARVIS"))
        assertTrue(r.greeting.none { it in '\u0900'..'\u097F' })
        assertTrue(KeeperLogic.Lines("मैम", roman = false).greeting.contains("मैम"))
        assertTrue(KeeperLogic.systemPrompt("Sara", "मैम", roman = true).contains("Roman letters"))
        assertTrue(KeeperLogic.systemPrompt("Sara", "मैम", roman = true).contains("\"Mam\""))
    }

    @Test fun picksFastModelsForACall() {
        val models = listOf("gemini-2.5-pro", "gemini-2.5-flash", "gemini-2.5-flash-preview-tts", "gemini-2.0-flash",
            "gemini-2.5-flash-lite", "gemini-2.0-flash-exp-image-generation", "gemini-2.5-flash-native-audio-dialog", "gemma-3-27b-it")
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-2.5-flash-lite"), KeeperLogic.callModels(models, null))
        // 3.x flash comes after 2.x: its thinking can't be switched off.
        assertEquals(listOf("gemini-2.5-flash", "gemini-2.5-flash-lite", "gemini-3.6-flash"),
            KeeperLogic.callModels(listOf("gemini-3.6-flash", "gemini-2.5-flash", "gemini-2.5-flash-lite"), null))
        assertEquals(listOf<Short>(150, -50), KeeperLogic.halve(shortArrayOf(100, 200, -100, 0, 7)).toList())
        assertEquals("gemini-2.5-flash-lite", KeeperLogic.callModels(models, "gemini-2.5-flash-lite").first())
        assertEquals("gemini-2.5-flash", KeeperLogic.callModels(listOf("gemini-2.5-pro"), null).first()) // nothing fast listed: defaults
    }

    /** A voice-like test sound: a [hz] pulse train (rich in harmonics, like a voice) for [ms]. */
    private fun voice(hz: Double, rate: Int, ms: Int): ShortArray = ShortArray(rate * ms / 1000) { i ->
        val t = i.toDouble() / rate
        var v = 0.0
        for (h in 1..8) v += kotlin.math.sin(2 * Math.PI * hz * h * t) / h
        (v * 6000).toInt().coerceIn(-32000, 32000).toShort()
    }

    private fun wavOf(pcm: ShortArray, rate: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun i32(v: Int) { out.write(v and 0xff); out.write(v shr 8 and 0xff); out.write(v shr 16 and 0xff); out.write(v shr 24 and 0xff) }
        fun i16(v: Int) { out.write(v and 0xff); out.write(v shr 8 and 0xff) }
        out.write("RIFF".toByteArray()); i32(36 + pcm.size * 2); out.write("WAVEfmt ".toByteArray())
        i32(16); i16(1); i16(1); i32(rate); i32(rate * 2); i16(2); i16(16)
        out.write("data".toByteArray()); i32(pcm.size * 2); pcm.forEach { i16(it.toInt()) }
        return out.toByteArray()
    }

    @Test fun tellsADeepVoiceFromAHighOne() {
        val man = KeeperLogic.pitch(voice(115.0, 24_000, 800), 24_000)
        val woman = KeeperLogic.pitch(voice(215.0, 24_000, 800), 24_000)
        assertTrue("man $man", man in 105..125)
        assertTrue("woman $woman", woman in 200..230)
        assertEquals(0, KeeperLogic.pitch(ShortArray(24_000), 24_000)) // silence
        val (pcm, rate) = KeeperLogic.wavPcm(wavOf(voice(140.0, 22_050, 500), 22_050))!!
        assertEquals(22_050, rate)
        assertTrue(KeeperLogic.pitch(pcm, rate) in 130..150)
        assertNull(KeeperLogic.wavPcm(ByteArray(44)))
    }
}
