package com.xarvis.ai.device

import java.util.concurrent.ConcurrentHashMap

/**
 * The names under the app icons, read once. Android opens every app's own files for its name, and "open Calculator" did
 * that for all of them, twice (30 Dec 2026). [stamp] changes when an app is updated or the phone's language changes, and
 * then its name is read again.
 */
class LabelBook {
    private val names = ConcurrentHashMap<String, Pair<String, String>>()

    fun get(app: String, stamp: String, read: () -> String): String {
        names[app]?.let { (at, name) -> if (at == stamp) return name }
        return read().also { names[app] = stamp to it }
    }
}
