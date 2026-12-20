package com.xarvis.ai.mission

/** Only local state. No command contents, bridge addresses, keys or remote responses. */
internal data class AssistantDashboard(
    val driver: String,
    val pausedSeconds: Long,
    val locked: Boolean,
    val network: String,
) {
    val heading: String get() = when {
        pausedSeconds > 0 -> "STOP active · live lines paused for ${pausedSeconds}s"
        locked -> "Phone locked · screen controls blocked"
        driver == "nobody" -> "Nobody is driving"
        else -> "Driving now · $driver"
    }

    fun line(enabled: Boolean, connected: Boolean): String = when {
        !enabled -> "Off"
        pausedSeconds > 0 -> "Paused by STOP"
        network == "offline" -> "Offline"
        !connected -> "On · waiting for connection"
        locked -> "Connected · phone locked"
        else -> "Connected"
    }
}
