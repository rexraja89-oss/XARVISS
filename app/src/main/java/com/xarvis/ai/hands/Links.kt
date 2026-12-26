package com.xarvis.ai.hands

import android.content.Context
import android.content.Intent
import android.net.Uri

/** Opens a web address: a route in Maps, a video in YouTube, the rest in Chrome (sites behave as Rex knows them) or any browser. */
object Links {
    fun open(context: Context, url: String): Boolean {
        val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return (listOfNotNull(appFor(url), "com.android.chrome") + null).any { pkg ->
            runCatching { context.startActivity(Intent(view).setPackage(pkg)) }.isSuccess
        }
    }

    /** The app that shows this address better than a browser (its own text is easier to read), or null. */
    fun appFor(url: String): String? = when {
        Regex("""^https://(?:www\.)?google\.[a-z.]+/maps\b""").containsMatchIn(url) || url.startsWith("https://maps.google.") -> "com.google.android.apps.maps"
        Regex("""^https://(?:(?:www|m)\.)?youtube\.com/|^https://youtu\.be/""").containsMatchIn(url) -> "com.google.android.youtube"
        else -> null
    }
}
