package com.xarvis.ai.hands

import com.xarvis.ai.hands.StillPicture.Next
import org.junit.Assert.assertEquals
import org.junit.Test

class StillPictureTest {
    private var before: IntArray? = null
    private fun StillPicture.next(look: IntArray, now: Long, touched: Boolean, maySharpen: Boolean): Next {
        val same = before?.contentEquals(look) == true
        before = look
        return next(look, same, now, touched, maySharpen)
    }

    private fun screen(v: Int) = IntArray(2048) { v }
    private fun cursor(on: Boolean) = screen(100).also { if (on) it[700] = 180 }

    @Test fun quickWhileItMovesThenOneSharpPicture() {
        val s = StillPicture()
        assertEquals(Next.QUICK, s.next(screen(10), 0, false, true))
        assertEquals(Next.QUICK, s.next(screen(60), 400, false, true))
        assertEquals(Next.NOTHING, s.next(screen(60), 700, false, true))
        assertEquals(Next.SHARP, s.next(screen(60), 1_000, false, true))
        for (t in 1_400L..60_000L step 400) assertEquals(Next.NOTHING, s.next(screen(60), t, false, true))
        assertEquals(Next.QUICK, s.next(screen(90), 61_000, false, true))
    }

    @Test fun aBlinkingCursorNeverBringsTheBlurBack() {
        val s = StillPicture()
        s.next(cursor(false), 0, false, true)
        var sharp = 0
        for (i in 1..60) when (s.next(cursor(i % 2 == 1), i * 500L, false, true)) {
            Next.QUICK -> throw AssertionError("blurry again at $i")
            Next.SHARP -> sharp++
            else -> Unit
        }
        assert(sharp in 1..5) { "$sharp sharp pictures in 30 s" }
    }

    @Test fun aLetterTypedFromTheOtherPhoneShowsAtOnceThenSharp() {
        val s = StillPicture()
        s.next(cursor(false), 0, false, true)
        s.next(cursor(false), 600, false, true)
        assertEquals(Next.QUICK, s.next(cursor(true), 1_000, true, true))
        assertEquals(Next.SHARP, s.next(cursor(true), 1_600, true, true))
    }

    @Test fun aLetterTheGridMissesIsStillSent() {
        val s = StillPicture()
        s.next(screen(5), false, 0, false, true)
        assertEquals(Next.QUICK, s.next(screen(5), false, 400, true, true))
    }

    @Test fun theLockScreenIsResentAsBefore() {
        val s = StillPicture()
        assertEquals(Next.QUICK, s.next(screen(0), 0, false, false))
        assertEquals(Next.NOTHING, s.next(screen(0), 3_000, false, false))
        assertEquals(Next.QUICK, s.next(screen(0), 5_000, false, false))
    }
}
