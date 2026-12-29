package com.xarvis.ai.llm

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PanelTest {
    private class B(override val label: String, override val free: Boolean = true, val say: suspend (String, String) -> String) : Brain {
        val heard = java.util.Collections.synchronizedList(mutableListOf<String>())
        override val id get() = label
        override val keyHint = ""
        override fun hasKey() = true
        override fun saveKey(key: String) = Unit
        override fun clearKey() = Unit
        override suspend fun chat(systemPrompt: String, message: String, maxTokens: Int): String {
            heard += message
            return say(systemPrompt, message)
        }
    }
    private fun chairing(system: String) = system.startsWith("You lead")

    @Test fun independentAnswersThenOneComparison() = runBlocking {
        val a = B("A") { s, _ -> if (chairing(s)) "ANSWER: 42\nDISAGREED: B said 41; page 1 supports 42\nNOT SURE: nothing important\nSOURCES: 1" else "forty-two" }
        val b = B("B") { _, _ -> "forty-one" }
        val paid = B("Paid", free = false) { _, _ -> error("costs money") }
        val r = Panel.ask(listOf(paid, a, b), "how many?", "1. page")
        assertTrue(paid.heard.isEmpty())
        assertFalse("nobody sees the others' answers first", b.heard.any { "forty-two" in it })
        val shown = Panel.show(r, listOf("https://x.example/1"))
        assertEquals("42\n\nWhere they disagreed: B said 41; page 1 supports 42\n\nSources:\n1. https://x.example/1\n\nCouncil: A, B answered. Compared by A.", shown)
        // The chair gets the answers without names.
        assertTrue("Answer A:\nforty-two\n\nAnswer B:\nforty-one" in a.heard.last())
    }

    @Test fun aMissingBrainIsNamedAndReplaced() = runBlocking {
        val r = Panel.ask(
            listOf(B("A") { _, _ -> "one" }, B("B") { _, _ -> error("down") }, B("C") { _, _ -> "" }, B("D") { s, _ -> if (chairing(s)) "ANSWER: one" else "one too" }),
            "q?",
        )
        assertEquals(setOf("A", "D"), r.seats.filter { it.answer != null }.map { it.name }.toSet())
        assertTrue(Panel.attendance(r), "missing: B (failed)" in Panel.attendance(r) && "C (empty answer)" in Panel.attendance(r))
    }

    @Test fun oneAnswerIsNotCalledACouncil() = runBlocking {
        val r = Panel.ask(listOf(B("A") { _, _ -> "one" }), "q?")
        assertEquals("one\n\nCouncil: A answered. Only one answered, so nobody checked this.", Panel.show(r))
    }

    @Test fun nobodyToCompareShowsEveryAnswer() = runBlocking {
        val r = Panel.ask(listOf("A", "B").map { n -> B(n) { s, _ -> if (chairing(s)) error("busy") else "$n says so" } }, "q?")
        assertTrue(Panel.show(r).startsWith("A: A says so\n\nB: B says so"))
        assertTrue("Nobody was free to compare" in Panel.show(r))
    }

    @Test fun nobodyThere() {
        try {
            runBlocking { Panel.ask(listOf(B("P", free = false) { _, _ -> "x" }), "q?") }
            fail()
        } catch (e: IllegalStateException) {
            assertEquals("no free brain has a key", e.message)
        }
    }

    @Test fun allAskedAtOnce() = runBlocking {
        val t = System.nanoTime()
        Panel.ask(List(3) { i -> B("$i") { _, _ -> delay(300); "x" } }, "q?")
        assertTrue((System.nanoTime() - t) / 1_000_000 < 1_000) // 300 together + 300 to compare, not 1,200
    }

    @Test fun sayings() {
        assertEquals("is it safe to paint over rust?", Panel.question("Ask the council: is it safe to paint over rust?"))
        assertEquals("is tea better than coffee", Panel.question("xarvis, ask the AI council if is tea better than coffee"))
        assertEquals("nuclear power?", Panel.question("what does the council think about nuclear power?"))
        assertNull(Panel.question("what is a council"))
        assertNull(Panel.question("the council tax is high"))
    }

    @Test fun aCouncilWithoutAQuestion() {
        for (m in listOf("ask the council", "Council", "council:", "consult my council.")) assertTrue(m, Panel.nothingAsked(m))
        for (m in listOf("ask the council why is the sky blue", "city council", "what is a council")) assertFalse(m, Panel.nothingAsked(m))
    }
}
