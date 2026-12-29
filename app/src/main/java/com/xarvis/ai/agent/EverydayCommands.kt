package com.xarvis.ai.agent

import com.xarvis.ai.workflow.Step
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The everyday jobs XARVIS does without any brain: at once, and without internet (29 Dec 2026, roadmap item 3). Only
 * whole, plain commands match; anything longer ("set an alarm and tell Ali") goes on to a brain as before. The full list
 * and what has been tested: docs/notes/33-on-its-own.md.
 */
object EverydayCommands {
    private const val HEY = """^(?:(?:hey |ok(?:ay)? )?(?:xarvis|jarvis)[, ]+)?(?:please |can you (?:please )?|could you (?:please )?)?"""
    private const val END = """(?: (?:a (?:bit|little)|some more|a bit more))?(?:,? (?:please|now|for me|sir|right now))*[.!?]*$"""
    private fun re(s: String) = Regex(HEY + "(?:$s)" + END, RegexOption.IGNORE_CASE)

    private val TIME = re("""(?:what(?:'s| is)? (?:the )?|tell me (?:the )?)?(?:current )?time(?: is it)?(?: now)?|what time is it|(?:time|samay) kya hua(?: hai)?|kitne baje(?: hain?)?""")
    private val DATE = re("""(?:what(?:'s| is)? |tell me )?(?:today's |the |todays )?(?:date|day)(?: is it)?(?: today)?|what day is (?:it|today)|aaj (?:kya|kaun ?sa) (?:din|date|tareekh)(?: hai)?""")
    private val BATTERY = re("""(?:how much |what(?:'s| is) (?:the |my )?|check (?:the |my )?|show (?:the |my )?)?(?:phone )?(?:battery|charge)(?: (?:do i have|is left|left|level|status|percentage|percent))*|battery kitni(?: hai)?|is (?:my |the )?(?:phone|battery) (?:charging|charged|full)""")
    private val STORAGE = re("""(?:how much |what(?:'s| is) (?:the |my )?|check (?:the |my )?|show (?:the |my )?)?(?:free |phone )?(?:storage|space|memory space)(?: (?:do i have|is left|left|is free|free|status|on (?:this|my) phone))+|(?:check|show) (?:the |my )?(?:free )?storage|free (?:storage|space)|storage|is (?:my |the )?(?:phone(?:'s)? )?(?:storage|space|memory|phone) full""")
    private val BT = re("""is (?:the |my )?bluetooth (?:on|off|connected)|bluetooth status|(?:what|which devices?)(?:'s| is| are) connected (?:to|on|by) (?:my |the )?bluetooth""")
    private val ALARM = re("""(?:set |put |make |create )?(?:an |the |my )?alarm (?:for |at |to )?(\d.{0,40}?)|wake me(?: up)? at (\d.{0,30}?)|(\d{1,2}(?:[:.]\d{2})?) baje (?:ka alarm (?:lagao|laga do)|uthana|jagana)""")
    private val TIMER = re("""(?:set |start |put )?(?:an |a |the )?timer (?:for |of )?(.{1,30}?)|(?:set |start )?(?:a |an )?(.{1,25}?) timer""")

    private val VOL_SET = re("""(?:set |put |turn |change )?(?:the )?(?:media |music )?(?:volume|sound) (?:to |at )?(\d{1,3}) ?(?:%|percent)?""")
    private val VOL_UP = re("""(?:turn |put )?(?:the )?(?:volume|sound) (?:up|higher)|(?:turn up|raise|increase) (?:the )?(?:volume|sound)|(?:make it )?louder|(?:awaz|awaaz|volume) (?:badhao|badha do)""")
    private val VOL_DOWN = re("""(?:turn |put )?(?:the )?(?:volume|sound) (?:down|lower)|(?:turn down|lower|decrease|reduce) (?:the )?(?:volume|sound)|(?:make it )?quieter|(?:awaz|awaaz|volume) (?:kam karo|kam kar do)""")
    private val VOL_MAX = re("""(?:turn |put |set )?(?:the )?(?:volume|sound) (?:to |at )?(?:max|maximum|full)|(?:full|max|maximum) volume""")
    private val VOL_HALF = re("""(?:turn |put |set )?(?:the )?(?:volume|sound) (?:to |at )?half|half volume""")
    /** Back to something you can hear; what it was before isn't known. */
    private val UNMUTE = re("""unmute(?: (?:the )?(?:volume|sound|music|phone|media))?|(?:turn (?:the )?)?(?:volume|sound) (?:back )?on""")
    private val VOL_MUTE = re("""mute(?: (?:the )?(?:volume|sound|music|phone|media))?|(?:volume|sound) off|turn off (?:the )?(?:volume|sound)""")

