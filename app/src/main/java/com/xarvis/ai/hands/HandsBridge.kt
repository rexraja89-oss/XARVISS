package com.xarvis.ai.hands

import android.content.Context
import android.provider.Settings
import android.util.Log
import com.xarvis.ai.BuildConfig
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale

/**
 * XARVIS Hands, built in. On the S22 build ("full") XARVIS has its own Accessibility service
 * ([XarvisHandsService] in src/full) that taps inside other apps — the S22 accepted it in the main app
 * in Nov 2026 (it refused in Oct). The service registers itself here; the rest of the app only talks
 * to this bridge. The benco build has no service, so [builtIn] is false and calls go to the separate
 * XARVIS Hands app as before.
 */
object HandsBridge {
    /** What the built-in service can do. */
    interface Hands {
        fun startCallInApp(app: String, contact: String, video: Boolean)
        fun cancelTask()

        // ---- remote control by the linked phone (ScreenHost) ----
        /** A picture of the whole screen (null if Android refused, e.g. asked again within a third of a second). */
        fun screenshot(onFrame: (android.graphics.Bitmap?) -> Unit)
        /** The same, no more than [side] px needed on the long side (the separate Hands app sends it as a JPEG). */
        fun screenshot(side: Int, onFrame: (android.graphics.Bitmap?) -> Unit) = screenshot(onFrame)
        /** "tap" / "long" at ([x],[y]), or "swipe" to ([x2],[y2]) over [ms]; screen pixels. */
        fun gesture(kind: String, x: Float, y: Float, x2: Float, y2: Float, ms: Long): Boolean
        /**
         * Scrolls a page. With a text box on the screen the keyboard may be open, and a finger gliding over it types a
         * word (25 Dec 2026: "by" appeared in a chat nobody had touched), so then it stays in the upper half.
         */
        fun scrollPage(down: Boolean, w: Int, h: Int): Boolean {
            val boxes = runCatching {
                val els = org.json.JSONObject(screenElements()).optJSONArray("els")
                (0 until (els?.length() ?: 0)).any { els!!.getJSONObject(it).optBoolean("e") }
            }.getOrDefault(true)
            val low = h * if (boxes) 0.52f else 0.72f
            val high = h * if (boxes) 0.18f else 0.30f
            return gesture("swipe", w / 2f, if (down) low else high, w / 2f, if (down) high else low, 350)
        }
        /** A whole finger path (x, y in px, ms since down) as one gesture — a lock pattern; default: a swipe end to end. */
        fun stroke(points: List<Triple<Float, Float, Long>>): Boolean {
            val a = points.first()
            val b = points.last()
            return gesture(if (points.size > 1) "swipe" else "tap", a.first, a.second, b.first, b.second, b.third.coerceIn(60L, 3_000L))
        }
        /** "back", "home", "recents", "notifications", "quick", "lock", "power" (the power menu). */
        fun globalAction(name: String): Boolean
        /** Types [text] into the field that has the cursor (and presses Enter if [enter]). */
        fun typeText(text: String, enter: Boolean): Boolean
        /** The "being controlled by …" banner on this screen; null hides it. Its STOP calls [onStop]. */
        fun controlBanner(by: String?, onStop: () -> Unit)

        /** A live finger from the linked phone, in screen pixels: down, then moves, then up (scrolls as you drag). */
        fun touchDown(x: Float, y: Float)
        fun touchMove(x: Float, y: Float)
        fun touchUp(x: Float, y: Float)

        // ---- XARVIS acting on this phone for the linked one ("open WhatsApp on my S22 and read…") ----
        /** The text on the screen right now, top to bottom, with the app's name first. */
        fun screenText(): String
        /** Puts [text] in the text box at ([x], [y]) (screen px), replacing what's there; false if there's none. */
        fun setField(x: Int, y: Int, text: String): Boolean = false
        /** Clicks the visible item whose label is exactly [label] (any window); the lowest on screen when [last]. */
        fun pressExact(label: String, last: Boolean): Boolean = false
        /** Every text on screen uncut (a long note's whole text box), at most [max] characters. */
        fun fullText(max: Int): String = screenText()
        /** Like [screenText] but from every window on screen (the lock screen and Samsung's overlays too). */
        fun allText(): String = screenText()
        /** Taps the visible thing labelled [label] (never payments, passwords, OTPs…); whether it did. */
        fun tapText(label: String): Boolean
        /** The selected text in the field with the cursor (or all of it); null if none. */
        fun selectedText(): String?
        /**
         * Where a lock pattern's dots / PIN keys are on screen [w]×[h] (LockPad JSON), or null: Android hides those
         * screens from pictures, not from Accessibility, so the viewer can draw them for Rex. Positions only.
         */
        fun lockPad(w: Int, h: Int): String? = null
        /** What the lock screen shows, for `state` (LockPad.describe); null where this Hands can't say. */
        fun lockParts(w: Int, h: Int): String? = null
        /** Turns the screen on for [ms] where XARVIS itself may not (the benco build); 0 lets go. */
        fun wake(ms: Long) {}
        /** Opens the app [packageName] (Hands may start apps from the background; XARVIS itself may not). */
        /**
         * Taps the first button whose label is one of [labels] (whole words, any case) in ANY window on screen —
         * an alarm's or a call's pop-up over another app too; buttons that only answer to a drag get a swipe up.
         * Returns the label tapped, or null.
         */
        fun pressAnywhere(labels: List<String>): String? = null

