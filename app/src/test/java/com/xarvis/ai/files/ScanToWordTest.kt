package com.xarvis.ai.files

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** All names and numbers here are invented (the passport lines are the public ICAO example). */
class ScanToWordTest {

    private fun l(text: String, left: Int, top: Int, width: Int = text.length * 10, height: Int = 20) =
        ScanLine(text, left, top, left + width, top + height)

    @Test fun asksForWord() {
        for (s in listOf("Just change it in word and return", "convert this to word", "make it a docx", "PDF to Word file please, convert", "word", "to word", "I want this in word", "make it editable"))
            assertTrue(s, ScanCheck.wantsWord(s))
        for (s in listOf("what does it say", "find the word tax and change nothing else in the report", "don't change it to word", "summarise in 50 words", "what is this word"))
            assertFalse(s, ScanCheck.wantsWord(s))
        assertTrue(ScanCheck.wantsWordAgain("now change it to word"))
        assertFalse(ScanCheck.wantsWordAgain("make a packing list in word"))
        assertTrue(ScanCheck.wantsAllTyped("change everything to text in Word"))
        assertFalse(ScanCheck.wantsAllTyped("just change it in word and return"))
    }

    @Test fun papersStayPictures() {
        val passport = listOf(l("REPUBLIC OF EXAMPLE", 100, 50), l("L898902C36UTO7408122F1204159ZE184226B<<<<<10", 50, 500))
        assertTrue(ScanLayout.isOfficial(passport))
        assertTrue(ScanLayout.isOfficial(listOf(l("TO WHOM IT", 100, 10), l("MAY CONCERN", 240, 10), l("This is to certify that Mr. A Person", 20, 80))))
        val cv = listOf("Objective", "Work Experience", "Technical Skills", "Passport No - A1234567", "Date of Birth: 1 Jan 1990", "1 year certificate course").mapIndexed { i, s -> l(s, 20, i * 40) }
        assertFalse(ScanLayout.isOfficial(cv))
        assertTrue(ScanLayout.isUnreadable(listOf(l("Hello", 0, 0))))
    }

    @Test fun twoColumnsStayApart() {
        val left = listOf("A PERSON", "OBJECTIVE", "To work well.", "SKILLS", "Wiring").mapIndexed { i, s -> l(s, 50, 100 + i * 100) }
        val right = (0 until 10).map { l("Line number $it of the long right side", 400, 80 + it * 60, 500) }
        val parts = ScanLayout.parts(left + right, 1000)
        val c = parts.single() as PagePart.Columns
        assertEquals("A PERSON", c.left.first().text)
        assertTrue(c.left.first().bold)
        assertTrue(c.right.all { it.text.startsWith("Line") })
        assertTrue(c.leftShare in 0.2f..0.45f)
    }

    @Test fun linesBecomeParagraphs() {
        val p = ScanLayout.paras(listOf(
            l("During this time we found them very", 50, 100, 500), l("dedicated to the work.", 50, 125, 300),
            l("• Active member in managing the", 50, 200, 480), l("TECH-EXPO.", 75, 225, 120),
            l("• Second point", 50, 250, 200),
        ), 20)
        assertEquals(listOf("During this time we found them very dedicated to the work.", "Active member in managing the TECH-EXPO.", "Second point"), p.map { it.text })
        assertEquals(listOf(false, true, true), p.map { it.bullet })
    }

    @Test fun aTableStaysATable() {
        val rows = listOf(listOf("Item", "Amount", "Price"), listOf("Cable", "3", "20"), listOf("Lamp", "10", "5"))
        val lines = rows.flatMapIndexed { r, cells -> cells.mapIndexed { c, s -> l(s, 50 + c * 200, 100 + r * 30, 60) } }
        assertEquals(rows, (ScanLayout.parts(lines, 700).single() as PagePart.Grid).rows)
    }

    @Test fun passportNumbersAreCompared() {
        val mrz = "P<UTOERIKSSON<<ANNA<MARIA<<<<<<<<<<<<<<<<<<<\nL898902C36UTO7408122F1204159ZE184226B<<<<<10"
        assertEquals(ScanCheck.Passport("L898902C3", LocalDate.of(2012, 4, 15)), ScanCheck.passport(mrz))
        assertNull(ScanCheck.passport(mrz.replace("L898902C36", "L898902C46")))
        val notes = ScanCheck.notes("Passport No - A1234567\n+971 50 000 0001\n0500000001\n0500000002", mrz, LocalDate.of(2012, 1, 1))
        assertEquals(3, notes.size)
        assertTrue(notes[0], "A1234567" in notes[0] && "L898902C3" in notes[0])
        assertTrue(notes[1], "runs out soon" in notes[1])
        assertTrue(notes[2], "2 different" in notes[2])
    }

    @Test fun wordFileCanBeReadBack() {
        val docx = OfficeFiles.scanDocx(listOf(
            OfficeFiles.ScanPage.Typed(listOf(
                PagePart.Text(listOf(Para("A & B", 18, bold = true, centered = true))),
                PagePart.Columns(0.3f, listOf(Para("left")), listOf(Para("right", bullet = true))),
                PagePart.Grid(listOf(listOf("a", "b", "c"), listOf("1", "2"))),
            )),
            OfficeFiles.ScanPage.Picture(byteArrayOf(1, 2, 3), 100, 200),
        ))
        val text = OfficeFiles.docxText(docx)
        for (s in listOf("A & B", "left", "right", "a", "2")) assertTrue(s, s in text)
    }
}
