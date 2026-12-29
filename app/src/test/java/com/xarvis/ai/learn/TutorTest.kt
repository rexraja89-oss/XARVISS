package com.xarvis.ai.learn

import com.xarvis.ai.learn.Tutor.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TutorTest {
    @Test fun commands() {
        assertEquals(Tutor.Cmd.Teach("concrete curing"), Tutor.parse("Xarvis, teach me about concrete curing.", false))
        assertEquals(Tutor.Cmd.Next, Tutor.parse("next lesson", false))
        assertEquals(Tutor.Cmd.Progress, Tutor.parse("show my study progress", false))
        assertEquals(Tutor.Cmd.Stop, Tutor.parse("stop the lesson", false))
        assertEquals(Tutor.Cmd.Answer("7 days"), Tutor.parse("answer: 7 days", true))
        assertEquals(Tutor.Cmd.Answer("42"), Tutor.parse("my answer is 42", true))
        assertNull(Tutor.parse("answer: 7 days", false))
        for (s in listOf("answer the call", "teach me again", "how do I cure concrete", "I'll teach you a skill", "next song")) assertNull(s, Tutor.parse(s, false))
    }

    private val raw = "Concrete needs water to harden. Keep it wet for a week; drying early makes it weak.\n\n**QUESTION:** A slab dries on day 2. What happens?\nKEY: It ends up weaker\nABOUT: why curing needs water"

    @Test fun aLessonNeedsItsProblem() {
        val l = Tutor.parseLesson(raw)!!
        assertEquals("A slab dries on day 2. What happens?", l.question)
        assertEquals("It ends up weaker", l.key)
        assertTrue("KEY" !in l.text && "QUESTION" !in l.text)
        assertNull(Tutor.parseLesson("Just some text without any problem to solve at the end of it."))
    }

    @Test fun answersSetTheLevel() {
        val c = Tutor.taught(Tutor.Course("curing"), Tutor.parseLesson(raw)!!)
        assertEquals(3, Tutor.answered(c, Verdict.RIGHT).level)
        assertEquals(1, Tutor.answered(Tutor.answered(c, Verdict.WRONG), Verdict.WRONG).level)
        assertEquals(c, Tutor.answered(c, Verdict.OTHER))
        assertTrue("How the last problem went: wrong" in Tutor.lessonPrompt(Tutor.answered(c, Verdict.WRONG)))
        assertEquals(Verdict.PARTLY to "Good start.\nYou missed the water.", Tutor.parseVerdict("**PARTLY** Good start.\nYou missed the water."))
        assertEquals(Verdict.OTHER, Tutor.parseVerdict("I think you did well").first)
    }

    @Test fun theBookKeepsCourses() {
        val book = TutorBook(File.createTempFile("courses", ".json"))
        assertTrue(book.all().isEmpty())
        book.save(Tutor.Course("curing", right = 1, lessons = 1)); book.save(Tutor.Course("Arabic")); book.save(Tutor.Course("Curing", right = 2, lessons = 2))
        assertEquals(listOf("Curing", "Arabic"), book.all().map { it.topic })
        assertTrue(Tutor.progress(book.all()).startsWith("Your lessons:\n• Curing: 2 lessons; answers 2 right"))
    }
}