    private const val MUSIC = """(?:the |my )?(?:music|song|audio|playback)"""
    private val PAUSE = re("""(?:pause|stop) $MUSIC|pause|(?:music|gaana|gana) (?:band karo|roko|rok do)""")
    private val PLAY = re("""(?:play|resume|continue|start) $MUSIC|(?:music|gaana|gana) (?:chalao|chala do|bajao)""")
    private val NEXT = re("""(?:play |skip to )?(?:the )?next (?:song|track|music)|skip (?:this |the )?(?:song|track)|agla (?:gaana|gana)(?: (?:chalao|bajao))?""")
    private val PREVIOUS = re("""(?:play |go back to )?(?:the )?(?:previous|last) (?:song|track)|go back (?:one|a) (?:song|track)|pichla (?:gaana|gana)(?: (?:chalao|bajao))?""")

    private val HOME = re("""(?:go |take me )?(?:to (?:the )?)?home(?: ?screen)?|(?:show|open) (?:the )?home ?screen""")
    private val RECENTS = re("""(?:show |open )?(?:the |my )?recent apps|recents""")
    private val NOTIFICATIONS = re("""(?:show|open|pull down) (?:the |my )?notifications?(?: panel| bar)?""")
    private val PAGE = re("""(?:open |show |go to )(?:the |my )?(.{3,20}?) (?:settings?|page|setting page)""")

    private val PAGE_SHORT = re("""(?:the |my )?(.{3,20}?) settings""")

    private val CALL = re("""(?:call|ring|dial|phone) (?:to )?([\p{L}][\p{L}\d .'-]{1,30}?)|([\p{L}][\p{L}\d .'-]{1,30}?) ko (?:call|phone|fone) (?:karo|kar do|lagao|laga do)""")
    private val NUMBER = re("""(?:what(?:'s| is) |show (?:me )?|find |tell me )?([\p{L}][\p{L}\d .-]{1,30}?)(?:'s|’s) (?:phone |mobile |contact )?number|(?:find|show(?: me)?) (?:the )?(?:phone |contact )?number (?:of|for) ([\p{L}][\p{L}\d .-]{1,30}?)""")
    /** Words that show a name is really a longer request, an app call or no name at all. */
    private val NOT_A_NAME = Regex("""(?i)\b(?:and|then|on|in|with|for|from|of|at|via|using|whats ?app|imo|telegram|messenger|video|back|me|him|her|them|it|this|that|again|centre|center|history|log|recording|waiting|forwarding|the|a|an|aur|phir|pe|par|se)\b""")

    /** Pages of Android's Settings that can be opened by name; the workflow engine knows the way to each. */
    val PAGES = mapOf(
        "wifi" to "Wi-Fi", "wi-fi" to "Wi-Fi", "wi fi" to "Wi-Fi", "internet" to "Wi-Fi", "bluetooth" to "Bluetooth",
        "display" to "Display", "screen" to "Display", "brightness" to "Display", "sound" to "Sound", "volume" to "Sound",
        "battery" to "Battery", "storage" to "Storage", "location" to "Location", "gps" to "Location",
        "date and time" to "Date and time", "date" to "Date and time", "language" to "Language", "phone" to "Settings", "main" to "Settings",
    )

