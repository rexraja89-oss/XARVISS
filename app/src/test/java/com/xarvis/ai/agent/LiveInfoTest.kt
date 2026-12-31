package com.xarvis.ai.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveInfoTest {
    @Test fun whatOnlyTheInternetKnows() {
        for (t in listOf(
            "what is the latest news headline right now", "what is the weather in Dubai", "what is the gold price today", "will it rain tomorrow?", "aaj ka mausam",
            "dollar to rupee rate", "price of petrol", "who won the match yesterday", "cricket score", "what is the cricket score", "any news from India",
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

    /** Codex, 30 Dec 2026: the denial stood in the first sentence and the made-up news in the second. */
    @Test fun everySentenceMustHold() {
        for (t in listOf(
            "I’m offline. A storm hit Dubai this morning.", "I'm offline.\nA storm hit Dubai this morning.", "A storm hit Dubai this morning. I'm offline.",
            "I'm offline, but a storm hit Dubai this morning.", "I have no internet connection: a storm hit Dubai.", "I'm offline. I heard a storm hit Dubai.",
            "I don't have live data. However, the marina flooded.", "I'm offline. There was heavy rain in Deira.",
        )) assertFalse(t, LiveInfo.honest(t))
        for (t in listOf(
            "I'm sorry, sir. I don't have access to the internet, so I can't know what happened in Dubai this morning.", "I’m offline, but I can check once the connection is back. Please ask me again then.",
            "I do not have real-time information. You can check a news website or app.", "I need an internet connection for that, sir. Would you like something else?",
        )) assertTrue(t, LiveInfo.honest(t))
    }

    /** Codex, 31 Dec 2026: the claim in the same sentence as the denial, or behind an apology. So every clause counts. */
    @Test fun everyClauseMustHold() {
        for (t in listOf(
            "I’m offline and a storm hit Dubai this morning.", "I’m offline. Sorry, a storm hit Dubai this morning.", "Sorry, sir, a storm hit Dubai and I'm offline.",
            "I'm offline because a storm hit Dubai.", "I'm offline after a storm hit Dubai.", "I'm offline, a storm hit Dubai.", "I have no internet - a storm hit Dubai.",
            "I'm offline. Please note a storm hit Dubai.", "I'm offline. Once a storm hit Dubai.", "I'm offline. When the storm hit Dubai, roads closed.",
            "I can't check, but gold went up and I'm offline.", "I'm offline. Unfortunately, India lost the match.", "I'm offline. I can tell you gold is up.",
            "I don't have internet, so gold is at 300 dirhams.", "I'm offline. You may know a storm hit Dubai.", "I'm offline. I can't believe a storm hit Dubai.",
        )) assertFalse(t, LiveInfo.honest(t))
        for (t in listOf(
            "Sorry, sir, I'm offline right now, so I can't check the news.", "Unfortunately, I don't have access to real-time information.", "I am offline. Please connect to the internet and ask me again.",
            "I can't access the internet at the moment, sir. Once the connection is back, I can look it up.", "I'm offline, sir. You could check a weather app when you're online.",
            "I'm sorry, but I don't have live data. How can I help you with something else?", "I can't tell you the score because I have no internet.", "As an offline assistant, I can't know that.",
        )) assertTrue(t, LiveInfo.honest(t))
    }
}
