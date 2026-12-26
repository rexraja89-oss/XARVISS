package com.xarvis.ai.code

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GitHubAgentTest {
    private fun kinds(reply: String) = GitHubAgent.parseAll(reply).map { it.kind.name }

    @Test fun aPlanDoesNotSwallowTheWork() {
        val reply = "PLAN: Move the code out.\nWRITE README is next.\nMOVE index.html 300-800 game.js\n```html\n<script src=\"game.js\"></script>\n```\nWRITE README.md\n```markdown\n# Play\n```bash\nrun it\n```\nDONE is not an action here\n```\nDONE All moved."
        val all = GitHubAgent.parseAll(reply)
        assertEquals("PLAN MOVE WRITE DONE", all.joinToString(" ") { it.kind.name })
        assertEquals("index.html 300-800 game.js", all.first { it.kind == GitHubAgent.Kind.MOVE }.path)
        assertEquals("<script src=\"game.js\"></script>", all.first { it.kind == GitHubAgent.Kind.MOVE }.content)
        assertEquals("# Play\n```bash\nrun it\n```\nDONE is not an action here", all.last { it.kind == GitHubAgent.Kind.WRITE }.content)
        assertEquals(listOf("PLAN", "READ"), kinds("PLAN: Read index.html to extract CSS.READ index.html"))
        assertEquals(listOf("PLAN"), kinds("PLAN: 1. Read it. 2. Write style.css"))
        val glued = GitHubAgent.parseAll("PLAN: Search for the list and its implementation.SEARCH CodeSession ->")
        assertEquals("CodeSession", glued.last { it.kind == GitHubAgent.Kind.SEARCH }.path)
        assertEquals("fun SessionRow", GitHubAgent.parse("SEARCH fun SessionRow →").path)
        assertEquals(listOf("PLAN"), kinds("PLAN: 1. SEARCH for the list. 2. READ it to understand it. 3. EDIT the title"))
        assertEquals(listOf("ANSWER"), kinds("ANSWER Done, I think.\nRead the notes for more."))
        assertEquals(listOf("UNKNOWN"), kinds("hello"))
    }

    @Test fun actionsThatNeedAResultWait() {
        fun run(vararg lines: String) = GitHubAgent.runnable(GitHubAgent.parseAll(lines.joinToString("\n"))).let { it.first.size to it.second }
        assertEquals(2 to 1, run("PLAN look", "READ a.html", "DONE ok"))
        assertEquals(3 to 0, run("MOVE a.html 50-90 b.js", "MOVE a.html 5-20 c.css", "DONE ok"))
        assertEquals(1 to 2, run("MOVE a.html 5-20 c.css", "MOVE a.html 50-90 b.js", "DONE ok"))
    }


    @Test fun parsesList() {
        assertEquals(GitHubAgent.Kind.LIST, GitHubAgent.parse("LIST").kind)
    }

    @Test fun parsesReadWithColonAndPath() {
        val a = GitHubAgent.parse("READ: app/src/Main.kt")
        assertEquals(GitHubAgent.Kind.READ, a.kind)
        assertEquals("app/src/Main.kt", a.path)
    }

    @Test fun parsesReadWithoutColon() {
        assertEquals("README.md", GitHubAgent.parse("READ README.md").path)
    }

    @Test fun parsesWriteWithCodeBlock() {
        val reply = "WRITE index.html\n```html\n<html></html>\n```"
        val a = GitHubAgent.parse(reply)
        assertEquals(GitHubAgent.Kind.WRITE, a.kind)
        assertEquals("index.html", a.path)
        assertEquals("<html></html>", a.content)
    }

    @Test fun writeWithoutCodeBlockHasNoContent() {
        assertNull(GitHubAgent.parse("WRITE index.html").content)
    }

    @Test fun parsesDone() {
        assertEquals(GitHubAgent.Kind.DONE, GitHubAgent.parse("DONE made the change").kind)
    }

    @Test fun parsesAnswerWithText() {
        val a = GitHubAgent.parse("ANSWER: This repo holds analysis tools, not the game's source.")
        assertEquals(GitHubAgent.Kind.ANSWER, a.kind)
        assertEquals("This repo holds analysis tools, not the game's source.", a.content)
    }

    @Test fun parsesMultilineAnswer() {
        val a = GitHubAgent.parse("ANSWER\nLine one.\nLine two.")
        assertEquals(GitHubAgent.Kind.ANSWER, a.kind)
        assertEquals("Line one.\nLine two.", a.content)
    }

    @Test fun unknownWhenNoAction() {
        assertEquals(GitHubAgent.Kind.UNKNOWN, GitHubAgent.parse("let me think about this").kind)
    }

    @Test fun parsesAskAndPlanAndWeb() {
        assertEquals(GitHubAgent.Kind.ASK, GitHubAgent.parse("ASK Which colour do you want, sir?").kind)
        assertEquals("Which colour do you want, sir?", GitHubAgent.parse("ASK Which colour do you want, sir?").content)
        assertEquals(GitHubAgent.Kind.PLAN, GitHubAgent.parse("PLAN first research, then write the PDF").kind)
        assertEquals(GitHubAgent.Kind.WEB, GitHubAgent.parse("WEB best roguelike mechanics 2026").kind)
        assertEquals("best roguelike mechanics 2026", GitHubAgent.parse("WEB best roguelike mechanics 2026").path)
    }

    @Test fun parsesDocWithFilenameAndBody() {
        val a = GitHubAgent.parse("DOC report.pdf\n```\n# Title\n- point\n```")
        assertEquals(GitHubAgent.Kind.DOC, a.kind)
        assertEquals("report.pdf", a.path)
        assertEquals("# Title\n- point", a.content)
    }

    @Test fun readUrlIsNotConfusedWithRead() {
        assertEquals(GitHubAgent.Kind.READURL, GitHubAgent.parse("READURL https://example.com").kind)
        assertEquals(GitHubAgent.Kind.READ, GitHubAgent.parse("READ src/Main.kt").kind)
    }

    @Test fun toleratesProseBeforeTheAction() {
        val a = GitHubAgent.parse("Sure, sir — let me take a look first.\nREAD app/Main.kt")
        assertEquals(GitHubAgent.Kind.READ, a.kind)
        assertEquals("app/Main.kt", a.path)
    }

    @Test fun toleratesAFencedActionLine() {
        val a = GitHubAgent.parse("```\nLIST\n```")
        assertEquals(GitHubAgent.Kind.LIST, a.kind)
    }

    @Test fun writeAfterProseStillGetsTheBlock() {
        val reply = "Okay, I'll update the file now.\nWRITE index.html\n```html\n<html>hi</html>\n```"
        val a = GitHubAgent.parse(reply)
        assertEquals(GitHubAgent.Kind.WRITE, a.kind)
        assertEquals("index.html", a.path)
        assertEquals("<html>hi</html>", a.content)
    }
}
