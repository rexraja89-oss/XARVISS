package com.xarvis.helper

import android.content.Context
import android.content.Intent
import android.net.Uri
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks GitHub for a newer XARVIS Helper and opens its APK in Chrome to install — the same
 * one-tap update the main XARVIS app has, so nobody has to find the download link again.
 * Kept dependency-free (no org.json / coroutines): a plain HTTP GET parsed with a regex.
 */
object Updates {
    /**
     * Where the app files are: the code's own project as long as it is public, then the public download page (Dec 2026:
     * the code goes private). The first of equals: its small updates are complete while both exist.
     */
    private val PLACES = listOf("rexraja89-oss/XARVISS", "rexraja89-oss/xarvis-downloads")
    @Volatile private var place = PLACES[0]
    val APK_URL: String get() = "https://github.com/$place/releases/latest/download/XARVIS-Helper.apk"

    /** The newest release's tag in any of [PLACES]; later downloads come from the place that has it. */
    private fun latestTag(): String? {
        var best: String? = null
        for (p in PLACES) {
            val tag = runCatching { tagAt(p) }.getOrNull() ?: continue
            if (best == null || isNewer(tag.removePrefix("v"), best.removePrefix("v"))) {
                best = tag
                place = p
            }
        }
        return best
    }

    private fun tagAt(place: String): String? {
        val c = URL("https://api.github.com/repos/$place/releases/latest").openConnection() as HttpURLConnection
        c.connectTimeout = 8_000
        c.readTimeout = 10_000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "XARVIS-Helper")
        val body = try {
            c.inputStream.bufferedReader().use { it.readText() }
        } finally {
            c.disconnect()
        }
        return Regex(""""tag_name"\s*:\s*"([^"]+)"""").find(body)?.groupValues?.get(1)
    }

    /** The newest Helper version on GitHub ("1.0.134") if it's newer than [current]; else null/offline. */
    fun newerVersion(current: String): String? = runCatching {
        val tag = latestTag() ?: return@runCatching null
        tag.removePrefix("v").takeIf { isNewer(it, current) }
    }.getOrNull()

    /** "1.0.134" is newer than "1.0.133"; tags that aren't plain versions never are. */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = candidate.split('.').map { it.toIntOrNull() ?: return false }
        val b = current.split('.').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Opens the latest Helper APK in Chrome (or the default browser if Chrome is missing). */
    fun openDownload(context: Context): Boolean {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(APK_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        for (pkg in listOf("com.android.chrome", null)) {
            try {
                context.startActivity(if (pkg != null) Intent(view).setPackage(pkg) else view)
                return true
            } catch (e: Exception) {
                // try the next browser
            }
        }
        return false
    }
}
