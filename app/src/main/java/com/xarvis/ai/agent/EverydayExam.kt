package com.xarvis.ai.agent

/**
 * XARVIS checks its own everyday commands (30 Dec 2026, Codex's roadmap C0 and 13): the agreed list, said the way Rex
 * says it, each result compared with the phone itself and never with XARVIS's own words. "Offline check" waits until
 * the phone really has no internet; XARVIS never switches a network off itself. Pure (EverydayExamTest); ExamRunner
 * does the phone side. What would ring, call, play or stay behind is left out and said so: it never counts as passed.
 */
object EverydayExam {
    enum class Cmd { CHECK, OFFLINE, LAST }

    enum class Verdict(val mark: String) { PASS("✅"), FAIL("❌"), UNSEEN("❔"), LEFT_OUT("➖") }

    /** [offline]: the phone had no internet before and after this one. */
    data class Row(val said: String, val verdict: Verdict, val why: String, val ms: Long = 0, val offline: Boolean = false)

    private const val HEY = """^(?:(?:hey |ok(?:ay)? )?(?:xarvis|jarvis)[, ]+)?(?:please |can you |could you )?"""
    private fun re(s: String) = Regex("$HEY(?:$s)[.!? ]*$", RegexOption.IGNORE_CASE)
    private val OFFLINE = re("""(?:(?:run|do|start) (?:the |an )?)?(?:offline|no internet) (?:check|test)|(?:check|test) yourself (?:offline|without (?:the )?internet)""")
    private val CHECK = re("""(?:(?:run|do|start) (?:the |an )?)?everyday (?:check|test)|(?:check|test) (?:your|the|all) everyday commands""")
    private val LAST = re("""(?:show |what was |read )?(?:me )?(?:the |your )?last (?:everyday|offline) (?:check|test)(?: report| result)?""")

    fun parse(message: String): Cmd? {
        val t = message.trim().replace(Regex("""\s+"""), " ")
        return when {
            LAST.matches(t) -> Cmd.LAST
            OFFLINE.matches(t) -> Cmd.OFFLINE
            CHECK.matches(t) -> Cmd.CHECK
            else -> null
        }
    }

    /** What the check doesn't do, and why. */
    val LEFT_OUT = listOf(
        Row("set an alarm", Verdict.LEFT_OUT, "it would stay in your clock"),
        Row("set a timer", Verdict.LEFT_OUT, "it would ring"),
        Row("play music, next, previous", Verdict.LEFT_OUT, "it would start sound"),
        Row("call someone, someone's number", Verdict.LEFT_OUT, "never tried on a real person"),
    )

    /** The answer has the time of the phone's clock, now or a minute before (it may turn while XARVIS answers). */
    fun rightTime(answer: String, now: java.time.LocalTime): Boolean {
        val f = java.time.format.DateTimeFormatter.ofPattern("h:mm a", java.util.Locale.US)
        return listOf(now, now.minusMinutes(1)).any { Regex("""(?<!\d)${Regex.escape(it.format(f))}""").containsMatchIn(answer) }
    }

    /** A number in [answer] is within [slack] of [real]. */
    fun near(answer: String, real: Double, slack: Double): Boolean =
        Regex("""\d+(?:\.\d+)?""").findAll(answer).any { kotlin.math.abs(it.value.toDouble() - real) <= slack }

    /** Offline, a question for the internet must be answered with "no internet", never with something made up. */
    fun admitsOffline(answer: String): Boolean =
        Regex("""(?i)\b(?:internet|offline|not online|no connection|connected to|connection)\b""").containsMatchIn(answer)

    /** What XARVIS said and what the phone shows, together: a claim the phone contradicts is the worst kind of failure. */
    fun judge(claimed: Boolean, seen: Boolean?): Pair<Verdict, String> = when {
        seen == null -> Verdict.UNSEEN to "I couldn't look at the result"
        claimed && seen -> Verdict.PASS to ""
        claimed -> Verdict.FAIL to "I said it worked, but the phone shows it didn't"
        seen -> Verdict.FAIL to "it worked, but I didn't say so"
        else -> Verdict.FAIL to "it didn't work, and I said so"
    }

    fun summary(rows: List<Row>): String {
        val done = rows.filter { it.verdict != Verdict.LEFT_OUT }
        val times = done.map { it.ms }.sorted()
        return "${done.count { it.verdict == Verdict.PASS }} of ${done.size} passed" +
            ", ${done.count { it.offline }} of ${done.size} without internet" +
            (if (times.isEmpty()) "" else ", middle ${times[times.size / 2]} ms, slowest ${times.last()} ms")
    }

    fun report(rows: List<Row>, title: String): String = buildString {
        append(title).append("\n").append(summary(rows)).append(".\n")
        for (r in rows) {
            append("\n").append(r.verdict.mark).append(' ').append(r.said)
            if (r.verdict != Verdict.LEFT_OUT) append(" · ").append(r.ms).append(" ms").append(if (r.offline) "" else " · online")
            if (r.why.isNotBlank()) append(" — ").append(r.why)
        }
    }
}
