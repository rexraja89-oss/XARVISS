package com.xarvis.ai.mission

import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Claude's live line (Rex, 4 Dec 2026: "we need to figure out this slow speed performance of yours through missions.
 * I want live performance"). A mission through GitHub takes ~12 s a round; this takes about one second: Claude sends a
 * few mission steps straight to the phone over Rex's relay, and the phone answers with what happened and the screen's
 * layout afterwards.
 *
 * Only Claude can use it: each phone makes its own random key and puts it, with the relay login and its topics, only
 * in Rex's private bridge repo (`live/<build>.json`). Commands and answers are sealed with that key (AES-GCM), so the
 * broker sees scrambled data, and a command is taken once and only within [WINDOW_MS] of when it was written — a
 * copy replayed later does nothing. It's on only while Claude's missions are on, runs the same steps with the same
 * rules (no money, passwords or codes), and Rex's STOP on the banner pauses it.
 */
object LiveLine {
    const val WINDOW_MS = 120_000L
    private val random = SecureRandom()

    fun newKey(): ByteArray = ByteArray(32).also { random.nextBytes(it) }

    /** [plain] sealed with [key]: base64 of a 12-byte nonce then the AES-GCM ciphertext and tag. */
    fun seal(key: ByteArray, plain: String): ByteArray {
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        return Base64.getEncoder().encode(iv + c.doFinal(plain.toByteArray(Charsets.UTF_8)))
    }

    /** What [sealed] says; null when it wasn't sealed with [key] (or was changed on the way). */
    fun open(key: ByteArray, sealed: ByteArray): String? = runCatching {
        val raw = Base64.getDecoder().decode(sealed)
        if (raw.size < 12 + 16) return null
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, raw, 0, 12))
        String(c.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    }.getOrNull()

    /**
     * One command: an id for the answer, and mission steps (one a line, the mission language). [screen] false: the
     * answer leaves out the screen listing after the steps, and the phone doesn't even read it (Codex found that
     * live.py's --no-screen only hid it on Claude's side; Rex approved fixing it on 20 Dec 2026).
     */
    data class Command(val id: String, val steps: String, val shots: Boolean, val screen: Boolean = true)

    /** Takes each command once, only when it's fresh. */
    class Guard {
        private val seen = object : LinkedHashMap<String, Long>(256, 0.75f, false) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 500
        }

        @Synchronized fun accept(json: String, now: Long): Command? {
            val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
            val id = o.optString("id")
            val t = o.optLong("t", 0)
            val steps = o.optString("do")
            if (id.isBlank() || id.length > 64 || steps.isBlank() || steps.length > 20_000) return null
            if (kotlin.math.abs(now - t) > WINDOW_MS) return null
            if (seen.containsKey(id)) return null
            seen[id] = now
            return Command(id, steps, o.optBoolean("shots", true), o.optBoolean("screen", true))
        }
    }
}