    /** The step for [message], or null when it isn't one of these. [now] is only for tests. */
    fun parse(message: String, now: LocalDateTime = LocalDateTime.now()): Step? {
        val t = message.trim().replace('’', '\'').replace(Regex("""\s+"""), " ")
        if (t.length !in 3..90 || '\n' in message.trim()) return null
        if (TIME.matches(t)) return Step.Respond("It's ${now.format(CLOCK)}, sir.")
        if (DATE.matches(t)) return Step.Respond("Today is ${now.format(DAY)}.")
        if (BATTERY.matches(t)) return Step.Battery
        if (STORAGE.matches(t)) return Step.Storage
        if (BT.matches(t)) return Step.BluetoothStatus
        arg(ALARM, t)?.let { a -> return TimeSpecs.alarm(a.trim(), now.toLocalTime())?.takeIf { wholeTime(a) } }
        arg(TIMER, t)?.let { a -> if (DURATION.matches(a.trim())) return TimeSpecs.seconds(duration(a))?.let(Step::Timer) }
        VOL_SET.matchEntire(t)?.let { m -> return m.groupValues[1].toInt().takeIf { it <= 100 }?.let { Step.Volume(Step.Volume.How.SET, it) } }
        if (VOL_MAX.matches(t)) return Step.Volume(Step.Volume.How.SET, 100)
        if (VOL_HALF.matches(t)) return Step.Volume(Step.Volume.How.SET, 50)
        if (UNMUTE.matches(t)) return Step.Volume(Step.Volume.How.SET, 40)
        if (VOL_MUTE.matches(t)) return Step.Volume(Step.Volume.How.SET, 0)
        if (VOL_UP.matches(t)) return Step.Volume(Step.Volume.How.UP)
        if (VOL_DOWN.matches(t)) return Step.Volume(Step.Volume.How.DOWN)
        if (NEXT.matches(t)) return Step.Music(Step.Music.Key.NEXT)
        if (PREVIOUS.matches(t)) return Step.Music(Step.Music.Key.PREVIOUS)
        if (PAUSE.matches(t)) return Step.Music(Step.Music.Key.PAUSE)
        if (PLAY.matches(t)) return Step.Music(Step.Music.Key.PLAY)
        if (HOME.matches(t)) return Step.Show("home")
        if (RECENTS.matches(t)) return Step.Show("recents")
        if (NOTIFICATIONS.matches(t)) return Step.Show("notifications")
        (arg(PAGE, t) ?: arg(PAGE_SHORT, t))?.let { a -> PAGES[a.lowercase()]?.let { return Step.SettingsPage(it) } }
        QuickMath.answer(t)?.let { return Step.Respond(it) }
        return null
    }

    /** The person in "call Ali" (a phone call, nothing else asked), or null. */
    fun callee(message: String): String? = name(CALL, message)

    /** The person in "Ali's number", or null. */
    fun numberOf(message: String): String? = name(NUMBER, message)?.takeUnless { it.equals("my", true) || it.equals("your", true) }

    private fun name(re: Regex, message: String): String? =
        arg(re, message.trim().replace('’', '\'').replace(Regex("""\s+"""), " "))?.trim()
            ?.takeIf { !NOT_A_NAME.containsMatchIn(it) && it.split(' ').size <= 4 }

    private fun arg(re: Regex, t: String): String? =
        re.matchEntire(t)?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }

    /** Only a time and, at most, which day part or what it is for: "7 tomorrow" is left to a brain (it may be a date). */
    private fun wholeTime(a: String): Boolean =
        Regex("""(?i)^\d{1,2}(?:[:.]\d{2})?\s*(?:a\.?\s?m\.?|p\.?\s?m\.?)?(?: (?:in the )?(?:morning|evening|afternoon)| tonight| at night| o'?clock)?(?: (?:for|to|called) .{2,30})?$""").matches(a.trim()) &&
            !Regex("""(?i)\b(?:tomorrow|today|every|daily|monday|tuesday|wednesday|thursday|friday|saturday|sunday|minutes?|mins?|hours?|hrs?)\b""").containsMatchIn(a)

    private val DURATION = Regex("""(?i)^(?:(?:\d+(?:\.\d+)?|an?|one|two|three|five|ten|fifteen|twenty|thirty)[ -]?(?:hours?|hrs?|h|minutes?|mins?|min|m|seconds?|secs?|sec|s)(?: (?:and )?)?)+$|^half an? hour$|^\d{1,3}$""")
    private val NUMBER_WORDS = mapOf("an" to "1", "a" to "1", "one" to "1", "two" to "2", "three" to "3", "five" to "5", "ten" to "10", "fifteen" to "15", "twenty" to "20", "thirty" to "30")

    private fun duration(a: String): String {
        val s = a.trim().lowercase()
        if (s.startsWith("half")) return s
        return s.replace('-', ' ').split(' ').filter { it != "and" }.joinToString(" ") { NUMBER_WORDS[it] ?: it }
    }

    private val CLOCK = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
    private val DAY = DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy", Locale.US)
}
