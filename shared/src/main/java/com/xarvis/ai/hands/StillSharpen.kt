package com.xarvis.ai.hands

/**
 * A sharp picture once the screen goes still (Rex, 9 Dec 2026: "resolution is too low to identify anything
 * sometimes"). On 4G the bit rate drops (BitrateControl) and a still screen kept the soft picture for good, because
 * a repeated frame adds almost nothing. So when the frames stay tiny for [stillMs] the host raises the bit rate to
 * its cap for one full picture ([Action.SHARPEN]: setBitrate(max) + keyFrame) and goes back to the line's rate once
 * that picture is out ([Action.RESTORE]). Movement (a big frame) arms it again. Pure, tested on the JVM.
 */
class StillSharpen(private val stillBytes: Int = STILL_BYTES, private val stillMs: Long = STILL_MS) {
    enum class Action { NONE, SHARPEN, RESTORE }

    private var stillSince = -1L
    private var done = false
    private var sharpenAt = -1L

    /** Waiting for the sharp picture: keep the bit rate at the cap meanwhile. */
    val busy get() = sharpenAt >= 0

    fun frame(bytes: Int, key: Boolean, now: Long): Action {
        if (busy) {
            if (key || now - sharpenAt >= GIVE_UP_MS) {
                sharpenAt = -1
                return Action.RESTORE
            }
            return Action.NONE
        }
        if (key) return Action.NONE
        if (bytes > stillBytes) {
            stillSince = -1
            done = false
            return Action.NONE
        }
        if (stillSince < 0) stillSince = now
        if (done || now - stillSince < stillMs) return Action.NONE
        done = true
        sharpenAt = now
        return Action.SHARPEN
    }

    companion object {
        /** A repeated or nearly unchanged frame is a few dozen bytes; anything that moved is far more. */
        const val STILL_BYTES = 400
        const val STILL_MS = 700L
        private const val GIVE_UP_MS = 2_000L
    }
}
