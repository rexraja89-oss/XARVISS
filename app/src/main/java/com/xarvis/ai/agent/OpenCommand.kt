package com.xarvis.ai.agent

/**
 * "open Calculator" in plain words, understood without a brain: at once, and without internet (29 Dec 2026: every
 * "open …" went to a brain first, so a phone without its own could open nothing offline). Only the name; the agent takes
 * it only when an app on the phone is really called that. Anything longer ("open X and …") goes on as before.
 */
object OpenCommand {
    private val OPEN = Regex(
        """^(?:(?:hey |ok(?:ay)? )?(?:xarvis|jarvis)[, ]+)?(?:please |can you |could you )?(?:open|launch)(?: up)? (?:the |my )?(.{2,30}?)(?: app)?(?:,? (?:please|now|for me))?[.!?]*$""",
        RegexOption.IGNORE_CASE,
    )
    private val HINDI = Regex("""^(.{2,30}?)(?: app)? (?:kholo|khol do|open karo|open kar do)[.!?]*$""", RegexOption.IGNORE_CASE)
    private val MORE = Regex("""(?i)[,;:/\n]|\b(?:and|then|on|in|with|for|to|from|of|at|aur|phir|me|mein|pe|par)\b""")

    fun parse(message: String): String? {
        val t = message.trim().replace(Regex("""\s+"""), " ")
        val name = (OPEN.matchEntire(t) ?: HINDI.matchEntire(t))?.groupValues?.get(1)?.trim() ?: return null
        return name.takeIf { !MORE.containsMatchIn(it) }
    }
}
