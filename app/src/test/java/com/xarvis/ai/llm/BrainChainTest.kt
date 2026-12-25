package com.xarvis.ai.llm

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The backup chain: fall to the next brain on quota/error, and let a different brain review. */
class BrainChainTest {

    /** A fake brain that returns a fixed answer, or throws, so the chain logic is testable offline. */
    private class Fake(
        override val label: String,
        private val reply: String? = null,
        private val error: Exception? = null,
    ) : Brain {
        override val id = label.lowercase()
        override val keyHint = ""
        override fun hasKey() = true
        override fun saveKey(key: String) {}
        override fun clearKey() {}
        override suspend fun chat(systemPrompt: String, message: String, maxTokens: Int): String =
            reply ?: throw (error ?: IllegalStateException("no reply"))
    }

    @org.junit.Before fun awake() = BrainChain.wakeAll()

    @Test fun aBrainThatFailedIsAskedLastForAWhile() = runBlocking {
        var knocks = 0
        val closed = object : Brain by Fake("Gemini") {
            override suspend fun chat(systemPrompt: String, message: String, maxTokens: Int): String { knocks++; throw QuotaReached("limit") }
        }
        val chain = listOf(closed, Fake("Groq", reply = "hello"))
        repeat(5) { assertEquals("Groq", BrainChain.firstAnswer(chain, "sys", "hi") {}.via) }
        assertEquals(1, knocks)
        BrainChain.wakeAll()
        BrainChain.firstAnswer(chain, "sys", "hi") {}
        assertEquals(2, knocks)
    }

    private class Slow(label: String, private val ms: Long, override val free: Boolean = true) : Brain by Fake(label) {
        var asked = 0
        override suspend fun chat(systemPrompt: String, message: String, maxTokens: Int): String { asked++; Thread.sleep(ms); return "from $label" }
    }

    @Test fun aSlowBrainGetsCompanyAndTheFirstAnswerCounts() = runBlocking {
        val slow = Slow("Gemini", 3_000)
        val quick = Slow("Groq", 10)
        val t0 = System.currentTimeMillis()
        val (text, _) = BrainChain.race(listOf(slow, quick), "chat", hedgeMs = 100) { it.chat("s", "m", 10) }
        assertEquals("from Groq", text)
        assertTrue(System.currentTimeMillis() - t0 < 1_500)
        // The slow one is asked last the next time.
        assertEquals(listOf("Groq", "Gemini"), BrainChain.awakeFirst(listOf(slow, quick), "chat").map { it.label })
    }

    @Test fun howASlowBrainReallyEndedIsNoted() = runBlocking {
        val late = object : Brain by Fake("Gemini") {
            override suspend fun chat(systemPrompt: String, message: String, maxTokens: Int): String { Thread.sleep(600); throw QuotaReached("limit") }
        }
        assertEquals("from Groq", BrainChain.race(listOf(late, Slow("Groq", 10)), "chat", hedgeMs = 100) { it.chat("s", "m", 10) }.first)
        assertTrue(BrainChain.healthOf(late).contains("too slow"))
        Thread.sleep(900)
        assertTrue(BrainChain.healthOf(late), BrainChain.healthOf(late).contains("free limit used up"))
    }

    @Test fun aPaidBrainNeverJoinsJustBecauseAFreeOneIsSlow() = runBlocking {
        val slow = Slow("Gemini", 500)
        val paid = Slow("OpenAI", 10, free = false)
        assertEquals("from Gemini", BrainChain.race(listOf(slow, paid), "chat", hedgeMs = 50) { it.chat("s", "m", 10) }.first)
        assertEquals(0, paid.asked)
        val closed = Fake("Groq", error = QuotaReached("limit"))
        assertEquals("from OpenAI", BrainChain.race(listOf(closed, paid), "chat", hedgeMs = 50) { it.chat("s", "m", 10) }.first)
    }

    @Test fun aScreenshotGoesToTheFirstBrainThatSees() = runBlocking {
        val seeing = object : Brain by Fake("Groq") {
            override fun sees() = true
            override suspend fun chatWithImage(systemPrompt: String, message: String, imageB64: String, mime: String, maxTokens: Int) = "I see it"
        }
        val a = BrainChain.firstSight(listOf(Fake("Mistral", reply = "blind"), seeing), "sys", "what is this", "x", "image/png", 100)
        assertEquals("I see it", a.text)
        assertEquals("Groq", a.via)
    }

    @Test fun fallsToTheNextBrainWhenOneIsOutOfQuota() = runBlocking {
        val chain = listOf(Fake("Gemini", error = QuotaReached("limit")), Fake("Groq", reply = "hello from groq"))
        val answer = BrainChain.firstAnswer(chain, "sys", "hi") {}
        assertEquals("hello from groq", answer.text)
        assertEquals("Groq", answer.via)
    }

    @Test fun throwsWhenEveryBrainFails() {
        val chain = listOf(Fake("Gemini", error = QuotaReached("limit")), Fake("Groq", error = QuotaReached("limit")))
        try {
            runBlocking { BrainChain.firstAnswer(chain, "sys", "hi") {} }
            throw AssertionError("expected an error when all brains fail")
        } catch (e: QuotaReached) {
            // expected: the agent then drops to on-device Gemma
        }
    }

    @Test fun councilDraftsWithOneBrainAndReviewsWithAnother() = runBlocking {
        val chain = listOf(Fake("Gemini", reply = "draft answer"), Fake("Groq", reply = "reviewed answer"))
        val answer = BrainChain.councilOf(chain, "sys", "question") {}
        assertEquals("reviewed answer", answer.text)
        assertEquals("Gemini + Groq", answer.via)
    }

    @Test fun councilWithOneBrainReviewsItselfAndNeverFailsToTheDraft() = runBlocking {
        val chain = listOf(Fake("Groq", reply = "the answer"))
        val answer = BrainChain.councilOf(chain, "sys", "question") {}
        assertEquals("the answer", answer.text)
        assertTrue(answer.via.contains("council"))
    }
}
