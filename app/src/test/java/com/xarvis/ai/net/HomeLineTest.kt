package com.xarvis.ai.net

import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeLineTest {
    /** A real socket to a server that does [serve] with each connection. */
    private fun alive(serve: (Socket) -> Unit): Boolean = ServerSocket(0).use { server ->
        Thread { runCatching { serve(server.accept()) } }.apply { isDaemon = true }.start()
        Socket().use { s ->
            s.connect(InetSocketAddress("127.0.0.1", server.localPort), 1000)
            s.soTimeout = 300
            HomeLine.alive({ s.getOutputStream().write("ping\n".toByteArray()) }, { s.getInputStream().bufferedReader().readLine() ?: error("closed") })
        }
    }

    @Test fun onlyAnAnswerCounts() {
        assertTrue(alive { it.getInputStream().bufferedReader().readLine(); it.getOutputStream().write("{\"t\":\"err\"}\n".toByteArray()) })
        assertFalse("a VPN that takes the connection and stays silent", alive { Thread.sleep(2000) })
        assertFalse("a VPN that hangs up", alive { it.close() })
    }

    @Test fun aSilentAddressIsLeftAloneForAMinute() {
        var t = 1_000_000L
        val h = HomeLine { t }
        assertFalse(h.failedLately("a")); assertTrue(h.needsPing("a"))
        h.answered("a"); assertFalse(h.needsPing("a"))
        t += HomeLine.TRUST_MS; assertTrue(h.needsPing("a"))
        h.answered("a"); h.failed("a")
        assertTrue(h.failedLately("a")); assertTrue(h.needsPing("a")); assertFalse(h.failedLately("b"))
        t += HomeLine.RETRY_MS; assertFalse(h.failedLately("a"))
    }
}
