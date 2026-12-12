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
}
