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

    /** What may stand beside the denial: sorry, please, an offer, a question. Anything else tells something. */
    private val POLITE = Regex("""(?i)^(?:(?:i'm |i am )?sorry|apologies|please|once|when|if|as soon as|you (?:can|could|may|might)|ask|try|check|turn|connect|let me know|sir|okay|i (?:can't|cannot|can not|don't|do not|won't|am unable|can help|can check|can look|could)|i'm (?:unable|not able|happy)|i'll|would you|do you|is there|how|what)\b""")
    /** "I'm offline, but a storm hit Dubai": news after all, unless the rest is about what he or XARVIS can do. */
    private val TURNS = Regex("""(?i)(?:\b(?:but|however|although|though)\b|[;:\u2013\u2014])[ ,]*(?!(?:i (?:can't|cannot|don't|won't|can help|can check|can look|could)|i'll|i'm (?:happy|unable)|you (?:can|could|may|might)|if|once|when|please|ask|try|check)\b)\S""")
    private val HEARSAY = Regex("""(?i)\b(?:i (?:heard|know|think|believe|read|saw|can say|can tell you)|apparently|it seems|there (?:was|were|has been|have been|is|are) (?!no\b))""")

    /** A brain's answer that says it can't know, and doesn't tell anything as news after all, in any of its sentences. */
    fun honest(answer: String): Boolean {
        val sentences = answer.replace('\u2019', '\'').split(Regex("""(?<=[.!?])\s+|\n+""")).map { it.trim(' ', '*', '-', '"') }.filter { it.any(Char::isLetter) }
        return sentences.any { DENIES.containsMatchIn(it) } &&
            sentences.all { (DENIES.containsMatchIn(it) || POLITE.containsMatchIn(it)) && !TURNS.containsMatchIn(it) && !HEARSAY.containsMatchIn(it) && !CLAIMS.containsMatchIn(it) }
    }
}
