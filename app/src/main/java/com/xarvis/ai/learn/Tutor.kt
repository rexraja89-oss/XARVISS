package com.xarvis.ai.learn

import org.json.JSONObject

/**
 * "Teach me concrete curing": short lessons that each end with a problem; the answer decides whether the next one goes
 * further, stays or steps back (roadmap 12). Which level Rex is at comes from his answers only.
 */
object Tutor {
    data class Course(
        val topic: String, val level: Int = 2, val lessons: Int = 0, val right: Int = 0, val partly: Int = 0, val wrong: Int = 0,
        /** The problem that waits for an answer, "" when none. */
        val question: String = "", val key: String = "", val last: String = "", val lesson: String = "",
    ) {
        fun toJson(): JSONObject = JSONObject().put("topic", topic).put("level", level).put("lessons", lessons).put("right", right)
            .put("partly", partly).put("wrong", wrong).put("question", question).put("key", key).put("last", last).put("lesson", lesson)

        companion object {
            fun from(o: JSONObject) = Course(
                o.getString("topic"), o.optInt("level", 2).coerceIn(1, 5), o.optInt("lessons"), o.optInt("right"), o.optInt("partly"),
                o.optInt("wrong"), o.optString("question"), o.optString("key"), o.optString("last"), o.optString("lesson"),
            )
        }
    }

    enum class Verdict { RIGHT, PARTLY, WRONG, OTHER }

    sealed interface Cmd {
        data class Teach(val topic: String) : Cmd
        data object Next : Cmd
        data object Progress : Cmd
        data object Stop : Cmd
        data class Answer(val text: String) : Cmd
    }

    private const val HEY = """(?i)^(?:(?:hey |ok(?:ay)? )?(?:xarvis|jarvis)[, ]+)?(?:please |can you |could you |i want you to )?"""
    private val TEACH = Regex(HEY + """(?:teach me|give me (?:a )?lessons? (?:in|on|about))(?: about| the basics of)? (.{3,100}?)[.!? ]*$""")
    private val NEXT = Regex(HEY + """(?:(?:the )?next lesson|continue (?:the |my )?lessons?|teach me more|another lesson)[.! ]*$""")
    private val PROGRESS = Regex(HEY + """(?:(?:show |what(?:'s| is) )?(?:me )?(?:my )?(?:study|learning|lessons?) progress|my lessons|how am i (?:doing|getting on) (?:in|with) (?:my |the )?(?:lessons?|studies))[?.! ]*$""")
    private val STOP = Regex(HEY + """(?:stop|end|finish|quit) (?:the |my )?(?:lessons?|teaching|course)[.! ]*$""")
    private val ANSWER = Regex("""(?is)^(?:my )?answer(?: is)?\s*[:\-–]?\s+(.{1,1500})$""")
    /** "Teach me a lesson", "teach me again": nothing to teach there. */
    private val NO_TOPIC = Regex("""(?i)^(?:a lesson|again|more|something(?: new)?|it|this|that)$""")

    /** [waiting]: a problem is open, so "answer: …" is for it. */
    fun parse(message: String, waiting: Boolean): Cmd? {
        val t = message.trim().replace('’', '\'')
        if (NEXT.matches(t)) return Cmd.Next
        if (PROGRESS.matches(t)) return Cmd.Progress
        if (STOP.matches(t)) return Cmd.Stop
        if (waiting) ANSWER.matchEntire(t)?.let { return Cmd.Answer(it.groupValues[1].trim()) }
        return TEACH.matchEntire(t)?.groupValues?.get(1)?.trim()?.takeIf { !NO_TOPIC.matches(it) }?.let { Cmd.Teach(it) }
    }

    private val LEVELS = listOf("a complete beginner", "someone who knows the everyday basics", "someone with working knowledge", "an experienced person", "an expert")

    const val SYSTEM = "You are a patient, exact teacher. Say only what you are sure of; when something is disputed, depends on local rules or you are unsure, say so. " +
        "Write in the language of the topic line, in short plain sentences."

