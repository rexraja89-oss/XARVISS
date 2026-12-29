package com.xarvis.ai.files

/**
 * What to look at before a converted file goes out. Only facts from the pages themselves, no guessing by a
 * brain: the numbers of a passport's last two lines carry their own check digits.
 */
object ScanCheck {

    /** Rex asks for a Word file: "just change it in word and return", "convert this to word", "make it a docx". */
    fun wantsWord(message: String): Boolean {
        val m = message.lowercase()
        if (Regex("""\b(?:don'?t|do not|never)\b""").containsMatchIn(m)) return false
        val word = Regex("""\bdocx?\b|\bms ?word\b|\bword (?:file|format|document|doc)\b|\b(?:to|in|into|as|a|it) word\b|^\W*word\W*$|\beditable\b""").containsMatchIn(m)
        val verb = Regex("""\b(?:change|convert|turn|make|put|get|give|return|save|export|transform|want|need|write|type|retype)\b|^\W*(?:to|in|into|as)?\s*(?:word|docx?)\W*$""").containsMatchIn(m)
        return word && verb
    }

    /** The same, in a later message about the file sent before: it must point at it ("it", "that file"). */
    fun wantsWordAgain(message: String): Boolean =
        wantsWord(message) && message.length < 90 && Regex("""(?i)\b(?:it|this|that|the (?:file|pdf|scan|cv|document|last one))\b""").containsMatchIn(message)

    /** "everything as text", "retype all pages": certificates too. */
    fun wantsAllTyped(message: String): Boolean =
        Regex("""(?i)\b(?:all|every|everything|each)\b.{0,25}\b(?:text|typed?|editable)\b|\b(?:re)?type\b.{0,12}\b(?:all|every)""").containsMatchIn(message)

    data class Passport(val number: String, val expiry: java.time.LocalDate)

    /** The number and last day from the "<<<" lines of a passport page, only if their check digits are right. */
    fun passport(text: String, today: java.time.LocalDate = java.time.LocalDate.now()): Passport? {
        for (raw in text.lines()) {
            val l = raw.uppercase().filter { it.isLetterOrDigit() || it == '<' }
            val m = Regex("""([A-Z0-9<]{9})(\d)([A-Z<]{3})(\d{6})(\d)([MFX<])(\d{6})(\d)""").find(l) ?: continue
            val (number, c1, _, birth, c2, _, expiry, c3) = m.destructured
            if (digit(number) != c1.toInt() || digit(birth) != c2.toInt() || digit(expiry) != c3.toInt()) continue
            val day = runCatching {
                java.time.LocalDate.of(2000 + expiry.substring(0, 2).toInt(), expiry.substring(2, 4).toInt(), expiry.substring(4, 6).toInt())
            }.getOrNull() ?: continue
            return Passport(number.trimEnd('<'), day)
        }
        return null
    }

    private fun digit(s: String): Int = s.mapIndexed { i, c ->
        val v = when { c == '<' -> 0; c.isDigit() -> c - '0'; else -> c - 'A' + 10 }
        v * intArrayOf(7, 3, 1)[i % 3]
    }.sum() % 10

    /** [typed]: text of the pages now editable; [kept]: text of the pages left as pictures. */
    fun notes(typed: String, kept: String, today: java.time.LocalDate = java.time.LocalDate.now()): List<String> {
        val out = mutableListOf<String>()
        val passport = passport(kept) ?: passport(typed)
        val said = Regex("""(?i)passport\s*(?:no|number|#)?\.?\s*[-:.]*\s*([A-Z]{1,2}\s?\d{6,8})\b""").find(typed)?.groupValues?.get(1)?.uppercase()?.replace(" ", "")
        if (passport != null) {
            if (said != null && said != passport.number) out += "The typed page says passport $said, but the passport in this file is ${passport.number}."
            if (passport.expiry.isBefore(today)) out += "The passport in this file ran out on ${passport.expiry}."
            else if (passport.expiry.isBefore(today.plusMonths(6))) out += "The passport in this file runs out soon: ${passport.expiry}."
        } else if (said != null && Regex("""(?i)\bp<|<{3}|republic of""").containsMatchIn(kept))
            out += "The typed page says passport $said. I couldn't read the number on the passport in this file for sure: compare them yourself."
        val phones = Regex("""\+?\d[\d -]{8,15}\d""").findAll(typed)
            .filter { !Regex("""(?:19|20)\d\d ?- ?(?:19|20)\d\d""").containsMatchIn(it.value) } // 2011-2013
            .map { m -> m.value.filter { it.isDigit() } }
            .filter { it.length in 10..13 }.map { it.takeLast(9) to it }.distinctBy { it.first }.map { it.second }.toList()
        if (phones.size > 1) out += "There are ${phones.size} different phone numbers in it (${phones.take(3).joinToString(", ")}${if (phones.size > 3) "…" else ""}): are all of them right?"
        return out
    }
}
