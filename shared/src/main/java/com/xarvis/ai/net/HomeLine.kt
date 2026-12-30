package com.xarvis.ai.net

import java.util.concurrent.ConcurrentHashMap

/**
 * Which linked phones answer at their home Wi-Fi address. With a VPN on, a connection to a home address can seem to open
 * (the VPN takes it) while nothing ever gets through: remote control then said "Read timed out" and tried the same dead
 * way for ever (Rex, 30 Dec 2026). So an address only counts after the other phone has answered a ping on it, and a
 * silent one is left alone for a minute, like one that can't be opened.
 */
class HomeLine(private val now: () -> Long = System::currentTimeMillis) {
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val answeredAt = ConcurrentHashMap<String, Long>()

    fun failed(peer: String) {
        failedAt[peer] = now()
        answeredAt.remove(peer)
    }

    fun answered(peer: String) {
        answeredAt[peer] = now()
        failedAt.remove(peer)
    }

    fun failedLately(peer: String): Boolean = failedAt[peer]?.let { now() - it < RETRY_MS } ?: false

    /** Whether to ping first: not when the other phone answered there a moment ago. */
    fun needsPing(peer: String): Boolean = answeredAt[peer]?.let { now() - it >= TRUST_MS } ?: true

    companion object {
        const val RETRY_MS = 60_000L
        const val TRUST_MS = 20_000L
        const val PING_MS = 2_500

        /** Any answer at all proves the line, also a refusal (the real request then says why). Silence or a hang-up doesn't. */
        fun alive(send: () -> Unit, receive: () -> String): Boolean = try {
            send()
            receive().isNotBlank()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            false
        }
    }
}
