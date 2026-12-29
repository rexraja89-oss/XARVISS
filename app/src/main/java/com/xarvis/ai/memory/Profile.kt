package com.xarvis.ai.memory

/**
 * "My profile": what XARVIS remembers about Rex in groups, and what he approved or refused (roadmap, digital twin).
 * Nothing is made up here: every line is a saved fact (its number works with "correct memory 3 to …" and "forget
 * memory 3") or a line of the activity log.
 */
object Profile {
    sealed interface Cmd {
        data object Show : Cmd
        /** A fact to remember: "You approved …" / "You rejected …". */
        data class Decision(val fact: String) : Cmd
    }

    private const val HEY = """(?i)^(?:(?:hey |ok(?:ay)? )?(?:xarvis|jarvis)[, ]+)?(?:please )?"""
    private val SHOW = Regex(HEY + """(?:(?:show|open|read)(?: me)? )?my (?:digital twin|profile|decisions|preferences)[?.! ]*$""")
    private val DECIDED = Regex(HEY + """(?:(?:note|remember|write down)(?: that|:)? )(?:i|i've|i have) (approved|rejected|refused|declined) (.{3,300}?)[. ]*$""")

    fun parse(message: String, today: String): Cmd? {
        val t = message.trim().replace('’', '\'')
        if (SHOW.matches(t)) return Cmd.Show
        val m = DECIDED.matchEntire(t) ?: return null
        val word = if (m.groupValues[1].lowercase() == "approved") "approved" else "rejected"
        return Cmd.Decision("You $word ${m.groupValues[2].trim()} ($today)")
    }

    enum class Group(val title: String, val words: Regex) {
        DECISIONS("Approved and rejected", Regex("""(?i)\b(?:you|rex) (?:approved?|rejected?|refused?|declined?|decided)\b""")),
        STYLE("How you like answers", Regex("""(?i)\b(?:answers?|repl(?:y|ies)|explain|language|hindi|english|urdu|speak|talk to|call you|voice)\b""")),
        GOALS("Goals", Regex("""(?i)\b(?:goals?|dreams?|want to (?:be|become|start|build|own|open|move)|plan(?:s|ning)? to|bucket list|one day)\b""")),
        PROJECTS("Projects and work", Regex("""(?i)\b(?:projects?|xarvis|games?|app|build(?:ing)?|design(?:ing)?|work(?:s|ing)?|job|company|site|engineer\w*)\b""")),
        LIKES("Preferences", Regex("""(?i)\b(?:likes?|loves?|prefers?|favou?rite|hates?|don't like|dislikes?|enjoys?|always|never)\b""")),
        REST("Everything else", Regex("")),
    }

    fun groupOf(fact: String): Group = Group.entries.first { it.words.containsMatchIn(fact) }

    /** [facts] in the order "what do you remember" numbers them; [answers]: how often Rex allowed or refused each action when asked. */
    fun text(facts: List<String>, answers: List<Pair<String, Boolean>>): String {
        val out = StringBuilder()
        val grouped = facts.withIndex().groupBy { groupOf(it.value) }
        for (g in Group.entries) grouped[g]?.let { list ->
            out.append("${g.title}:\n").append(list.joinToString("\n") { "${it.index + 1}. ${it.value}" }).append("\n\n")
        }
        if (facts.isEmpty()) out.append("I have no facts about you saved yet. Tell me with \"remember …\".\n\n")
        if (answers.isNotEmpty()) {
            out.append("When I asked first:\n")
            answers.groupBy { it.first }.entries.sortedByDescending { it.value.size }.take(10).forEach { (action, all) ->
                val yes = all.count { it.second }
                out.append("• $action: ").append(listOfNotNull("allowed $yes×".takeIf { yes > 0 }, "refused ${all.size - yes}×".takeIf { all.size > yes }).joinToString(", ")).append('\n')
            }
            out.append('\n')
        }
        return out.append("To change it: \"correct memory 3 to …\", \"forget memory 3\", or \"note that I approved …\". It stays on your own phones; a free cloud brain gets the facts that fit your question, unless the 🔒 lock is on.").toString()
    }
}
