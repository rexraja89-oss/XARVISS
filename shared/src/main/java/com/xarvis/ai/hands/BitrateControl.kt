package com.xarvis.ai.hands

/**
 * Live video's bit rate, following what the connection can carry (Rex's first 4G test: a game at the full 4 Mbit/s
 * backed up to 4–5 pictures a second, 0.4–0.7 s behind, then stalled). After each frame the host reports how long
 * sending it had to wait for room on the line; when the line can't keep up the rate drops (a softer picture that
 * stays live), and it creeps back up while sending is easy. Gentle on purpose: v1.0.241 dropped faster and
 * further (×0.6 down to 0.3 Mbit/s) and Rex found the video worse than before.
 */
class BitrateControl(private val max: Int, min: Int = MIN_BPS, start: Int = max) {
    /** The floor, never above the cap (a relay stream's cap can be lower than [MIN_BPS]). */
    private val low = minOf(min, max)

    /** The bit rate the encoder should use now. */
    var current: Int = start.coerceIn(low, max)
        private set

    private var windowStart = -1L
    private var waited = 0L
    private var easyWindows = 0

    /** A frame was sent at [nowNs] after waiting [waitNs] for room. Returns a new bit rate when it should change. */
    fun sent(waitNs: Long, nowNs: Long): Int? {
        if (windowStart < 0) windowStart = nowNs
        waited += waitNs
        val span = nowNs - windowStart
        if (span < WINDOW_NS) return null
        val busy = waited.toDouble() / span
        windowStart = nowNs
        waited = 0
        val next = when {
            busy > BUSY -> {
                easyWindows = 0
                (current * DOWN).toInt()
            }
            busy < EASY -> {
                if (++easyWindows >= EASY_WINDOWS) {
                    easyWindows = 0
                    (current * UP).toInt()
                } else {
                    current
                }
            }
            else -> {
                easyWindows = 0
                current
            }
        }.coerceIn(low, max)
        if (next == current) return null
        current = next
        return next
    }

    companion object {
        const val MIN_BPS = 500_000
        private const val WINDOW_NS = 1_000_000_000L
        /** Waiting more than this share of the time: the line is full. */
        private const val BUSY = 0.3
        /** Waiting less than this: there's room. */
        private const val EASY = 0.03
        private const val DOWN = 0.75
        private const val UP = 1.2
        /** Easy seconds in a row before going up again (up slowly, down fast). */
        private const val EASY_WINDOWS = 3

        /** Where a stream starts: full rate at home; away from home (Direct, relay) lower, and up from there. */
        /** The floor for a route: the relay's cap is already 500 kbps, so there it may go down to 150 kbps. */
        fun minFor(route: String): Int = if (route == "relay") RELAY_MIN_BPS else MIN_BPS
        const val RELAY_MIN_BPS = 150_000

        fun startFor(route: String, max: Int): Int = if (route == "wifi" || route == "tailscale") max else minOf(max, 3_000_000)

        /**
         * Most pictures a second the encoder may make (Rex, 21 Dec 2026: "122 fps · 81 ms delay · Direct" but a blocky
         * picture). The S22's screen runs at 120 Hz, so its screen mirror made ~120 frames a second and each got half
         * the bits of the 60 the encoder was planned for; on 5G the bit rate also falls, so every frame was mush.
         * Away from home 30 a second is smooth enough to control a phone and each picture gets 4x the bits of 120.
         */
        fun fpsFor(route: String): Int = if (route == "wifi" || route == "tailscale") 60 else 30
    }
}
