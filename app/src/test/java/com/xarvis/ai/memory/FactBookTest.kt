package com.xarvis.ai.memory

import com.xarvis.ai.memory.MemoryCommands.Cmd
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FactBookTest {
    private val facts = listOf("your car is white", "your sister's name is Sara", "your brother's name is Ali", "you like strong tea")

    @Test fun `forgotten stays forgotten until told again`() {
        val marks = mapOf(FactBook.mark("Your car is white.") to 100L)
        assertTrue(FactBook.forgotten(marks, "your car is white", 50))  // the other phone's old copy
        assertTrue(FactBook.forgotten(marks, "your  car is White", 100))
        assertFalse(FactBook.forgotten(marks, "your car is white", 101)) // told again
        assertFalse(FactBook.forgotten(marks, "your car is black", 50))
        assertFalse(FactBook.mark("your car is white").contains("car"))
    }

    @Test fun `marks of both phones, latest wins`() {
        assertEquals(mapOf("a" to 5L, "b" to 9L, "c" to 1L), FactBook.merge(mapOf("a" to 5L, "b" to 2L), mapOf("a" to 3L, "b" to 9L, "c" to 1L)))
    }

    @Test fun `finds the one meant, or asks`() {
        assertEquals(listOf(0), FactBook.find(facts, "my car"))
        assertEquals(listOf(1), FactBook.find(facts, "my sister's name"))
        assertEquals(listOf(1, 2), FactBook.find(facts, "name"))
        assertEquals(emptyList<Int>(), FactBook.find(facts, "my bank card"))
        assertEquals(emptyList<Int>(), FactBook.find(facts, "it is"))
        assertEquals(listOf(3), FactBook.find(facts, "You like strong tea."))
    }

    @Test fun `the message that taught it goes too`() {
        assertTrue(FactBook.taught("remember that my car is white", "your car is white"))
        assertFalse(FactBook.taught("wash my car, it's white", "your car is white"))
        assertFalse(FactBook.taught("remember my car is white and old", "your car is white"))
    }

    @Test fun `with too many facts, the ones about the question stay`() {
        val many = (1..50).map { "newer fact number $it about nothing" } + "your blood group is unusual"
        val got = FactBook.pick(many, "what is my blood group", 300)
        assertTrue("your blood group is unusual" in got)
        assertTrue(got.sumOf { it.length + 3 } <= 300)
        assertEquals(facts, FactBook.pick(facts, "anything", 3000))
    }

    @Test fun `commands`() {
        fun p(s: String) = MemoryCommands.parse(s)
        assertEquals(Cmd.Remember("my car is white"), p("remember that my car is white"))
        assertEquals(Cmd.Remember("my sister's name is Sara"), p("Xarvis, remember my sister's name is Sara"))
        assertEquals(Cmd.Remember("meri gaadi safed hai"), p("yaad rakho ki meri gaadi safed hai"))
        for (s in listOf("what do you remember about me?", "What do you remember", "show my memories", "list memories", "mere bare me kya yaad hai")) assertEquals(s, Cmd.List, p(s))
        assertEquals(Cmd.Forget("my car is white", null), p("forget that my car is white"))
        assertEquals(Cmd.Forget("my car", null), p("forget about my car."))
        assertEquals(Cmd.Forget("", 3), p("forget number 3"))
        assertEquals(Cmd.Forget("", 12), p("delete memory number 12"))
        assertEquals(Cmd.Forget("meri gaadi", null), p("meri gaadi bhool jao"))
        assertEquals(Cmd.ForgetAll, p("forget everything"))
        assertEquals(Cmd.ForgetAll, p("delete all my memories"))
        assertEquals(Cmd.Correct("", 2, "my car is black"), p("correct memory 2 to my car is black"))
        assertEquals(Cmd.Correct("my car", null, "my car is black"), p("change the memory about my car to: my car is black"))
        for (s in listOf(
            "forget it", "forget that", "forget about it", "don't forget my car", "remember to call Ali", "remember when we met?",
            "remember my car is white?", "remember me", "do you remember my car?", "remember my password is 1234 abc",
            "forget the wifi network", "forget what I said", "did you forget my car", "what do you remember about Gandhi", "I forgot my keys",
        )) assertNull(s, p(s))
    }
}
