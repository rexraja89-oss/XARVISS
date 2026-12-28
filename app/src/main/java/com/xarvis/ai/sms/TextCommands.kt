package com.xarvis.ai.sms

import java.security.MessageDigest

/**
 * Commands by ordinary text message, for when this phone has no internet (28 Dec 2026, Rex's idea). Pure rules; [TextRoad]
 * does the work. A message counts only when it comes from Rex's own other number AND carries his secret word:
 * "XARVIS <word> battery". A sender's number can be faked, so the list of jobs is short and harmless on purpose:
 * no money, passwords, codes, unlocking, deleting, opening apps or reading messages. Keep it that way.
 */
object TextCommands {
    enum class Job { WIFI_ON, WHERE, BATTERY, RING, RING_STOP, REMIND }

    sealed interface Read {
        /** An ordinary message, or a stranger's: XARVIS stays silent, so nobody learns that it listens. */
        data object NotForMe : Read
        data object WrongWord : Read
        /** Rex, but no job XARVIS knows. */
        data object Unknown : Read
        data class Do(val job: Job, val text: String = "") : Read
    }

    const val REPLIES_A_DAY = 10
    const val WRONG_WORDS_A_DAY = 5
    private const val REPLY_MAX = 155 // one plain text message is 160 letters

    private val SMS_APPS = setOf("com.samsung.android.messaging", "com.google.android.apps.messaging", "com.android.mms")
    private val SHAPE = Regex("""^xarvis[\s,:]+(\S+)\s+(.+)$""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

    fun read(pkg: String, sender: String, text: String, mine: String, wordHash: String): Read {
        if (pkg !in SMS_APPS || mine.isBlank() || wordHash.isBlank() || !sameSender(sender, mine)) return Read.NotForMe
        val t = text.trim()
        if (!t.startsWith("xarvis", ignoreCase = true)) return Read.NotForMe
        val m = SHAPE.find(t) ?: return Read.WrongWord
        if (hash(m.groupValues[1]) != wordHash) return Read.WrongWord
        return job(m.groupValues[2])
    }

    private fun job(command: String): Read {
        val c = command.trim().trimEnd('.', '!', '?').replace(Regex("""\s+"""), " ")
        val l = c.lowercase().removePrefix("please ")
        fun any(vararg r: String) = r.any { Regex(it).matches(l) }
        return when {
            any("""(turn |switch )?(on )?(the )?wi-?\s?fi( on)?""", """(go|come|come back) online""") -> Read.Do(Job.WIFI_ON)
            any("""where( are you| is my phone)?""", """(your )?location""") -> Read.Do(Job.WHERE)
            any("""(what'?s (your|the) )?battery( level)?""", """status""") -> Read.Do(Job.BATTERY)
            any("""(stop|end) ring(ing)?""", """ring stop""", """stop""") -> Read.Do(Job.RING_STOP)
            any("""ring( loudly| loud| out loud)?""") -> Read.Do(Job.RING)
            l.startsWith("remind") || l.startsWith("set a reminder") || l.startsWith("set reminder") -> Read.Do(Job.REMIND, c)
            else -> Read.Unknown
        }
    }

    /** The sender as the messaging app shows it (a number or a contact's name) against what Rex set, commas between them. */
    fun sameSender(shown: String, mine: String): Boolean = mine.split(',', ';', '\n').any { it.isNotBlank() && sameOne(shown, it) }

    private fun sameOne(shown: String, mine: String): Boolean {
        val a = shown.filter { it.isDigit() }
        val b = mine.filter { it.isDigit() }
        if (mine.none { it.isLetter() }) return b.length >= 7 && a.length >= 7 && shown.none { it.isLetter() } && a.takeLast(9) == b.takeLast(9)
        val clean = { s: String -> s.replace(Regex("[,;\\s]+"), " ").trim().lowercase() }
        return clean(shown) == clean(mine)
    }

    /** Why [word] won't do as the secret word, or null when it's fine. */
    fun wordProblem(word: String): String? = when {
        word.length < 5 -> "Use at least 5 letters or numbers."
        word.any { !it.isLetterOrDigit() } -> "Use only letters and numbers, without spaces."
        word.lowercase() in setOf("xarvis", "password", "secret", "12345", "123456") -> "That word is too easy to guess."
        else -> null
    }

    /** Capitals don't matter: phones like to change the first letter. */
    fun hash(word: String): String =
        MessageDigest.getInstance("SHA-256").digest(("xarvis-sms:" + word.lowercase()).toByteArray()).joinToString("") { "%02x".format(it) }

    /**
     * Plain letters only (one emoji would turn one message into several paid ones) and at most one message long. It never
     * starts with XARVIS, so a reply can't be taken for a command.
     */
    fun reply(text: String): String =
        text.replace('–', '-').replace('—', '-').replace('’', '\'').filter { it in ' '..'~' }.trim().take(REPLY_MAX)

    /** The day's counters; [day] is any number that changes with the date. */
    data class Count(val day: Long = 0, val replies: Int = 0, val wrong: Int = 0) {
        fun on(today: Long) = if (today == day) this else Count(today)
        val mayReply get() = replies < REPLIES_A_DAY
        val blocked get() = wrong >= WRONG_WORDS_A_DAY
    }
}
