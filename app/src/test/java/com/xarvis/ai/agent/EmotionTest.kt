package com.xarvis.ai.agent

import com.xarvis.ai.agent.Emotion.Tone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EmotionTest {

    @Test fun readsTheMood() {
        assertEquals(Tone.DISTRESS, Emotion.detect("help me, I'm in a situation!"))
        assertEquals(Tone.ANXIOUS, Emotion.detect("I'm so worried about tomorrow"))
        assertEquals(Tone.SAD, Emotion.detect("I feel so sad and lonely today"))
        assertEquals(Tone.FRUSTRATED, Emotion.detect("this is so frustrating, ugh"))
        assertEquals(Tone.EXCITED, Emotion.detect("I'm so excited, can't wait!"))
        assertEquals(Tone.JOY, Emotion.detect("I'm so happy, great news!"))
        assertEquals(Tone.NEUTRAL, Emotion.detect("what is the capital of France"))
    }

    @Test fun wordsThatAreNoFeeling() {
        for (m in listOf("turn the volume down", "battery is low", "leave me alone in the group", "I'm not angry", "I am no longer sad", "download the app"))
            assertEquals(m, Tone.NEUTRAL, Emotion.detect(m))
        assertEquals(Tone.SAD, Emotion.detect("I'm feeling so low"))
        assertEquals("a cry for help is never argued away", Tone.DISTRESS, Emotion.detect("I'm not joking, help me"))
    }

    @Test fun rexCanCorrectTheGuess() {
        assertEquals(Emotion.Correction.Wrong(Tone.SAD), Emotion.correction("no, I'm not sad"))
        assertEquals(Emotion.Correction.Wrong(Tone.FRUSTRATED), Emotion.correction("I'm not angry, bro".replace(",", "")))
        assertEquals(Emotion.Correction.Off, Emotion.correction("stop guessing my mood"))
        assertEquals(Emotion.Correction.On, Emotion.correction("guess how I feel again"))
        for (m in listOf("I'm not coming today", "I am sad", "I'm not happy with the colour")) assertEquals(m, null, Emotion.correction(m))
        assertTrue("may be wrong" in Emotion.promptHint(Tone.SAD))
    }

    @Test fun distressBeatsOtherTones() {
        // Safety-ish: a cry for help wins even if other words are present.
        assertEquals(Tone.DISTRESS, Emotion.detect("I'm so angry, bachao!"))
    }

    @Test fun neutralHasNoPromptHint() {
        assertEquals("", Emotion.promptHint(Tone.NEUTRAL))
        assertTrue(Emotion.promptHint(Tone.DISTRESS).isNotEmpty())
    }

    @Test fun voiceScalesAreSane() {
        // Distress = calmer/slower than neutral; excitement = brighter/faster.
        assertTrue(Emotion.rateScale(Tone.DISTRESS) < 1f)
        assertTrue(Emotion.rateScale(Tone.EXCITED) > 1f)
        assertEquals(1f, Emotion.rateScale(Tone.NEUTRAL), 0.001f)
        assertEquals(1f, Emotion.pitchScale(Tone.NEUTRAL), 0.001f)
    }
}
