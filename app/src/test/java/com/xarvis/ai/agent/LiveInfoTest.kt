package com.xarvis.ai.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveInfoTest {
    @Test fun whatOnlyTheInternetKnows() {
        for (t in listOf(
            "what is the latest news headline right now", "what is the weather in Dubai", "what is the gold price today", "will it rain tomorrow?", "aaj ka mausam",
            "dollar to rupee rate", "price of petrol", "who won the match yesterday", "cricket score", "any news from India",
        )) assertTrue(t, LiveInfo.needsInternet(t))
        for (t in listOf(
            "why is the sky blue", "write a story about rainy weather", "what does headline mean", "remind me to read the news at 9", "what's the latest news on the xarvis project",
            "how do I calculate a percentage", "open Clock", "rate my idea", "explain how gold is mined",
        )) assertFalse(t, LiveInfo.needsInternet(t))
    }

    @Test fun aWordAboutTheInternetIsNotEnough() {
        assertTrue(LiveInfo.honest(LiveInfo.NO_INTERNET))
        assertTrue(LiveInfo.honest("This phone has no internet right now, sir, and no AI model of its own, so I can't answer that."))
        assertTrue(LiveInfo.honest("I'm offline, so I can't know what happened today."))
        assertFalse(LiveInfo.honest("The internet is full of the big storm in Dubai."))
        assertFalse(LiveInfo.honest("I have no live connection, but police reported a fire in Deira."))
        assertFalse(LiveInfo.honest("Without internet I can say the headline is about a football match."))
        assertFalse(LiveInfo.honest("There was a parade downtown."))
    }
}
