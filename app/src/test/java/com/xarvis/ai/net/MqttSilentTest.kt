package com.xarvis.ai.net

import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import kotlin.concurrent.thread

/** A network that takes the connection and never answers (mobile data that has run out) must not hold the relay forever. */
class MqttSilentTest {
    private val nobody = object : Mqtt.Listener {
        override fun onMessage(topic: String, payload: ByteArray) = Unit
        override fun onClosed(why: String) = Unit
    }

    private fun tryIt(tls: Boolean, during: (Mqtt) -> Unit = {}): Long {
        ServerSocket(0).use { silent ->
            val m = Mqtt("127.0.0.1", silent.localPort, "t", "u", "p", tls)
            val start = System.currentTimeMillis()
            var failed = false
            val t = thread { failed = runCatching { m.connect(nobody, 1_000, answerTimeoutMs = 1_500) }.isFailure }
            during(m)
            t.join(8_000)
            assertTrue("still waiting", !t.isAlive)
            assertTrue("a silent server isn't a connection", failed)
            m.close()
            return System.currentTimeMillis() - start
        }
    }

    @Test fun aSilentHandshakeGivesUp() { assertTrue(tryIt(tls = true) in 1_000..5_000) }

    @Test fun aSilentServerGivesUp() { assertTrue(tryIt(tls = false) in 1_000..5_000) }

    @Test fun closingEndsAHungHandshakeAtOnce() { assertTrue(tryIt(tls = true) { Thread.sleep(300); it.close() } < 1_300) }
}
