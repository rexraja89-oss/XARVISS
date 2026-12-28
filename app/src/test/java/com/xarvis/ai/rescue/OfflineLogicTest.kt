package com.xarvis.ai.rescue

import com.xarvis.ai.rescue.OfflineLogic.Do
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineLogicTest {
    private val t0 = 1_000_000_000L

    @Test fun rexCutItOffFromAfarSoItComesBackByItself() {
        val l = OfflineLogic()
        assertEquals(Do.NOTHING, l.next(t0, false, false, false, true, t0 - 5_000))
        assertEquals(Do.NOTHING, l.next(t0 + 30_000, false, false, false, true, t0 - 5_000))
        assertEquals(Do.WIFI_ON, l.next(t0 + 45_000, false, false, false, true, t0 - 5_000))
        assertEquals(Do.NOTHING, l.next(t0 + 60_000, false, true, false, true, t0 - 5_000)) // Wi-Fi is on again
    }

    @Test fun nothingWhileMobileDataWorks() {
        val l = OfflineLogic()
        for (i in 0..200) assertEquals(Do.NOTHING, l.next(t0 + i * 15_000L, true, false, false, false, t0))
    }

    @Test fun neverInFlightModeOrWithWifiOn() {
        val l = OfflineLogic()
        for (i in 0..200) assertEquals(Do.NOTHING, l.next(t0 + i * 15_000L, false, false, true, false, t0))
        for (i in 0..200) assertEquals(Do.NOTHING, l.next(t0 + i * 15_000L, false, true, false, false, t0))
    }

    @Test fun whoeverHoldsThePhoneDecides() {
        val l = OfflineLogic()
        for (i in 0..100) assertEquals(Do.NOTHING, l.next(t0 + i * 15_000L, false, false, false, true, 0))
        assertEquals(Do.WIFI_ON, l.next(t0 + 101 * 15_000L, false, false, false, false, 0)) // put down
    }

    @Test fun leftAloneItWaitsTenMinutesAndDoesNotTryForever() {
        val l = OfflineLogic()
        val acts = (0..24 * 240).map { it * 15_000L to l.next(t0 + it * 15_000L, false, false, false, false, 0) }.filter { it.second != Do.NOTHING }
        assertEquals(600_000L, acts.first().first)
        assertTrue(acts.all { it.second == Do.WIFI_ON })
        assertEquals(7, acts.size)
    }

    @Test fun aTextMessageActsAtOnceAndTriesAgainAfterAMinute() {
        val l = OfflineLogic()
        l.asked(t0)
        assertEquals(Do.WIFI_ON, l.next(t0, false, false, false, true, 0))
        assertEquals(Do.NOTHING, l.next(t0 + 30_000, false, false, false, true, 0))
        assertEquals(Do.WIFI_ON, l.next(t0 + 60_000, false, false, false, true, 0))
    }

    @Test fun onlyTheExactTextMessageCounts() {
        assertTrue(OfflineLogic.isAsk("com.samsung.android.messaging", "XARVIS WIFI ON"))
        assertTrue(OfflineLogic.isAsk("com.google.android.apps.messaging", "Xarvis, turn on wi-fi."))
        assertFalse(OfflineLogic.isAsk("com.whatsapp", "XARVIS WIFI ON"))
        assertFalse(OfflineLogic.isAsk("com.samsung.android.messaging", "Is the wifi on?"))
        assertFalse(OfflineLogic.isAsk("com.samsung.android.messaging", "xarvis wifi on http://x.y"))
    }

    @Test fun findsTheTile() {
        assertEquals(1, OfflineLogic.wifiTile(listOf("Bluetooth on.", "Wi-Fi Off", "Mobile data")))
        assertEquals(2, OfflineLogic.wifiTile(listOf("Wi-Fi calling", "Bluetooth", "Internet, ETISALAT")))
        assertEquals(-1, OfflineLogic.wifiTile(listOf("Flight mode", "Mobile data")))
    }
}
