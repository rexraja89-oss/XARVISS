package com.xarvis.ai.policy

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * "What did you do today?": made from the activity log alone (roadmap, continuous intelligence: "evidence for every
 * claim"), so a brain can't add to it. What failed or couldn't be checked is listed first.
 */
object DayReport {
    enum class Span(val words: String) { TODAY("today"), YESTERDAY("yesterday"), NIGHT("last night"), WEEK("in the last 7 days") }

    data class Entry(val time: Long, val action: String, val result: String, val failure: String?)
    data class Task(val at: Long, val title: String, val finished: Boolean, val summary: String)

    private val ASK = Regex(
        """(?i)^(?:(?:hey |ok(?:ay)? )?(?:xarvis|jarvis)[, ]+)?(?:please )?(?:what (?:did|have) you (?:do|done|been doing)|(?:show|give)(?: me)? (?:your |the |a )?(?:work|day|night|activity|morning) report(?: (?:for|of))?|(?:your |my )?(?:work|activity|morning) report(?: (?:for|of))?)""" +
            """(?: (today|yesterday|last night|tonight|overnight|while i (?:was )?(?:slept|sleeping|asleep)|(?:in )?(?:the |this )?(?:last |past )?(?:week|7 days)))?(?: for me)?[?.! ]*$""",
    )

    /** Which time Rex asks about, or null when it's something else. */
    fun parse(message: String): Span? {
        val m = ASK.matchEntire(message.trim().replace(Regex("""\s+"""), " ")) ?: return null
        val w = m.groupValues[1].lowercase()
        return when {
            w == "yesterday" -> Span.YESTERDAY
            "night" in w || "sle" in w -> Span.NIGHT
            "week" in w || "days" in w -> Span.WEEK
            w.isEmpty() && "morning report" in message.lowercase() -> Span.NIGHT
            else -> Span.TODAY
        }
    }

    /** From (inclusive) and to (exclusive), in ms. Last night: 9 pm to 9 am, or till now while it's still running. */
    fun range(span: Span, now: ZonedDateTime): LongRange {
        val today = now.toLocalDate().atStartOfDay(now.zone)
        val (from, to) = when (span) {
            Span.TODAY -> today to now
            Span.YESTERDAY -> today.minusDays(1) to today
            Span.WEEK -> now.minusDays(7) to now
            Span.NIGHT -> {
                val evening = if (now.toLocalTime() >= LocalTime.of(21, 0)) today.withHour(21) else today.minusDays(1).withHour(21)
                evening to minOf(evening.plusHours(12), now)
            }
        }
        return from.toInstant().toEpochMilli()..to.toInstant().toEpochMilli()
    }

    fun text(span: Span, entries: List<Entry>, tasks: List<Task>, now: ZonedDateTime): String {
        val r = range(span, now)
        val mine = entries.filter { it.time in r }.sortedBy { it.time }
        val jobs = tasks.filter { it.at in r }.sortedBy { it.at }
        if (mine.isEmpty() && jobs.isEmpty()) return "I did nothing on this phone ${span.words}, sir: the activity log is empty for that time."
        val done = mine.filter { it.result == "done" }
        val unseen = mine.filter { it.result == "not checked" }
        val not = mine.filter { it.result !in setOf("done", "not checked") }
        fun at(t: Long) = Instant.ofEpochMilli(t).atZone(now.zone).format(if (span == Span.WEEK) DAY_CLOCK else CLOCK)
        val out = StringBuilder("What I did ${span.words}, from the activity log: ")
        out.append(listOfNotNull(
            "${done.size} done", unseen.size.takeIf { it > 0 }?.let { "$it not checked" }, not.size.takeIf { it > 0 }?.let { "$it not done" },
        ).joinToString(", ")).append('.')
        if (jobs.isNotEmpty()) out.append("\n\nTasks:").also { jobs.forEach { j -> it.append("\n${if (j.finished) "✓" else "✗"} ${at(j.at)} ${j.title}${if (j.finished) "" else ": " + j.summary.lineSequence().first().take(120)}") } }
        if (not.isNotEmpty()) out.append("\n\nNot done:").also { not.takeLast(10).forEach { e -> it.append("\n✗ ${at(e.time)} ${e.action}: ${e.failure?.lineSequence()?.first()?.take(120) ?: e.result}") } }
        if (unseen.isNotEmpty()) out.append("\n\nI couldn't see whether these worked:").also { unseen.takeLast(10).forEach { e -> it.append("\n? ${at(e.time)} ${e.action}") } }
        if (done.isNotEmpty()) {
            out.append("\n\nDone:")
            // The same thing several times is one line.
            done.groupBy { it.action }.entries.sortedBy { it.value.last().time }.takeLast(15)
                .forEach { (action, times) -> out.append("\n✓ ${at(times.last().time)} $action${if (times.size > 1) " (${times.size} times)" else ""}") }
        }
        return out.append("\n\nEverything is in ☰ → Activity log.").toString()
    }

    private val CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
    private val DAY_CLOCK = DateTimeFormatter.ofPattern("EEE h:mm a", Locale.US)
}
