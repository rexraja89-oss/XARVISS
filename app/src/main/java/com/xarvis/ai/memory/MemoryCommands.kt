package com.xarvis.ai.memory

/**
 * "remember my car is white" / "what do you remember?" / "forget my car" / "correct memory 3 to …", without a brain:
 * works offline, and nothing is said to be saved or forgotten that isn't.
 */
object MemoryCommands {
    sealed interface Cmd {
        /** [fact] in Rex's own words. */
        data class Remember(val fact: String) : Cmd
        data object List : Cmd
        data class Forget(val words: String, val number: Int?) : Cmd
        data class Correct(val words: String, val number: Int?, val fact: String) : Cmd
        data object ForgetAll : Cmd
    }

    private const val HEY = """^(?:(?:hey |ok(?:ay)? )?(?:xarvis|jarvis)[, ]+)?(?:please |can you |could you )?"""
    private fun re(s: String) = Regex(HEY + s, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    private val REMEMBER = re("""(?:remember|yaad rakh(?:o|na)?)(?: that| this:?| ki|:)? (.{4,600})$""")
    /** "remember to call", "remember when we…", "remember me", "remember everything": something else. */
    private val NOT_A_FACT = Regex("""^(?:to|when|how|what|who|where|why|if|me|it|this|that|us|everything|all|our|the time|last|yesterday|to-?do)\b""", RegexOption.IGNORE_CASE)
    private val SECRET = Regex("""\b(?:password|passcode|pin|otp|cvv|pattern|card number|secret word)\b""", RegexOption.IGNORE_CASE)

    private val LIST = re("""(?:what (?:do|can) you remember(?: about me)?|what do you know about me|what have you (?:saved|remembered)(?: about me)?|(?:show|list|read|open)(?: me)? (?:all )?(?:my |your |the )?memor(?:y|ies)|(?:my )?memories|(?:tumhe |tumko )?(?:mere bare me(?:in)? )?kya (?:kya )?yaad hai)[?.! ]*$""")
    private val ALL = re("""(?:forget|delete|clear|erase|remove) (?:everything|all|all (?:my |your |the )?memor(?:y|ies)|(?:my |your |the )?memories|everything (?:about me|you (?:know|remember).*))[.! ]*$""")
    private val NUMBER = re("""(?:forget|delete|remove|erase) (?:(?:the |my )?(?:memory|fact|thing|number|no\.?|#) ?)+(\d{1,3})[.! ]*$""")
    private val FORGET = re("""(?:forget (?:that |about |the fact that |the memory (?:about|of|that) )?|(?:delete|remove|erase) (?:the |my |your )?memory (?:about |of |that ))(.{3,300}?)[.! ]*$""")
    private val FORGET_HINDI = re("""(.{3,200}?) (?:bhool|bhul) jao[.! ]*$""")
    /** Said about the talk, or about things that aren't facts and have their own screens. */
    private val NOT_MEMORY = Regex("""^(?:it|that|this|about it|about that|me|him|her|them|what (?:i|you|we)\b.*|the (?:last|previous)\b.*|(?:the |my |this )?(?:skill|job|face|reminder|alarm|network|wi-?fi|bluetooth|device|phone|chat|password)s?\b.*)$""", RegexOption.IGNORE_CASE)
    private val CORRECT = re("""(?:correct|change|update|edit|fix) (?:(?:the |my |your )?(?:memory|fact)) (?:(?:number |no\.? ?|#)?(\d{1,3})|(?:about |of )?(.{3,120}?))(?: to(?: say)?:?|:) (.{3,600})$""")

    fun parse(message: String): Cmd? {
        val t = message.trim()
        if (t.length > 700) return null
        if (LIST.matches(t)) return Cmd.List
        if (ALL.matches(t)) return Cmd.ForgetAll
        NUMBER.matchEntire(t)?.let { return Cmd.Forget("", it.groupValues[1].toInt()) }
        CORRECT.matchEntire(t)?.let { m ->
            val fact = m.groupValues[3].trim()
            return if (SECRET.containsMatchIn(fact)) null else Cmd.Correct(m.groupValues[2].trim(), m.groupValues[1].toIntOrNull(), fact)
        }
        (FORGET.matchEntire(t) ?: FORGET_HINDI.matchEntire(t))?.let { m ->
            val what = m.groupValues[1].trim()
            return if (NOT_MEMORY.matches(what) || t.endsWith("?")) null else Cmd.Forget(what, null)
        }
        if (t.endsWith("?")) return null
        REMEMBER.matchEntire(t)?.let { m ->
            val fact = m.groupValues[1].trim()
            if (NOT_A_FACT.containsMatchIn(fact) || SECRET.containsMatchIn(fact) || !fact.contains(' ')) return null
            return Cmd.Remember(fact)
        }
        return null
    }
}
