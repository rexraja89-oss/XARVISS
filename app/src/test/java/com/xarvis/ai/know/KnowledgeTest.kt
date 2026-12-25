package com.xarvis.ai.know

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KnowledgeTest {
    private val note = "# Board\n\nintro\n\n## In progress\n\n- The truck's **fuel** gauge, by Codex\n\n```\n# not a heading\n```\n\n## Done\n\n- Smoke from the exhaust\n"

    @Test fun aNoteIsCutAtItsHeadings() {
        val s = Knowledge.sections("Desk", "BOARD.md", note)
        assertEquals(listOf("Board", "Board › In progress", "Board › Done"), s.map { it.title })
        assertTrue(s[1].text.contains("# not a heading"))
        assertTrue(Knowledge.sections("D", "x.md", "word ".repeat(1000)).all { it.text.length <= 1_400 })
    }

    @Test fun theRightSectionIsFound() {
        val all = Knowledge.sections("Desk", "BOARD.md", note) + Knowledge.sections("XARVIS", "docs/08-shield.md", "# Shield\nScam and link checks") +
            Knowledge.sections("XARVIS", "docs/x.md", "# Other\nthe board and the truck were done long ago")
        assertEquals("Board › In progress", Knowledge.find(all, "who works on the fuel of the truck?").first().title)
        assertEquals("Shield", Knowledge.find(all, "how does the shield work").first().title)
        assertTrue(Knowledge.find(all, "bananas").isEmpty())
        assertTrue(Knowledge.asText(all, 60).length <= 60)
    }

    @Test fun onlyWantedFilesAreKept() {
        val s = Knowledge.sources("""{"sources":[{"name":"X","repo":"a/b","include":["CLAUDE.md","docs/**.md","game/*.md"],"exclude":["docs/notes/11-*"],"topics":["my app"],"desk":true},{"repo":"bad"}]}""").single()
        assertTrue(s.desk)
        assertTrue(Knowledge.wanted(s, "CLAUDE.md") && Knowledge.wanted(s, "docs/notes/01-a.md") && Knowledge.wanted(s, "game/README.md"))
        assertFalse(Knowledge.wanted(s, "docs/notes/11-boot.md") || Knowledge.wanted(s, "live/full.json") || Knowledge.wanted(s, "game/sub/x.md") || Knowledge.wanted(s, "sub/CLAUDE.md"))
        assertTrue(Knowledge.about("how is My App doing", s.topics))
        assertFalse(Knowledge.about("my apple", s.topics))
        assertTrue(Knowledge.sources("oops").isEmpty())
    }

    @Test fun newsIsOnlyWhatIsNew() {
        val n = Knowledge.news(mapOf("a.md" to "old line\nsame"), mapOf("a.md" to "old line\nsame\nbrand new", "b.md" to "hello there"))
        assertEquals("== a.md\nbrand new\n== b.md (new)\nhello there", n)
    }
}
