package com.xarvis.ai.code

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SelfEditTest {
    @Test fun linesMoveToAnotherFile() {
        val m = SelfEdit.move("a\n<style>\nx{}\ny{}\n</style>\nb", 2, 5, "<link href=\"s.css\">\n")
        assertEquals("a\n<link href=\"s.css\">\nb", m.left)
        assertEquals("<style>\nx{}\ny{}\n</style>", m.taken)
        assertEquals("x{}\ny{}", SelfEdit.bare(m.taken, "style.css"))
        assertEquals(m.taken, SelfEdit.bare(m.taken, "part.html"))
        assertEquals("a\nb", SelfEdit.move("a\nx\nb", 2, 2, null).left)
        assertNull(SelfEdit.move("a\nb", 2, 9, null).left)
        assertEquals(Triple("index.html", 12..340, "style.css"), SelfEdit.moveOf("index.html 12-340 style.css"))
        assertEquals(Triple("a/b.js", 3..9, "c.js"), SelfEdit.moveOf("a/b.js lines 3 to 9 into `c.js`"))
        assertNull(SelfEdit.moveOf("index.html style.css"))
    }

    private val file = "class A {\n    fun a() {\n        val x = list.first()\n        use(x)\n    }\n    fun b() {\n        use(1)\n    }\n}\n"

    @Test fun aSmallEditChangesOnlyItsLines() {
        val e = SelfEdit.apply(file, "        val x = list.first()", "        val x = list.firstOrNull() ?: return")
        assertEquals(file.replace("list.first()", "list.firstOrNull() ?: return"), e.text)
    }

    @Test fun anotherIndentationStillFits() {
        val e = SelfEdit.apply(file, "val x = list.first()  \nuse(x)", "val x = list.firstOrNull()\nif (x != null) {\n    use(x)\n}")
        assertEquals(file.replace("        val x = list.first()\n        use(x)", "        val x = list.firstOrNull()\n        if (x != null) {\n            use(x)\n        }"), e.text)
    }

    @Test fun wrongOrDoubleTextIsRefused() {
        assertTrue(SelfEdit.apply(file, "not there", "x").problem.contains("isn't in the file"))
        assertTrue(SelfEdit.apply(file, "use(", "x(").problem.contains("more than once"))
        assertNull(SelfEdit.apply(file, "", "x").text)
    }

    @Test fun aReplacementWithDollarsStaysAsItIs() =
        assertEquals("say(\"\${a} \$1\")", SelfEdit.apply("say(a)", "say(a)", "say(\"\${a} \$1\")").text)

    @Test fun searchingAndReadingInParts() {
        val files = mapOf("docs/x.md" to "use(x) is explained", "app/A.kt" to file)
        assertEquals("app/A.kt:4: use(x)\ndocs/x.md:1: use(x) is explained", SelfEdit.search(files, "USE(X)"))
        assertTrue(SelfEdit.search(files, "nowhere").contains("nothing"))
        val p = SelfEdit.page("A.kt", file, 3, 40)
        assertTrue(p, p.startsWith("(lines 3 to 3 of 10; READ A.kt 4 for more)"))
        assertEquals("app/A.kt" to 240, SelfEdit.pathAndLine("app/A.kt:240"))
        assertEquals("app/A.kt" to 240, SelfEdit.pathAndLine("app/A.kt lines 240-300"))
        assertEquals("app/A.kt" to 1, SelfEdit.pathAndLine("app/A.kt"))
    }

    @Test fun whatNeverChanges() {
        val kt = "app/src/main/java/com/xarvis/ai/agent/P.kt"
        assertNull(SelfEdit.refuse(kt, file, file + "// more"))
        assertNotNull(SelfEdit.refuse(".github/workflows/build.yml", "a", "b"))
        assertNotNull(SelfEdit.refuse("app/build.gradle.kts", "a", "b"))
        assertNotNull(SelfEdit.refuse("app/src/../../x", null, "b"))
        assertNotNull(SelfEdit.refuse("app/src/test/java/ATest.kt", "a", "b"))
        assertNull(SelfEdit.refuse("app/src/test/java/NewTest.kt", null, "b"))
        assertNotNull(SelfEdit.refuse("app/src/main/java/com/xarvis/ai/code/SelfEdit.kt", "a", "b"))
        val safe = "object Safety {\n    val words = setOf(\"bank\")\n}\nfun a() = 1\n"
        assertNotNull(SelfEdit.refuse(kt, safe, safe.replace("bank", "x")))
        assertNull(SelfEdit.refuse(kt, safe, safe.replace("= 1", "= 2")))
        val m = "app/src/main/AndroidManifest.xml"
        assertNotNull(SelfEdit.refuse(m, "<a/>", "<uses-permission android:name=\"x\"/><a/>"))
        assertNotNull(SelfEdit.refuse(kt, file.repeat(20), file)) // most of it gone
    }

    @Test fun anEditIsReadFromTheAnswer() {
        val a = GitHubAgent.parse("EDIT app/A.kt\n```kotlin\nold line\n```\n```kotlin\nnew line\nsecond\n```")
        assertEquals(GitHubAgent.Kind.EDIT, a.kind)
        assertEquals("app/A.kt", a.path)
        assertEquals("old line", a.content)
        assertEquals("new line\nsecond", a.new)
        assertEquals(GitHubAgent.Kind.SEARCH, GitHubAgent.parse("SEARCH Repair ready").kind)
        assertEquals("Repair ready", GitHubAgent.parse("SEARCH Repair ready").path)
    }
}
