package com.xarvis.ai.agent

/**
 * How long XARVIS takes without a brain, from the message arriving to the answer (roadmap target: under 500 ms). Kept in
 * memory only. Answers and jobs that open or switch something (and look whether it happened) are counted apart.
 */
object Speed {
    private const val KEEP = 200
    private val answers = ArrayDeque<Long>()
    private val jobs = ArrayDeque<Long>()

    @Synchronized fun add(ms: Long, job: Boolean = false) {
        val times = if (job) jobs else answers
        times += ms
        if (times.size > KEEP) times.removeFirst()
    }

    @Synchronized fun report(): String = line(answers) + " · opening or switching something: " + line(jobs)

    private fun line(times: List<Long>): String = if (times.isEmpty()) "none since XARVIS started" else {
        val s = times.sorted()
        "${s.size} since XARVIS started, middle ${s[s.size / 2]} ms, 95 of 100 within ${s[(s.size * 95 + 99) / 100 - 1]} ms, slowest ${s.last()} ms, first ${times.first()} ms"
    }

    @Synchronized fun clear() { answers.clear(); jobs.clear() }
}
