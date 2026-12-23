package com.xarvis.ai.mission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PatchDoorTest {
    private val cert = "ab".repeat(32)
    private fun games(repo: String = "rex/game", branch: String = "patches") =
        """{"com.rex.game":{"repo":"$repo","branch":"$branch","cert":"$cert"}}"""

    @Test fun onlyTheListAndPieces() {
        assertEquals("latest", PatchDoor.file("/latest"))
        assertEquals("f/$cert", PatchDoor.file("/f/$cert"))
        for (bad in listOf(null, "", "/", "/src/x.kt", "/f/../latest", "/f/abc", "/latest/x", "/live/full.json")) assertNull(PatchDoor.file(bad))
    }

    @Test fun onlyRexsGames() {
        val d = PatchDoor.find(games(), "com.rex.game", listOf(cert.uppercase()), "Rex")
        assertNotNull(d); assertEquals("game", d!!.repo); assertEquals("patches", d.branch)
        assertNull("another app", PatchDoor.find(games(), "com.other", listOf(cert), "rex"))
        assertNull("nobody", PatchDoor.find(games(), null, listOf(cert), "rex"))
        assertNull("another key", PatchDoor.find(games(), "com.rex.game", listOf("cd".repeat(32)), "rex"))
        assertNull("no key", PatchDoor.find(games(), "com.rex.game", emptyList(), "rex"))
        assertNull("somebody else's repo", PatchDoor.find(games("other/game"), "com.rex.game", listOf(cert), "rex"))
        assertNull("odd branch", PatchDoor.find(games(branch = "a&b"), "com.rex.game", listOf(cert), "rex"))
        assertNull("not json", PatchDoor.find("oops", "com.rex.game", listOf(cert), "rex"))
        assertNull("cert missing", PatchDoor.find("""{"com.rex.game":{"repo":"rex/game"}}""", "com.rex.game", listOf(""), "rex"))
    }
}
