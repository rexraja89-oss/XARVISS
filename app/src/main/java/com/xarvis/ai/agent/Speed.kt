package com.xarvis.ai.agent

/** How long answers without a brain take, from the message arriving to the answer (roadmap target: under 500 ms). Kept in memory only. */
object Speed {
    private const val KEEP = 200
    private val times = ArrayDeque<Long>()

    @Synchronized fun add(ms: Long) {
        times += ms
        if (times.size > KEEP) times.removeFirst()
    }

    @Synchronized fun report(): String = if (times.isEmpty()) "none since XARVIS started" else {
        val s = times.sorted()
        "${s.size} since XARVIS started, middle ${s[s.size / 2]} ms, 95 of 100 within ${s[(s.size * 95 + 99) / 100 - 1]} ms, slowest ${s.last()} ms, first ${times.first()} ms"
    }

    @Synchronized fun clear() = times.clear()
}
