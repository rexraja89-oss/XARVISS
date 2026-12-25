package com.xarvis.ai.know

import com.xarvis.ai.agent.ToolCalls
import com.xarvis.ai.agent.XarvisAgent
import com.xarvis.ai.workflow.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectWordsTest {
    @Test fun askingForTheDesk() {
        for (m in listOf("check the share desk", "what's new on the desk?", "What is Codex working on", "any update from codex", "whats new in my projects")) assertTrue(m, XarvisAgent.projectNews(m))
        for (m in listOf("turn on the desk lamp", "what's the news today", "update xarvis", "open love crush")) assertFalse(m, XarvisAgent.projectNews(m))
    }

    @Test fun ordersAreNotQuestions() {
        for (m in listOf("tell me about love crush", "hey xarvis how does the shield work", "is the truck done?")) assertTrue(m, XarvisAgent.asksSomething(m))
        for (m in listOf("open love crush", "play king ludo", "update xarvis")) assertFalse(m, XarvisAgent.asksSomething(m))
    }

    @Test fun theTools() {
        assertEquals(listOf(Step.ProjectNews), ToolCalls.parse("TOOL: project news"))
        assertEquals(listOf(Step.Project("who made the red bomb")), ToolCalls.parse("TOOL: project who made the red bomb"))
    }
}
