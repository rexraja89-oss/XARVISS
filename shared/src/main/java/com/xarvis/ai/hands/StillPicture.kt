package com.xarvis.ai.hands

import kotlin.math.abs

/**
 * What to send next when the screen travels as pictures (28 Dec 2026, Rex: "still very blurry picture"):
 * small quick pictures while it moves, one sharp picture once it stands still, then nothing until it changes. A blinking
 * cursor or the clock counts as a small change: it must not swap the sharp picture for a blurry one again and again.
 */
class StillPicture(
    private val settleMs: Long = 500,
    private val smallChangeMs: Long = 8_000,
    private val repeatMs: Long = 5_000,
) {
    enum class Next { QUICK, SHARP, NOTHING }

    private var last: IntArray? = null
    private var changedAt = 0L
    private var sentAt = 0L
    private var sharp = false

    /**
     * [now] the screen looks like [look] (its brightness on a coarse grid); [same]: the picture is exactly the last one
     * (the grid alone can miss a single letter). [touched]: Rex tapped or typed a moment ago,
     * so even a small change (one letter) shows at once. [maySharpen]: false on the lock screen, which is resent as before.
     */
    fun next(look: IntArray, same: Boolean, now: Long, touched: Boolean, maySharpen: Boolean): Next {
        val before = last
        val changed = when {
            before == null || before.size != look.size -> look.size
            same -> 0
            else -> look.indices.count { abs(look[it] - before[it]) > STEP }.coerceAtLeast(1)
        }
        val big = changed > look.size / 100
        return when {
            changed > 0 && (big || touched || !maySharpen) -> { last = look; changedAt = now; sharp = false; sent(now, Next.QUICK) }
            changed > 0 && sharp && now - sentAt < smallChangeMs -> Next.NOTHING
            maySharpen && (!sharp || changed > 0) && now - changedAt >= settleMs -> { last = look; sharp = true; sent(now, Next.SHARP) }
            !maySharpen && now - sentAt >= repeatMs -> sent(now, Next.QUICK)
            else -> Next.NOTHING
        }
    }

    private fun sent(now: Long, n: Next): Next { sentAt = now; return n }

    private companion object { const val STEP = 4 }
}
