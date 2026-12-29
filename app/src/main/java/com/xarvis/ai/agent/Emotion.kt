package com.xarvis.ai.agent

/**
 * Reads the emotional tone of what Rex says so XARVIS can answer like a human would — calm and
 * reassuring when he's in trouble, warm when he's down, glad when he's happy. A light heuristic
 * (English + Hinglish + a few emoji), checked most-urgent first. Used to colour both the words
 * (a short note added to the brain's prompt) and the spoken voice (pitch and pace).
 */
object Emotion {
    enum class Tone { DISTRESS, ANXIOUS, SAD, FRUSTRATED, EXCITED, JOY, NEUTRAL }

    private val DISTRESS = Regex("""(?i)\b(help me|i'?m in (?:trouble|danger|a situation)|in a situation|emergency|accident|he'?s hurt|she'?s hurt|i'?m hurt|bleeding|can'?t breathe|not breathing|save me|rescue|sos|robbed|attack(?:ed|ing)?|fire!|drowning|bachao|bacha lo|khatra|madad)\b""")
    private val ANXIOUS = Regex("""(?i)\b(anxious|anxiety|worried|worry|nervous|panic\w*|stressed|overwhelm\w*|can'?t sleep|overthinking|scared|afraid|ghabra\w*|pareshan|dar lag)\b""")
    private val SAD = Regex("""(?i)\b(sad|depress\w*|(?:i'?m|i am|feel(?:ing)?|feels) (?:so |very |really |a bit |too |quite |all )?(?:down|low|alone)|lonely|crying|heartbroken|miserable|hopeless|unhappy|udaas|dukhi|rona)\b|😢|😭|💔|😞""")
    private val FRUSTRATED = Regex("""(?i)\b(frustrat\w*|annoyed|annoying|angry|furious|fed up|pissed|irritat\w*|hate this|so done|ugh|argh|gussa|chidh|bakwaas|bekaar)\b|😠|😡|🤬""")
    private val EXCITED = Regex("""(?i)\b(excited|can'?t wait|thrilled|pumped|hyped|let'?s go|lets go|finally|woohoo|yess+)\b|🎉|🔥|🚀|🤩""")
    private val JOY = Regex("""(?i)\b(happy|so happy|great news|good news|awesome|amazing|wonderful|yay+|love (?:it|this)|brilliant|fantastic|khush|mazaa|zabardast|badhiya)\b|😍|😄|😁|😊|🥳""")

    fun detect(message: String): Tone = if (DISTRESS.containsMatchIn(message)) Tone.DISTRESS else mood(NOT.replace(message.replace('’', '\''), " "))

    /** "I'm not angry", "no longer sad": the word is there, the feeling isn't. */
    private val NOT = Regex("""(?i)\b(?:not|never|no longer|isn't|wasn't|don't feel|don't be)\s+(?:(?:at all|really|so|very|that|too|even|feeling|a bit)\s+)*[\p{L}]+""")

    private fun mood(message: String): Tone = when {
        ANXIOUS.containsMatchIn(message) -> Tone.ANXIOUS
        SAD.containsMatchIn(message) -> Tone.SAD
        FRUSTRATED.containsMatchIn(message) -> Tone.FRUSTRATED
        EXCITED.containsMatchIn(message) -> Tone.EXCITED
        JOY.containsMatchIn(message) -> Tone.JOY
        else -> Tone.NEUTRAL
    }

    /** A short note added before the message so the brain answers with the right human warmth. */
    fun promptHint(tone: Tone): String = hint(tone).let { if (it.isEmpty() || tone == Tone.DISTRESS) it else it + GUESS }

    private fun hint(tone: Tone): String = when (tone) {
        Tone.DISTRESS -> "(Rex may be distressed or in trouble. Be calm, steady and reassuring, keep it short, and ask what he needs or tell him what you're doing. No jokes.)"
        Tone.ANXIOUS -> "(Rex may be anxious or worried. Be calm and reassuring; steady him, gently. Go easy on the wit.)"
        Tone.SAD -> "(Rex may be feeling down. Be warm, gentle and genuinely supportive; don't be chirpy or crack jokes.)"
        Tone.FRUSTRATED -> "(Rex may be frustrated. Stay calm and grounded, take what went wrong seriously, then actually help — no lectures.)"
        Tone.EXCITED -> "(Rex may be excited. Match his energy a little; be upbeat and glad with him.)"
        Tone.JOY -> "(Rex may be happy. Share his warmth; be genuinely pleased for him.)"
        Tone.NEUTRAL -> ""
    }

    /** Goes with every hint but the one for an emergency: it is a guess from a few words. */
    private const val GUESS = " (That's a guess from his words and may be wrong: let it shape your tone, and never tell him how he feels.)"

    sealed interface Correction {
        /** "I'm not sad": that guess was wrong, so it isn't made again today. */
        data class Wrong(val tone: Tone) : Correction
        data object Off : Correction
        data object On : Correction
    }

    private val WRONG = Regex("""(?i)^(?:(?:xarvis|jarvis|no|hey)[, ]+)*(?:i'?m|i am|i was|i'm really) (?:not|never|no longer) (?:(?:at all|really|so|very|that|even|feeling) )*(\p{L}+)(?: (?:at all|now|today|bro|really|just (?:tired|busy|joking)))*[.! ]*$""")
    private val OFF = Regex("""(?i)^(?:(?:xarvis|jarvis)[, ]+)?(?:please )?(?:(?:stop|don'?t) (?:guess(?:ing)?|judg(?:e|ing)|read(?:ing)?|analy[sz](?:e|ing)) (?:how i feel|my (?:mood|feelings|emotions))|(?:turn|switch) off (?:mood|emotion)s?(?: guessing| detection)?)[.! ]*$""")
    private val ON = Regex("""(?i)^(?:(?:xarvis|jarvis)[, ]+)?(?:please )?(?:(?:guess|notice) (?:how i feel|my (?:mood|feelings))(?: again)?|(?:turn|switch) on (?:mood|emotion)s?(?: guessing| detection)?)[.! ]*$""")

    fun correction(message: String): Correction? {
        val t = message.trim().replace('’', '\'')
        if (OFF.matches(t)) return Correction.Off
        if (ON.matches(t)) return Correction.On
        val word = WRONG.matchEntire(t)?.groupValues?.get(1) ?: return null
        return mood("I'm $word").takeIf { it != Tone.NEUTRAL }?.let { Correction.Wrong(it) }
    }

    /** Voice pitch multiplier for the tone (subtle). */
    fun pitchScale(tone: Tone): Float = when (tone) {
        Tone.DISTRESS, Tone.FRUSTRATED -> 0.97f
        Tone.ANXIOUS -> 0.98f
        Tone.SAD -> 1.0f
        Tone.JOY -> 1.05f
        Tone.EXCITED -> 1.08f
        Tone.NEUTRAL -> 1.0f
    }

    /** Voice speed multiplier for the tone (subtle). */
    fun rateScale(tone: Tone): Float = when (tone) {
        Tone.DISTRESS, Tone.ANXIOUS -> 0.95f
        Tone.SAD -> 0.92f
        Tone.FRUSTRATED -> 0.96f
        Tone.JOY -> 1.04f
        Tone.EXCITED -> 1.08f
        Tone.NEUTRAL -> 1.0f
    }
}
