package com.xarvis.ai.hands

/**
 * Holds back the viewer's "finger down" until it is clear what the touch is (Rex, 9 Dec 2026, controlling the S22
 * from the G-Tab: "wherever I am touching even for scroll it gets selected"). The viewer used to send "down" at once,
 * but over the network the moves arrived 0.4–0.8 s later, so on the other phone the finger sat still long enough to
 * count as a long-press and text got selected. Now:
 *  - the finger moves past the slop: "down" (where it started) and the move go together, so it is a scroll at once;
 *  - the finger lifts first: "down" and "up" go together, a clean tap;
 *  - the finger is held still here for [holdMs]: "down" goes, a long-press Rex meant.
 * Pure (no Android), so it is tested on the JVM.
 */
class TouchGate(private val slop: Float, val holdMs: Long = HOLD_MS) {
    data class Out(val action: String, val x: Double, val y: Double)

    private var startX = 0f
    private var startY = 0f
    private var startNx = 0.0
    private var startNy = 0.0
    private var downAt = -1L
    private var active = false

    /** Has "down" been sent for this touch? */
    var sent = false
        private set

    fun down(x: Float, y: Float, nx: Double, ny: Double, now: Long): List<Out> {
        startX = x; startY = y; startNx = nx; startNy = ny
        downAt = now
        active = true
        sent = false
        return emptyList()
    }

    fun move(x: Float, y: Float, nx: Double, ny: Double): List<Out> {
        if (!active) return emptyList()
        if (sent) return listOf(Out("move", nx, ny))
        val dx = x - startX
        val dy = y - startY
        if (dx * dx + dy * dy < slop * slop) return emptyList()
        sent = true
        return listOf(Out("down", startNx, startNy), Out("move", nx, ny))
    }

    /** Called [holdMs] after "down": a finger still resting here is a long-press. */
    fun hold(now: Long): List<Out> {
        if (!active || sent || now - downAt < holdMs) return emptyList()
        sent = true
        return listOf(Out("down", startNx, startNy))
    }

    fun up(nx: Double, ny: Double): List<Out> {
        if (!active) return emptyList()
        active = false
        if (sent) return listOf(Out("up", nx, ny))
        // Never left the slop: a tap where it started.
        return listOf(Out("down", startNx, startNy), Out("up", startNx, startNy))
    }

    companion object {
        /** Below Android's long-press time (about 0.5 s), so a held finger still feels like a long-press here. */
        const val HOLD_MS = 400L
    }
}
