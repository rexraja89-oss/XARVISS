package com.xarvis.ai.files

import com.xarvis.ai.agent.ToolCalls
import com.xarvis.ai.workflow.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneSearchTest {
    @Test fun keepsTheWordsThatMatter() {
        assertEquals(listOf("passport", "number"), PhoneSearch.words("find my passport number in my files"))
    }

    @Test fun matchesFileNames() {
        assertTrue(PhoneSearch.nameMatches("Rex_Passport_Scan.pdf", listOf("passport")))
        assertFalse(PhoneSearch.nameMatches("Visa.pdf", listOf("passport")))
    }

    // 6 Dec 2026: "I want rex comicsverse blue print file from s22" — the PDFs are named by phase, the folders say what they are.
    @Test fun matchesFolderNames() {
        val w = PhoneSearch.words("rex comicsverse blue print file")
        assertEquals(listOf("rex", "comicsverse", "blue", "print"), w)
        assertTrue(PhoneSearch.pathMatches("Rex Comicsverse/RCU Blue Print", "RCU_Phase1_Lineup.pdf", w))
        assertTrue(PhoneSearch.pathMatches("Rex Comicsverse/RCU Blue Print/Mr.Steel Complete Vol pdf", "Vol 1.pdf", w))
        assertFalse(PhoneSearch.pathMatches("Rex Comicsverse/Janwar series", "Ep1.pdf", w))
        // "blueprint" finds "Blue Print", and "blue print" finds "Blueprint".
        assertTrue(PhoneSearch.pathMatches("Rex Comicsverse/RCU Blue Print", "a.pdf", PhoneSearch.words("blueprint")))
        assertTrue(PhoneSearch.pathMatches("Docs", "Blueprint_v2.pdf", PhoneSearch.words("blue print")))
        // Only "RCU Blue Print" shared: 2 of the 4 words are in its path.
        assertEquals(2, PhoneSearch.matchCount("RCU Blue Print", "RCU_Phase1_Lineup.pdf", w))
    }

    @Test fun findsTheLineInsideAFile() {
        val text = "Name: Rex\nPassport No: Z1234567\nExpiry: 03/2029"
        assertEquals(listOf("Passport No: Z1234567 / Expiry: 03/2029"), PhoneSearch.snippetsIn(text, listOf("passport")))
        assertTrue(PhoneSearch.snippetsIn(text, listOf("salary")).isEmpty())
    }

    @Test fun toolLine() {
        assertEquals(listOf(Step.SearchPhone("passport")), ToolCalls.parse("TOOL: search phone passport"))
        assertEquals(listOf(Step.SearchPhone("passport")), ToolCalls.parse("TOOL: search my files for passport"))
    }
}
