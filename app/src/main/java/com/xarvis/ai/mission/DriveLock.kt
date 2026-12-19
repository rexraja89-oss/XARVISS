package com.xarvis.ai.mission

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One assistant drives a phone at a time (Rex, 20 Dec 2026, approving Claude's and Codex's proposal: "Yes approve 1
 * to 4"). Claude's line and Codex's own take turns: a command that uses the screen takes the phone for its line,
 * keeps it while it runs and for [holdMs] after (each new command renews that), and the other line's screen commands
 * are refused meanwhile — "Claude is driving this phone (since 02:41); try again in 40 s" — instead of the two of them
 * tapping over each other. Quiet commands (state, wait, note…) never take it and are never refused. The `release` step
 * gives it back at once; it lapses by itself when its line goes quiet (a dropped connection included); Rex's STOP
 * clears it. Rex himself is never refused: he just uses his phone.
 */
class DriveLock(private val holdMs: Long = HOLD_MS) {
    private var holder: String? = null
    private var since = 0L
    private var until = 0L

    /** Null when [who] may drive now, and from then on holds the phone; else why not. */
    @Synchronized fun take(who: String, now: Long): String? {
        val h = holder
        if (h != null && h != who && now < until) {
            return "$h is driving this phone (since ${clock(since)}); try again in ${(until - now + 999) / 1000} s"
        }
        if (h != who || now >= until) since = now
        holder = who
        until = now + holdMs
        return null
    }

    /** [who]'s command has ended: its hold runs [holdMs] from [now]. */
    @Synchronized fun keep(who: String, now: Long) {
        if (holder == who) until = now + holdMs
    }

    /** [who] is done with the phone; true when it was holding it. */
    @Synchronized fun release(who: String): Boolean {
        if (holder != who) return false
        holder = null
        until = 0
        return true
    }

    /** Rex's STOP: nobody holds the phone. */
    @Synchronized fun clear() {
        holder = null
        until = 0
    }

    /** Who drives now, for `state`: "Claude (since 02:41, 40 s left)" or "nobody". */
    @Synchronized fun who(now: Long): String {
        val h = holder
        return if (h == null || now >= until) "nobody" else "$h (since ${clock(since)}, ${(until - now + 999) / 1000} s left)"
    }

    companion object {
        const val HOLD_MS = 60_000L
        private fun clock(ms: Long) = SimpleDateFormat("HH:mm", Locale.US).format(Date(ms))
    }
}
