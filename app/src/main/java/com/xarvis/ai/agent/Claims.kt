package com.xarvis.ai.agent

/**
 * A brain only writes words; the phone does something only when XARVIS runs a tool. 29 Dec 2026: a cloud brain answered
 * "Flashlight is now on, sir." without asking for the tool, XARVIS repeated it, and the light was off. So a reply that
 * says a job on the phone is done counts only when XARVIS really did one.
 */
object Claims {
    private const val THING = """(?:flash ?light|torch|light|alarm|timer|reminder|bluetooth|wi-?fi|hotspot|mobile data|flight mode|airplane mode|brightness|volume|music|song|video|camera|message|sms|text|whatsapp|e-?mail|call|photo|picture|selfie|screenshot|phone|screen|app)s?"""
    private const val HEAD = """^(?:(?:done|sure|okay|ok|alright|all right|certainly|of course|yes|absolutely|right away)\b[,.! ]*(?:sir\b)?[,.! ]*)*"""

    private fun re(s: String) = Regex(s, RegexOption.IGNORE_CASE)

    /** "I've turned on…", "I'm calling…": what only the phone can do. */
    private val I_DID = re("""\bi(?:'ve| have)?(?: just| now)? (?:turned|switched|opened|launched|called|dialled|dialed|texted|messaged|sent)\b|\bi(?:'m| am)(?: just| now)? (?:turning|switching|opening|launching|calling|dialling|dialing|texting|messaging|sending)\b""")
    /** The same with words that are also used about writing ("I set the title"): only about something on the phone. */
    private val I_DID_THING = re("""\bi(?:'ve| have|'m| am)?(?: just| now)? (?:set|started|stopped|enabled|disabled|played|paused|muted|unmuted|locked|unlocked|cancelled|canceled|scheduled|took|taken|captured|increased|lowered|raised|closed|setting|starting|stopping|enabling|disabling|playing|pausing|muting|taking)\b[^.!?]*\b$THING\b""")
    private val IS_NOW = re("""\b$THING\b[^.!?]{0,40}? (?:is|are|has been|have been|was)(?: now| already)? (?:turned |switched )?(?:on|off|set|sent|open|opened|enabled|disabled|started|playing|muted|taken|cancelled|canceled)\b""")
    private val NOW_OPEN = re("""^[^.!?]{2,40} is (?:now open|open now|now running)\b""")
    private val DOING = re("""$HEAD(?:turning|switching|opening|launching|setting|sending|calling|dialling|dialing|starting|playing|pausing|enabling|disabling|taking|muting)\b[^.!?…]{0,60}[.!?…]*$""")
    private val JUST_DONE = re("""^(?:(?:okay|ok|sure|yes|all)[, ]+)?(?:it's |that's )?done\b[,.! ]*(?:sir)?[.! ]*$""")

    /** "I'll remember that" with nothing saved, "I've forgotten it" with nothing deleted. */
    private val MEMORY = re("""\bi(?:'ll| will) (?:remember|keep that in mind|not forget)\b|\bi(?:'ve| have)(?: just| now)? (?:remembered|forgotten|memori[sz]ed)\b|\b(?:saved|added|stored) (?:that |it |this )?(?:to|in) (?:my |your )?memor""")

    private val QUESTION = re("""^(?:(?:hey |ok(?:ay)? )?(?:xarvis|jarvis)[, ]+)?(?:did|do|does|is|are|was|were|have|has|had|what|who|why|how|when|where|which|should|kya|kaise|kyun|kab)\b""")
    private val ORDER = re("""\b(?:turn|switch|open|launch|set|call|dial|send|text|message|play|pause|stop|start|cancel|lock|unlock|mute|enable|disable|take|wake|kholo|khol|karo|kar do|bhejo|lagao|jalao|bujhao|bajao|chalao|band|chalu)\b""")

    /** Does [reply] tell Rex that something was (or is being) done on the phone? */
    fun saysDone(message: String, reply: String): Boolean {
        val r = reply.trim().replace('’', '\'').replace(Regex("""\s+"""), " ")
        // A story, a letter or an explanation also has "I opened…": only a short answer to a request counts.
        if (r.isEmpty() || r.length > 300 || QUESTION.containsMatchIn(message.trim())) return false
        val start = r.split(Regex("""(?<=[.!?])\s+""")).take(3).joinToString(" ")
        return I_DID.containsMatchIn(start) || MEMORY.containsMatchIn(start) || I_DID_THING.containsMatchIn(start) || IS_NOW.containsMatchIn(start) ||
            NOW_OPEN.containsMatchIn(start) || DOING.containsMatchIn(r) ||
            (JUST_DONE.matches(r) && ORDER.containsMatchIn(message))
    }

    /** Sent once to a brain that said it was done without asking for the tool. */
    const val NUDGE = "Nothing has happened on the phone: you only wrote words. XARVIS acts only on a TOOL line. " +
        "Reply now with only the TOOL line for what Rex just asked. If no tool can do it, say plainly that you can't do it."

    const val NOT_DONE = "I haven't done that, sir. My brain said it was done, but nothing was run on the phone. Please ask me once more in other words."
}
