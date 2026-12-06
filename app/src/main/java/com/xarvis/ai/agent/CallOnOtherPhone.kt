package com.xarvis.ai.agent

/**
 * "Xarvis receive this call on g-tab" (6 Dec 2026, typed on the S22: the brain answered it can't): answering or ending
 * a call on the OTHER phone. The words are the same as for this phone ([PhoneControl]); the other phone's XARVIS does
 * it (link op "task", action "call"). Pure, tested.
 */
object CallOnOtherPhone {
    /** true = answer, false = end/decline; null when [message] isn't that. [deviceWords]: the linked phones' names. */
    fun parse(message: String, deviceWords: Set<String>): Boolean? {
        if (deviceWords.isEmpty()) return null
        val t = message.trim().trimEnd('.', '!', '?').trim()
        val dw = deviceWords.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        val on = Regex(
            """(?i)\s+(?:on|in|at)\s+(?:my\s+|the\s+)?(?:(?:[\p{L}\p{N}]+'s\s+)?(?:[\p{L}\p{N}]-)?(?:$dw)(?:'s)?\s*){1,3}(?:phone|mobile|tab|tablet|device)?\s*$""",
        )
        val m = on.find(t) ?: return null
        return when (PhoneControl.parse(t.substring(0, m.range.first).trim())) {
            PhoneControl.Cmd.Answer -> true
            PhoneControl.Cmd.HangUp -> false
            else -> null
        }
    }
}
