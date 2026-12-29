package com.xarvis.ai.remind

import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Suggestions from what Rex asks for at about the same time on most days (roadmap 6). Off until he says "suggest things
 * for me". Each one says why, can be dismissed for good, and only suggests: nothing is done by itself.
 */
object Routine {
    data class Did(val time: Long, val action: String)
    data class Habit(val action: String, val minute: Int, val days: Int)

    sealed interface Cmd {
        data object On : Cmd
        data object Off : Cmd
        data object Dismiss : Cmd
        data object Why : Cmd
    }

    private const val HEY = """(?i)^(?:(?:hey |ok(?:ay)? )?(?:xarvis|jarvis)[, ]+)?(?:please )?"""
    private val ON = Regex(HEY + """(?:(?:suggest|predict) things(?: for me| to me)?|(?:turn on|switch on|start|enable)(?: the| your)? suggestions|(?:turn|switch)(?: the| your)? suggestions on|start suggesting(?: things)?)[.! ]*$""")
    private val OFF = Regex(HEY + """(?:(?:stop|turn off|switch off|disable|no more)(?: the| your)? suggestions|(?:turn|switch)(?: the| your)? suggestions off|(?:stop|don'?t) suggest(?:ing)?(?: things| anything)?(?: for me| to me)?)[.! ]*$""")
    private val DISMISS = Regex(HEY + """(?:(?:dismiss|forget)(?: that| this| the)?(?: last)? suggestion|(?:don'?t|never|stop) suggest(?:ing)? (?:that|this)(?: one)?(?: again)?)[.! ]*$""")
    private val WHY = Regex(HEY + """why (?:did|do) you suggest (?:that|this|it)[?.! ]*$""")

    fun parse(message: String): Cmd? {
        val t = message.trim().replace('’', '\'')
        return when {
            ON.matches(t) -> Cmd.On
            DISMISS.matches(t) -> Cmd.Dismiss
            OFF.matches(t) -> Cmd.Off
            WHY.matches(t) -> Cmd.Why
            else -> null
        }
    }

    /** Only harmless things Rex can start with one sentence; never a call, a message, a payment or a setting. */
    private val SUGGESTABLE = Regex("""^Open .{2,40}$""")

    /** The same thing on at least [MIN_DAYS] of the 7 days before today, within [WINDOW] minutes of its middle time. */
    fun habits(log: List<Did>, now: ZonedDateTime): List<Habit> {
        val today = now.toLocalDate()
        return log.filter { SUGGESTABLE.matches(it.action) }.groupBy { it.action }.mapNotNull { (action, all) ->
            val times = all.map { Instant.ofEpochMilli(it.time).atZone(now.zone) }
                .filter { it.toLocalDate() < today && it.toLocalDate() >= today.minusDays(7) }
                .map { it.toLocalDate() to it.hour * 60 + it.minute }
            best(times)?.let { (minute, days) -> Habit(action, minute, days) }
        }.sortedByDescending { it.days }
    }

    private fun best(times: List<Pair<LocalDate, Int>>): Pair<Int, Int>? = times.map { (_, m) ->
        val near = times.filter { kotlin.math.abs(it.second - m) <= WINDOW }
        near.map { it.second }.sorted().let { it[it.size / 2] } to near.map { it.first }.distinct().size
    }.maxByOrNull { it.second }?.takeIf { it.second >= MIN_DAYS }

    /** What to suggest now: due within [LEAD] minutes, not done yet today, not dismissed. */
    fun due(log: List<Did>, dismissed: Set<String>, now: ZonedDateTime): Habit? {
        val minute = now.hour * 60 + now.minute
        val doneToday = log.filter { Instant.ofEpochMilli(it.time).atZone(now.zone).toLocalDate() == now.toLocalDate() }.map { it.action }.toSet()
        return habits(log, now).firstOrNull { it.action !in dismissed && it.action !in doneToday && it.minute - minute in 0..LEAD }
    }

    fun line(h: Habit): String = "You usually ask me to ${h.action.replaceFirstChar { it.lowercase() }} around ${clock(h.minute)}. Say \"${h.action.lowercase()}\" if you want it now, or \"dismiss that suggestion\"."
    fun why(h: Habit): String = "Because the activity log shows \"${h.action}\" around ${clock(h.minute)} on ${h.days} of the 7 days before. It's a guess from that, nothing more. Say \"dismiss that suggestion\" and it won't come again, or \"stop suggestions\" for none at all."

    private fun clock(minute: Int): String =
        java.time.LocalTime.of(minute / 60, minute % 60).format(DateTimeFormatter.ofPattern("h:mm a", Locale.US))

    const val MIN_DAYS = 4
    const val WINDOW = 45
    const val LEAD = 20
}