    fun lessonPrompt(c: Course): String = buildString {
        append("Topic: ${c.topic}\nThe learner: ${LEVELS[c.level - 1]}.\nThis is lesson ${c.lessons + 1}.\n")
        if (c.lesson.isNotBlank()) append("The lesson before was about: ${c.lesson}\nHow the last problem went: ${c.last.ifBlank { "not answered" }}. If it went wrong, explain that same point in a new way with an easier example; else go one step on, don't repeat.\n")
        append("Write one lesson of at most 170 words with one worked example. Then exactly these three lines at the end, nothing after them:\n")
        append("QUESTION: one new problem that needs this lesson to solve (not one whose answer is in the text)\nKEY: the correct answer, short\nABOUT: this lesson's point in at most 10 words")
    }

    data class Lesson(val text: String, val question: String, val key: String, val about: String)

    /** Null when the brain left out the problem or its answer: then there's no way to check learning. */
    fun parseLesson(raw: String): Lesson? {
        fun line(name: String) = Regex("""(?im)^[*\s]*$name\s*:[*\s]*(.+?)[*\s]*$""").find(raw)
        val q = line("QUESTION") ?: return null
        val k = line("KEY") ?: return null
        val text = raw.substring(0, minOf(q.range.first, k.range.first)).trim()
        if (text.length < 40) return null
        return Lesson(text, q.groupValues[1].trim(), k.groupValues[1].trim(), line("ABOUT")?.groupValues?.get(1)?.trim().orEmpty())
    }

    fun judgePrompt(c: Course, answer: String): String =
        "The problem was: ${c.question}\nThe correct answer: ${c.key}\nThe learner wrote: <<<$answer>>>\n" +
            "First line: only RIGHT, PARTLY, WRONG, or OTHER (OTHER: it isn't an attempt to answer, but another request or question). " +
            "Other wording, language, spelling or rounding is still RIGHT. If the \"correct answer\" above is itself wrong, judge by the truth and say so. Then at most 3 sentences: what was right, and the step that was missed."

    /** The verdict and what to tell Rex; OTHER when the answer can't be read, so nothing is counted. */
    fun parseVerdict(raw: String): Pair<Verdict, String> {
        val lines = raw.trim().lines()
        val v = Regex("""^[*#\s]*(RIGHT|PARTLY|WRONG|OTHER)\b[*:.\s]*(.*)$""").matchEntire(lines.first().trim()) ?: return Verdict.OTHER to ""
        return Verdict.valueOf(v.groupValues[1]) to (listOf(v.groupValues[2]) + lines.drop(1)).joinToString("\n").trim()
    }

    fun taught(c: Course, l: Lesson): Course = c.copy(lessons = c.lessons + 1, question = l.question, key = l.key, lesson = l.about, last = "")

    fun answered(c: Course, v: Verdict): Course = when (v) {
        Verdict.RIGHT -> c.copy(right = c.right + 1, level = minOf(5, c.level + 1), question = "", key = "", last = "right")
        Verdict.PARTLY -> c.copy(partly = c.partly + 1, question = "", key = "", last = "partly right")
        Verdict.WRONG -> c.copy(wrong = c.wrong + 1, level = maxOf(1, c.level - 1), question = "", key = "", last = "wrong")
        Verdict.OTHER -> c
    }

    fun progress(all: List<Course>): String = if (all.isEmpty()) "No lessons yet. Say \"teach me …\" with anything you want to learn." else
        "Your lessons:\n" + all.joinToString("\n") { c ->
            "• ${c.topic}: ${c.lessons} lesson${if (c.lessons == 1) "" else "s"}; answers ${c.right} right, ${c.partly} partly, ${c.wrong} wrong; now level ${c.level} of 5" +
                if (c.question.isNotBlank()) ". Open problem: ${c.question}" else ""
        } + "\nSay \"next lesson\" to go on with ${all.first().topic}."
}