        fun openApp(packageName: String): Boolean

        /** Opens a web address in the browser (Task mode); false where it can't. */
        fun openUrl(url: String): Boolean = false

        // ---- XARVIS using the phone by itself (PhoneAgent) ----
        /**
         * What's on the screen, for the brain: JSON {"app","w","h","els":[{"t":label,"c":tappable,"e":editable,
         * "p":password,"x","y" (centre, px)}]}, top to bottom.
         */
        fun screenElements(): String
        /** The package of the app in front, "" when nothing can be read; null where this Hands can't say it quickly. */
        fun frontPackage(): String? = null

        /**
         * Watches until one of [packages] is in front or [ms] are over, and gives the app that was in front at the last
         * look ("" when it couldn't see); null where Hands can't watch by itself. Not on the main thread.
         */
        fun awaitFront(packages: List<String>, ms: Long): String? = null
        /** Like [screenElements] with up to [max] things listed (Claude's missions want the whole screen). */
        fun screenElements(max: Int): String = screenElements()
        /** A yes/no question shown on top of whatever app is open; [onAnswer] gets Rex's tap (no after 60 s). */
        fun ask(question: String, onAnswer: (Boolean) -> Unit)
    }

    /** Whether this build has Hands inside XARVIS (the S22's). */
    val builtIn: Boolean = BuildConfig.FLAVOR == "full"

    /** The connected service, or null while it's switched off. */
    @Volatile var service: Hands? = null

    /** A call (app, contact, video) asked for while Hands was off: it runs when Rex switches it on. */
    @Volatile var pendingCall: Triple<String, String, Boolean>? = null

    /** Teach mode ("show me once"): while set, Hands passes Rex's taps, typing and app changes here. */
    @Volatile var teach: ((com.xarvis.ai.task.TeachEvent) -> Unit)? = null

    /** XARVIS's awareness (aware/Board): each notification this phone shows — app package, title, text. */
    @Volatile var notification: ((String, String, String) -> Unit)? = null

    /** A notification that may be a command by text message (sms/TextRoad); true = it was one, keep it to yourself.
     *  Package, sender, text and the notification's Reply button. */
    @Volatile var textMessage: ((String, String, String, android.app.Notification.Action?) -> Boolean)? = null

    /** The Reply button of a message's notification, if it has one. */
    fun replyButton(n: android.app.Notification): android.app.Notification.Action? =
        n.actions.orEmpty().firstOrNull { a -> a.remoteInputs.orEmpty().any { it.allowFreeFormInput } }

    /** The app that last came to the front, and when (for the status card). */
    @Volatile var front: String? = null
    @Volatile var frontAt: Long = 0

    fun isRunning(): Boolean = service != null

    /** Why Android refused the last screenshot (null after one came), for mission reports. */
    @Volatile var shotProblem: String? = null

    /** Android's TakeScreenshotCallback error codes in plain words. */
    fun shotError(code: Int): String = when (code) {
        1 -> "Android's internal error (code 1)"
        2 -> "XARVIS Hands isn't allowed to take screenshots (code 2): switch Hands off and on again"
        3 -> "asked again too soon (code 3)"
        4 -> "no such display (code 4)"
        5 -> "no such window (code 5)"
        6 -> "the app on screen blocks screenshots (code 6)"
        else -> "code $code"
    }

    /** Whether XARVIS's own Accessibility service is switched on in Settings (any app can read this). */
    fun switchedOn(context: Context): Boolean = runCatching {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty().contains("${context.packageName}/", ignoreCase = true)
    }.getOrDefault(false)

    /** A live log of what Hands did, newest last (shown on ☰ → XARVIS Hands). */
    val logLines: MutableList<String> = Collections.synchronizedList(ArrayList())

    fun log(m: String) {
        val line = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date()) + "  " + m
        synchronized(logLines) {
            logLines.add(line)
            while (logLines.size > 60) logLines.removeAt(0)
        }
        Log.i("XarvisHands", m)
    }
}
