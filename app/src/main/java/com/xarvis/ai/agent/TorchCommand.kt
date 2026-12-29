package com.xarvis.ai.agent

/** "turn on the flashlight" / "torch band karo": no brain needed, so nothing to get wrong and no internet. */
object TorchCommand {
    private const val HEY = """^(?:(?:hey |ok(?:ay)? )?(?:xarvis|jarvis)[, ]+)?(?:please |can you |could you )?"""
    private const val END = """(?:,? (?:please|now|for me))?[.!?]*$"""
    private const val TORCH = """(?:the |my )?(?:flash ?light|torch)(?: light)?"""
    private fun re(s: String) = Regex(HEY + s + END, RegexOption.IGNORE_CASE)

    private val VERB_FIRST = re("""(?:turn|switch|put) (on|off) $TORCH""")
    private val VERB_AROUND = re("""(?:(?:turn|switch|put) )?$TORCH (on|off)(?: karo| kar do)?""")
    private val HINDI_ON = re("""$TORCH (?:jalao|jala do|chalu karo|chalu kar do)""")
    private val HINDI_OFF = re("""$TORCH (?:bujhao|bujha do|band karo|band kar do)""")

    /** true = on, false = off, null = something else. */
    fun parse(message: String): Boolean? {
        val t = message.trim().replace(Regex("""\s+"""), " ")
        (VERB_FIRST.matchEntire(t) ?: VERB_AROUND.matchEntire(t))?.let { return it.groupValues[1].equals("on", true) }
        if (HINDI_ON.matches(t)) return true
        if (HINDI_OFF.matches(t)) return false
        return null
    }
}
