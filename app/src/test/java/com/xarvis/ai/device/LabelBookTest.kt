package com.xarvis.ai.device

import org.junit.Assert.assertEquals
import org.junit.Test

class LabelBookTest {
    @Test fun aNameIsReadOnceUntilTheAppOrTheLanguageChanges() {
        val book = LabelBook()
        var reads = 0
        fun ask(stamp: String, name: String) = book.get("a.b/.Main", stamp) { reads++; name }
        assertEquals("Clock", ask("v1|en", "Clock")); assertEquals("Clock", ask("v1|en", "?")); assertEquals(1, reads)
        assertEquals("Uhr", ask("v1|de", "Uhr")); assertEquals("Uhr 2", ask("v2|de", "Uhr 2")); assertEquals(3, reads)
        assertEquals("Calculator", book.get("c.d/.Main", "v1|en") { "Calculator" })
    }
}
