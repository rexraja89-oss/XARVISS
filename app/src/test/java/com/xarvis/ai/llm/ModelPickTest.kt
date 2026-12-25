package com.xarvis.ai.llm

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelPickTest {
    private val router = """{"data":[
        {"id":"big/brain-405b-instruct","architecture":{"input_modalities":["text"]},"pricing":{"prompt":"0.001","completion":"0.002"}},
        {"id":"nice/model-70b-instruct:free","architecture":{"input_modalities":["text"]},"pricing":{"prompt":"0","completion":"0"}},
        {"id":"see/vl-30b:free","architecture":{"input_modalities":["text","image"]},"pricing":{"prompt":"0","completion":"0"}},
        {"id":"tiny/3b:free","architecture":{"input_modalities":["text"]},"pricing":{"prompt":"0","completion":"0"}}]}"""

    @Test fun whenTheKnownModelIsGoneAnotherFreeOneIsUsed() {
        val o = ModelPick.order(listOf("old/gone:free"), ModelPick.parse(router))
        assertEquals("nice/model-70b-instruct:free", o.first())
        assertTrue(o.none { it.startsWith("big/") }) // never one that costs money
        assertEquals(listOf("see/vl-30b:free"), ModelPick.order(listOf("old/gone:free"), ModelPick.parse(router), seeing = true))
    }

    @Test fun theKnownGoodOneStaysFirst() {
        val groq = """{"data":[{"id":"whisper-large-v3"},{"id":"llama-3.1-8b-instant"},{"id":"llama-3.3-70b-versatile"},{"id":"meta-llama/llama-4-scout-17b"}]}"""
        val m = ModelPick.parse(groq)
        assertEquals("llama-3.1-8b-instant", ModelPick.order(listOf("llama-3.1-8b-instant"), m).first())
        assertTrue(ModelPick.order(emptyList(), m).none { it.contains("whisper") })
        assertEquals(listOf("meta-llama/llama-4-scout-17b"), ModelPick.order(emptyList(), m, seeing = true))
    }

    @Test fun paidBrainsNeverPickForThemselves() =
        assertEquals(listOf("gpt-4o-mini"), ModelPick.order(listOf("gpt-4o-mini"), ModelPick.parse("""{"data":[{"id":"gpt-huge"}]}"""), discover = false))

    @Test fun anAddressIsTidied() {
        assertEquals("https://api.new.ai/v1", ModelPick.base(" https://api.new.ai/v1/chat/completions "))
        assertEquals("https://api.new.ai/v1", ModelPick.base("api.new.ai/v1/"))
        assertNull(ModelPick.base("http://api.new.ai/v1"))
        assertNull(ModelPick.base("not an address"))
        assertEquals(listOf("b", "a", "c"), ModelPick.withFirst(listOf("a", "b", "c"), "b") { it })
        assertEquals(listOf("a", "b"), ModelPick.withFirst(listOf("a", "b"), "gone") { it })
    }

    @Test fun whenToComeBack() {
        assertEquals(7_000L, ModelPick.comeBack("7", ""))
        assertEquals(432_500L, ModelPick.comeBack(null, "Rate limit reached for model x on tokens per minute (TPM). Please try again in 7m12.5s."))
        assertEquals(2_000L, ModelPick.comeBack(null, "try again in 340ms"))
        assertEquals(23_000L, ModelPick.comeBack(null, "{\"retryDelay\": \"23s\"}"))
        assertEquals(3_600_000L, ModelPick.comeBack("5", "Rate limit exceeded: free-models-per-day"))
        assertEquals(null, ModelPick.comeBack(null, "slow down"))
    }

    @Test fun onlyModelsOneCanTalkTo() {
        assertEquals(listOf(true, true, false, false, false), listOf("gemini-3.5-flash", "gemini-2.5-flash-lite", "gemini-2.5-flash-image", "gemini-2.5-flash-preview-tts", "gemini-3-flash-live").map { ModelPick.chats(it) })
        assertEquals("Hi", ModelPick.spoken("<think>\nhm\n</think>\n\nHi"))
    }
}
