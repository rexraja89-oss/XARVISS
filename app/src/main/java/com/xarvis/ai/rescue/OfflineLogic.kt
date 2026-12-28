package com.xarvis.ai.rescue

/**
 * When this phone should switch its own Wi-Fi back on (28 Dec 2026: Rex, controlling the S22 from afar, switched its
 * Wi-Fi off for a restart; its mobile data was used up, so nobody could reach it any more). Pure; [OnlineKeeper] acts.
 */
class OfflineLogic {
    enum class Do { NOTHING, WIFI_ON, CALL_OUT }

    private var offlineSince = 0L
    private var remoteCut = false
    private var askedAt = 0L
    private var tries = 0
    private var lastTry = 0L
    private var called = false

    /** A text message asked for it: act at the next look, whoever uses the phone. */
    fun asked(now: Long) { askedAt = now; tries = 0; lastTry = 0; called = false }

    /**
     * @param online reachable by Rex's other phones, [wifiOn] the switch, [flight] flight mode
     * @param inUse someone has it unlocked in their hands; [remoteTouchAt] the last touch from another phone (0 = none)
     */
    fun next(now: Long, online: Boolean, wifiOn: Boolean, flight: Boolean, inUse: Boolean, remoteTouchAt: Long): Do {
        val sms = askedAt > 0 && now - askedAt < ASK_LASTS_MS
        if (wifiOn || flight || (online && !sms)) { // Wi-Fi on but no internet: the router's fault, nothing to press here
            offlineSince = 0; tries = 0; lastTry = 0; called = false; askedAt = 0
            return Do.NOTHING
        }
        if (offlineSince == 0L) {
            offlineSince = now
            remoteCut = remoteTouchAt > 0 && now - remoteTouchAt < REMOTE_MS
        }
        val urgent = sms || remoteCut
        if (!urgent && inUse) return Do.NOTHING // whoever holds it may want Wi-Fi off
        if (tries == 0) {
            if (!sms && now - offlineSince < if (remoteCut) CUT_WAIT_MS else ALONE_WAIT_MS) return Do.NOTHING
        } else {
            if (tries >= 2 && urgent && !called && now - lastTry >= RETRY_MS[0]) { called = true; return Do.CALL_OUT }
            if (tries > RETRY_MS.size || now - lastTry < RETRY_MS[tries - 1]) return Do.NOTHING
        }
        tries++
        lastTry = now
        return Do.WIFI_ON
    }

    companion object {
        private const val REMOTE_MS = 3 * 60_000L
        /** Cut off by the other phone's own tap: give mobile data a short chance, then undo it. */
        private const val CUT_WAIT_MS = 40_000L
        private const val ALONE_WAIT_MS = 10 * 60_000L
        private const val ASK_LASTS_MS = 10 * 60_000L
        private val RETRY_MS = longArrayOf(60_000, 5 * 60_000, 15 * 60_000, 60 * 60_000, 60 * 60_000, 3 * 60 * 60_000)

        private val SMS_APPS = setOf("com.samsung.android.messaging", "com.google.android.apps.messaging", "com.android.mms")
        private val ASK = Regex("""^\W*xarvis\W+(turn\s+on\s+(the\s+)?wi-?\s?fi|wi-?\s?fi\s+on|go\s+online|come\s+(back\s+)?online)\W*$""", RegexOption.IGNORE_CASE)

        /** "XARVIS WIFI ON" as a text message. Anyone may send it: all it can do is switch Wi-Fi on. */
        fun isAsk(pkg: String, text: String): Boolean = pkg in SMS_APPS && ASK.matches(text.trim())

        /** Which of the quick settings [labels] to press: the Wi-Fi switch, else Android's "Internet" tile; -1 = none. */
        fun wifiTile(labels: List<String>): Int {
            fun clean(s: String) = s.lowercase().replace('\u2011', '-').trim()
            val wifi = labels.indexOfFirst { Regex("""^wi-?\s?fi\b(?!.*(calling|direct|hotspot|sharing)).*""").matches(clean(it)) }
            return if (wifi >= 0) wifi else labels.indexOfFirst { Regex("""^internet\b.*""").matches(clean(it)) }
        }
    }
}
