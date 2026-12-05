package com.xarvis.ai.hands

/**
 * Keeps live video from piling up between the two phones (Rex, 26 Nov 2026: "live · 4 fps · 7717 ms delay ·
 * 🌐 Relay" and a shaking picture). The host only learns that the line *took* a frame, not that the viewer *got* it,
 * so on a slow receiving leg frames queued on the relay and arrived seconds late in bursts.
 *
 * Now the viewer answers each video frame with [StreamMsg.VIDEO_SHOWN]. While too many frames are still on their way
 * (more than [maxFrames], or the oldest older than [maxLagMs]) the host stops sending; once the line has caught up it
 * asks the encoder for a full picture ([needKey]) and starts again from that key frame — the viewer's decoder never
 * gets a frame whose predecessor was skipped. The view then stays about a second behind at worst, and shows a short
 * pause instead of a growing delay.
 *
 * Older viewers never answer; until the first answer arrives, every frame goes out as before.
 *
 * The line's own delay is learnt from the answers (the quickest of the last ones = the route's round trip with nothing
 * queued), and only [extraMs] of backlog is allowed on top of it, with [maxLagMs] as the ceiling (Rex, 5 Dec 2026:
 * G-Tab → S22 over the internet, ~350 ms idle but 0.9–1.3 s after each screen change).
 */
class VideoPacer(
    private val maxFrames: Int = 30,
    private val maxLagMs: Long = 1_200,
    private val staleMs: Long = 6_000,
    private val extraMs: Long = 300,
) {
    private val recentAges = ArrayDeque<Long>()

    /** The route's round trip with nothing queued (ms), once answers have come in; null before. */
    val baseline: Long? @Synchronized get() = recentAges.minOrNull()

    private fun lagLimit(): Long = baseline?.let { minOf(maxLagMs, it + extraMs) } ?: maxLagMs

    private val onTheWay = ArrayDeque<Long>()
    private var answering = false
    private var dropping = false
    private var keyAsked = false

    /** Frames skipped so far (for the log). */
    var dropped = 0
        private set

    /** Should this encoded frame go to the viewer? Call [sent] when it went. */
    @Synchronized fun shouldSend(key: Boolean, now: Long): Boolean {
        if (!answering) return true
        while (onTheWay.isNotEmpty() && now - onTheWay.first() > staleMs) onTheWay.removeFirst()
        if (!dropping) {
            val behind = onTheWay.size >= maxFrames || (onTheWay.isNotEmpty() && now - onTheWay.first() > lagLimit())
            if (!behind) return true
            dropping = true
            keyAsked = false
        }
        // Behind: send nothing until the line has emptied, then only from a full picture.
        if (key && onTheWay.size <= 1) {
            dropping = false
            return true
        }
        dropped++
        return false
    }

    /** True once while catching up: the line is clear, ask the encoder for a key frame. */
    @Synchronized fun needKey(): Boolean {
        if (!dropping || keyAsked || onTheWay.size > 1) return false
        keyAsked = true
        return true
    }

    @Synchronized fun sent(now: Long) {
        onTheWay.addLast(now)
    }

    /** The viewer showed a frame; with [now] (the time it was answered) the route's delay is learnt too. */
    @Synchronized fun shown(now: Long? = null) {
        answering = true
        val sentAt = onTheWay.removeFirstOrNull()
        if (now != null && sentAt != null) {
            recentAges.addLast(now - sentAt)
            while (recentAges.size > 90) recentAges.removeFirst() // ~1.5 s of video at 60 fps, a few s when calm
        }
    }
}
