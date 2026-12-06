package com.xarvis.ai.agent

/**
 * "Send me the ComicsVerse blueprint from my S22" (6 Dec 2026, Rex on the G-Tab: "I want rex comicsverse blue
 * print file from s22"): the other phone looks through the folders Rex shared with its XARVIS (☰ → Search folders)
 * by file and folder names and sends the matches back over the link. Pure, tested; the asking is in XarvisAgent.
 */
object FileFromPhone {
    private val LEAD = Regex("""(?i)^(?:(?:hey\s+)?[xj]arvis[,\s]+)?(?:please\s+|can\s+you\s+|could\s+you\s+|now\s+)*""")
    private val ASK = Regex(
        """(?i)^(?:(?:send|get|bring|fetch|give|share|copy|transfer|grab|pull)(?:\s+(?:me|us|it|here|over))*|i\s+(?:want|need)|i'd\s+like)\s+(.+)$""",
    )
    /** "send me the photos from my S22" is the photo gallery's, not a file search. */
    private val PHOTO_WORDS = setOf(
        "photo", "photos", "picture", "pictures", "pic", "pics", "image", "images", "recent", "latest", "last", "new",
        "my", "the", "few", "some", "all", "gallery", "camera", "a", "of",
    )
    /** Nothing named at all: "send me from my S22". */
    private val NOTHING = setOf("me", "us", "it", "here", "over", "something", "stuff", "file", "files")
    private val LEADING_ARTICLE = Regex("""(?i)^(?:the|my|a|an|that|this)\s+""")

    /**
     * The words to look for, or null when [message] isn't asking for a file from the other phone.
     * [deviceWords]: words of the linked phones' names ("s22", "tab"), not this phone's.
     */
    fun parse(message: String, deviceWords: Set<String>): String? {
        if (deviceWords.isEmpty()) return null
        val t = message.trim().trimEnd('.', '!', '?').trim()
        val dw = deviceWords.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        // "… from my S22", "… from the G-tab", "… from Rex's S22 Ultra phone" — at the end.
        val from = Regex(
            """(?i)\s+from\s+(?:my\s+|the\s+)?(?:(?:[\p{L}\p{N}]+'s\s+)?(?:[\p{L}\p{N}]-)?(?:$dw)(?:'s)?\s*){1,3}(?:phone|mobile|device)?\s*$""",
        )
        val m = from.find(t) ?: return null
        val before = t.substring(0, m.range.first).replace(LEAD, "").trim()
        var what = ASK.matchEntire(before)?.groupValues?.get(1)?.trim() ?: return null
        while (LEADING_ARTICLE.containsMatchIn(what)) what = what.replace(LEADING_ARTICLE, "")
        what = what.trim().trimEnd(',', ':')
        if (what.isBlank()) return null
        val words = what.lowercase().split(Regex("""[^\p{L}\p{N}]+""")).filter { it.isNotBlank() }
        if (words.isEmpty() || words.all { it in PHOTO_WORDS } || words.all { it in NOTHING }) return null
        return what
    }
}
