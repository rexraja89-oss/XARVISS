package com.xarvis.ai.agent

/**
 * Questions only the internet can answer: news, weather, prices and rates, scores (30 Dec 2026). Without internet
 * XARVIS says so itself; a brain on the phone could make up a headline that sounds real. Pure (LiveInfoTest).
 */
object LiveInfo {
    const val NO_INTERNET = "This phone has no internet right now, sir, so I can't look that up. Ask me again when it's back."

    private val NEWS = Regex("""(?i)\b(?:news|headlines?|khabar|khabrein|samachar)\b""")
    private val WEATHER = Regex("""(?i)\b(?:weather|forecast|mausam)\b|\b(?:will it|is it going to|is it) rain|\btemperature (?:outside|today|tomorrow|in)\b""")
    private val PRICE = Regex("""(?i)\b(?:exchange rate|(?:gold|silver|petrol|diesel|fuel|oil|bitcoin|crypto|share|stock|dollar|rupee|dirham|euro|usd|aed|inr)\b.{0,25}\b(?:price|rate|bhav)s?|(?:price|rate|bhav) of (?:gold|silver|petrol|diesel|fuel|oil|bitcoin|dollar|rupee|dirham|euro))\b""")
    private val SCORE = Regex("""(?i)\b(?:live score|match score|cricket score|football score|score of the|who won (?:the|yesterday|today|last))\b""")
    /** Work with words, or about XARVIS and its projects: no lookup needed. */
    private val OTHER = Regex("""(?i)\b(?:write|story|poem|song|joke|explain|meaning|mean|translate|remind|remember|draft|spell|xarvis|codex|project|desk|game)\b""")

    fun needsInternet(message: String): Boolean {
        val t = message.trim()
        if (t.length !in 4..160 || OTHER.containsMatchIn(t)) return false
        return listOf(NEWS, WEATHER, PRICE, SCORE).any { it.containsMatchIn(t) }
    }

    private val DENIES = Regex("""(?i)\b(?:no|without|don't have|do not have|need|needs|not connected to the|can't (?:access|reach|use) the|cannot (?:access|reach|use) the|unable to (?:access|reach) the)\b[^.!?]{0,30}\b(?:internet|connection|real-time|live)\b|\boffline\b""")
    private val CLAIMS = Regex("""(?i)\b(?:reported|reportedly|announced|according to|took place|breaking|headlines? (?:is|are|was|were)|happened (?:is|was)|residents|officials|police|\d{1,2}(?::\d{2})? ?(?:am|pm)|\d+ (?:people|dirhams|injured|killed|km))\b|https?://""")

    /** Words a clause may begin with that say nothing by themselves; what follows them still has to hold. */
    private val FILLER = Regex("""(?i)^(?:(?:(?:i'm |i am )?(?:so |very |really )?sorry|(?:my )?apologies|unfortunately|sir|okay|ok|right now|currently|at the moment|then|and|so|but|or|also|just|please)\b[ ,]*)+""")
    /** Where one statement ends and the next can begin. */
    private val JOINTS = Regex("""(?i)\s*[,;:()\u2013\u2014]\s*|\s+-+\s+|\s+(?:and|but|so|because|since|as (?!soon|an? )|although|though|however|while|whereas|after|before|until|till|that|which|who|where)\s+""")
    /** What a clause beside the denial may be: what I can't do, an offer, advice, or the connection coming back. */
    private val HARMLESS = Regex("""(?i)^(?:i (?:can't|cannot|can not|don't|do not|won't|will not|couldn't|am unable|am not able)(?! believe)\b|i(?:'ll| will| can| could| am happy to|'d be happy to) (?:be (?:happy|glad|able)|help|check|look|tell you once|try|get|find|answer once|do (?:it|that))\b|i'm (?:unable|not able|happy to|online|back)\b|you (?:can|could|may|might|will need|need|should)(?: also| want| still| try)*(?: to)? (?:check|look|ask|turn|connect|try|see|open|visit|search|switch)\b|(?:ask|try|check|turn|connect|let me know|look|open|visit|switch)\b|(?:once|when|if|as soon as|after)?\s*(?:it's|it is|it comes|you're|you are|you (?:get|have|connect|want|need|like)|we're|i'm|i am|i have|there's|there is|(?:the|your|this|my|its) (?:internet|connection|wi-?fi|network|phone|data|signal))\b(?=.*\b(?:back|online|connected|connection|internet|wi-?fi|network|works?|working|want|need|like|returns?|restored|again)\b)|no (?:ai )?(?:model|brain)\b)""")
    private val ASKS = Regex("""(?i)^(?:would you|do you|shall i|should i|can i|is there anything|how (?:can|may) i|how about something|what (?:else|would you))\b""")

    /**
     * A brain's answer that says it can't know, and tells nothing as news after all. Every clause has to be a denial,
     * an offer, advice or a question; whatever else it says is a claim, wherever it stands (Codex, 30 and 31 Dec 2026).
     */
    fun honest(answer: String): Boolean {
        val sentences = answer.replace('\u2019', '\'').split(Regex("""(?<=[.!?])\s+|\n+""")).map { it.trim(' ', '*', '-', '"') }.filter { it.any(Char::isLetter) }
        if (CLAIMS.containsMatchIn(answer) || sentences.none { DENIES.containsMatchIn(it) }) return false
        return sentences.all { sentence ->
            if (sentence.endsWith('?') && ASKS.containsMatchIn(sentence)) return@all true
            sentence.trimEnd('.', '!', '?').split(JOINTS).map { it.trim().replace(FILLER, "").trim() }.filter { it.contains(' ') }      // (one word tells nothing: "look that up")
                .all { DENIES.containsMatchIn(it) || HARMLESS.containsMatchIn(it) }
        }
    }
}
