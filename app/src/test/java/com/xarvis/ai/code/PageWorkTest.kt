package com.xarvis.ai.code

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PageWorkTest {
    private val page = "<!doctype html>\n<html><head><title>a</title></head><body>\n<p>one</p>\n<script>\nfunction a(){ return 1 }\n</script></body></html>"

    @Test fun aCutPageIsContinued() {
        assertFalse(PageWork.cutOff(page + "\n```\n"))
        val cut = page.take(90)
        assertTrue(PageWork.cutOff(cut))
        assertEquals(page, PageWork.join(cut, page.drop(90)))
        assertEquals(page, PageWork.join(cut, page.drop(60))) // it repeated the end
        assertEquals(page, PageWork.join(cut, "```html\n" + page.drop(60) + "\n```"))
        assertEquals(page, PageWork.join(cut, page)) // it wrote everything again
        assertTrue(PageWork.goOn(cut).contains(cut.takeLast(40)))
    }

    @Test fun aProjectGetsItsOwnName() {
        assertEquals("brick-breaker-game", PageWork.nameFor("build a brick breaker game: a paddle I move", emptyList()))
        assertEquals("tip-calculator-2", PageWork.nameFor("Please make me a tip calculator", listOf("Tip-Calculator", "my-app")))
        assertEquals("web-app", PageWork.nameFor("build it!", emptyList()))
        assertEquals("bricks", PageWork.projectIn("https://rexraja89-oss.github.io/bricks/"))
        assertNull(PageWork.projectIn("https://example.com/bricks/"))
    }

    @Test fun aPageOfSeveralFilesIsTriedAsOne() {
        val page = "<head><link rel=\"stylesheet\" href=\"style.css\"><script src=\"./game.js\" defer></script><script src=\"https://cdn.x/y.js\"></script></head><body><p>hi</p></body>"
        val files = mapOf("style.css" to "p{color:red}", "game.js" to "var a='$1</script>'")
        val one = PageWork.bundle(page, files)
        assertTrue(one, "<style>\np{color:red}\n</style>" in one)
        assertTrue(one, one.indexOf("var a='$1<\\/script>'") > one.indexOf("<p>hi</p>"))
        assertTrue(one, "https://cdn.x/y.js" in one)
        assertEquals(listOf("game.js"), PageWork.missing(page, setOf("style.css")))
        assertEquals(emptyList<String>(), PageWork.missing(page, files.keys))
    }

    @Test fun smallEditsAreMade() {
        val p = PageWork.patch(page, "Sure:\n<<<OLD\n<p>one</p>\n===\n<p>one</p>\n<p>two</p>\n>>>\n<<<OLD\nfunction a(){ return 1 }\n===\nfunction a(){ return 2 }\n>>>")!!
        assertEquals(2, p.made)
        assertTrue(p.html.contains("<p>one</p>\n<p>two</p>\n<script>\nfunction a(){ return 2 }"))
        val q = PageWork.patch(page, "<<<OLD\nnot here\n===\nx\n>>>")!!
        assertEquals(0, q.made)
        assertEquals(1, q.problems.size)
        assertNull(PageWork.patch(page, page))
    }

    @Test fun whatTheRunSaysBecomesProblems() {
        val w = PageWork.watched(page)
        assertEquals(page.split("\n").size, w.split("\n").size) // line numbers stay right
        assertTrue(w.indexOf("window.__x") < w.indexOf("<title>"))
        val all = PageWork.problems("""{"errors":["JavaScript error: x is not defined (line 5)"],"frames":3,"text":0,"shown":0,"wide":40,"blank":1,"small":2}""")
        assertEquals(5, all.size)
        assertEquals("when I ran it: JavaScript error: x is not defined (line 5): `function a(){ return 1 }`", PageWork.line(page, all[0]))
        assertTrue(PageWork.problems("""{"errors":[],"text":20,"shown":2,"wide":0,"blank":0,"small":0}""").isEmpty())
        val odd = PageWork.problems("""{"errors":[],"text":20,"shown":2,"wide":0,"blank":0,"small":0,"squashed":192,"fills":21}""")
        assertTrue(odd[0].contains("stretched") && odd[1].contains("21 %"))
        assertEquals(emptyList<String>(), PageWork.seen("OK"))
        assertEquals(listOf("in a screenshot of it: the score is cut off at the top"), PageWork.seen("Here:\n- the score is cut off at the top"))
        assertTrue(PageWork.problems(null).single().contains("hangs"))
    }
}
