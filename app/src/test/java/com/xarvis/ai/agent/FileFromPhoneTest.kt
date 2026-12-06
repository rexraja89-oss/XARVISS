package com.xarvis.ai.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileFromPhoneTest {
    private val s22 = setOf("rex", "s22", "ultra", "galaxy")
    private val tab = setOf("tab")

    @Test fun rexsOwnWords() {
        assertEquals("rex comicsverse blue print file", FileFromPhone.parse("I want rex comicsverse blue print file from s22", s22))
    }

    @Test fun commonWays() {
        assertEquals("ComicsVerse blueprint", FileFromPhone.parse("send me the ComicsVerse blueprint from my S22", s22))
        assertEquals("passport scan", FileFromPhone.parse("Xarvis, please get my passport scan from my S22.", s22))
        assertEquals("CV", FileFromPhone.parse("can you bring the CV from Rex's S22 Ultra", s22))
        assertEquals("invoice.pdf", FileFromPhone.parse("I need invoice.pdf from the S22 phone", s22))
        assertEquals("notes", FileFromPhone.parse("fetch notes from my G-tab", tab))
    }

    @Test fun leftAlone() {
        // The photo gallery has its own way.
        assertNull(FileFromPhone.parse("send me the recent photos from my S22", s22))
        assertNull(FileFromPhone.parse("get pictures from s22", s22))
        // Not from the other phone, or not asking for something.
        assertNull(FileFromPhone.parse("send me the blueprint", s22))
        assertNull(FileFromPhone.parse("I want a break from work", s22))
        assertNull(FileFromPhone.parse("what's the battery from my S22", s22))
        assertNull(FileFromPhone.parse("send me from my S22", s22))
        assertNull(FileFromPhone.parse("send me the blueprint from my S22", emptySet()))
    }
}
