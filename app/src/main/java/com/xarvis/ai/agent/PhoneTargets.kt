package com.xarvis.ai.agent

import android.content.Context
import com.xarvis.ai.hands.ExternalHands
import com.xarvis.ai.hands.HandsBridge
import com.xarvis.ai.net.DeviceLink
import com.xarvis.ai.net.Peer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import kotlin.coroutines.resume

/** Hands' screen listing (JSON {"app","w","h","els":[…]}) as numbered elements for the brain. */
internal fun screenFrom(json: String): PhoneAgent.Screen {
    val o = runCatching { JSONObject(json) }.getOrElse { return PhoneAgent.Screen("", emptyList(), 0, 0) }
    val arr = o.optJSONArray("els")
    val elements = (0 until (arr?.length() ?: 0)).mapNotNull { i ->
        val e = arr?.optJSONObject(i) ?: return@mapNotNull null
        PhoneAgent.Element(
            n = i + 1, label = e.optString("t"), tappable = e.optBoolean("c"), editable = e.optBoolean("e"),
            password = e.optBoolean("p"), x = e.optInt("x"), y = e.optInt("y"), id = e.optString("i"),
            hint = e.optString("h"), value = e.optString("v"),
        )
    }
    return PhoneAgent.Screen(o.optString("app"), elements, o.optInt("w"), o.optInt("h"))
}

/** This phone, through its own Hands: built into XARVIS on the S22, the separate Hands app on the benco. */
class LocalPhone(
    private val context: Context,
    override val name: String,
    /** How many things a screen listing may hold: 60 for the brain; Claude's missions ask for the whole screen. */
    private val maxElements: Int = 60,
    /** The name on the red "… is controlling this phone · STOP" banner (Codex's own line shows "Codex"). */
    private val banner: String = "XARVIS",
) : PhoneAgent.Target {
    @Volatile private var stop = false
    private var width = 0
    private var height = 0

    private fun hands(): HandsBridge.Hands = HandsBridge.service ?: ExternalHands.get(context)
        ?: throw IllegalStateException("XARVIS Hands is off on this phone — switch it on in ☰ → XARVIS Hands")

    fun available(): Boolean = HandsBridge.service != null || ExternalHands.get(context) != null

    override suspend fun begin() = withContext(Dispatchers.IO) {
        val h = hands()
        h.controlBanner(banner) {
            stop = true
            h.controlBanner(null) {}
        }
    }

    override suspend fun end() = withContext(Dispatchers.IO) { runCatching { hands().controlBanner(null) {} }.let { } }

    override suspend fun click(label: String): Boolean = withContext(Dispatchers.IO) { acted();
        runCatching { hands().tapText(label) }.getOrDefault(false)
    }

    override suspend fun banner(show: Boolean) {
        if (show) runCatching { begin() } else withContext(Dispatchers.IO) { runCatching { hands().controlBanner(null) {} }.let { } }
    }

    // The same screen asked for again with nothing done in between (a step, the money check, the answer): reuse it.
    // On the G-Tab each listing is a round trip to the Hands app, so a live "read" listed the screen three times.
    @Volatile private var cached: PhoneAgent.Screen? = null
    @Volatile private var cachedAt = 0L
    private fun acted() { cached = null }

    override suspend fun screen(): PhoneAgent.Screen = withContext(Dispatchers.IO) {
        cached?.takeIf { System.currentTimeMillis() - cachedAt < SCREEN_REUSE_MS }?.let { return@withContext it }
        screenFrom(if (maxElements == 60) hands().screenElements() else hands().screenElements(maxElements)).also {
            width = it.width; height = it.height
            cached = it; cachedAt = System.currentTimeMillis()
        }
    }

    override suspend fun tap(x: Int, y: Int) = withContext(Dispatchers.IO) { acted();
        hands().gesture("tap", x.toFloat(), y.toFloat(), x.toFloat(), y.toFloat(), 60).let { }
    }

    override suspend fun openUrl(url: String): Boolean = withContext(Dispatchers.IO) { acted(); runCatching { hands().openUrl(url) }.getOrDefault(false) }

    // Built-in Hands works on the main thread; the Hands app answers by broadcast on the main thread, so asking it
    // from there would wait on itself.
    override suspend fun setText(x: Int, y: Int, text: String): Boolean =
        withContext(if (HandsBridge.service != null) Dispatchers.Main else Dispatchers.IO) {
            acted()
            runCatching { hands().setField(x, y, text) }.getOrDefault(false)
        }

    override suspend fun enter(): Boolean = withContext(Dispatchers.IO) { acted(); runCatching { hands().typeText("", true) }.getOrDefault(false) }

    override suspend fun longPress(x: Int, y: Int) = withContext(Dispatchers.IO) { acted();
        hands().gesture("long", x.toFloat(), y.toFloat(), x.toFloat(), y.toFloat(), 700).let { }
    }

    override suspend fun fullText(): String? = withContext(Dispatchers.IO) { runCatching { hands().fullText(FULL_TEXT_MAX) }.getOrNull() }

    override fun lookProblem(): String? = if (HandsBridge.service != null) HandsBridge.shotProblem else null

    /** The screen as a JPEG (max 1080 px wide), for the brain that sees; null when Android won't give one. */
    override suspend fun look(): ByteArray? {
        if (HandsBridge.service != null) HandsBridge.shotProblem = "no answer from Android within 4 s"
        val frame = withTimeoutOrNull(4_000) {
            suspendCancellableCoroutine<android.graphics.Bitmap?> { cont ->
                runCatching { hands().screenshot { cont.resumeWith(Result.success(it)) } }.onFailure { cont.resumeWith(Result.success(null)) }
            }
        } ?: return null
        return withContext(Dispatchers.Default) {
            val scaled = if (frame.width > 1080) {
                android.graphics.Bitmap.createScaledBitmap(frame, 1080, frame.height * 1080 / frame.width, true)
            } else frame
            java.io.ByteArrayOutputStream().also { scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
        }
    }

    override suspend fun type(text: String): Boolean = withContext(Dispatchers.IO) { acted(); hands().typeText(text, false) }

    override suspend fun swipe(x: Float, y: Float, x2: Float, y2: Float): Boolean = withContext(Dispatchers.IO) { acted();
        val w = width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val h = height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        runCatching { hands().gesture("swipe", w * x, h * y, w * x2, h * y2, 350) }.getOrDefault(false)
    }

    /** A held finger (the live-touch path): down, still for 0.9 s so it counts as a long press, then carried and let go. */
    override suspend fun drag(x: Int, y: Int, x2: Float, y2: Float): Boolean = withContext(Dispatchers.IO) { acted();
        val w = width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val h = height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        runCatching {
            val hands = hands()
            val tx = w * x2
            val ty = h * y2
            hands.touchDown(x.toFloat(), y.toFloat())
            delay(900)
            for (i in 1..12) {
                hands.touchMove(x + (tx - x) * i / 12f, y + (ty - y) * i / 12f)
                delay(60)
            }
            delay(700) // the home screen settles under the finger
            hands.touchUp(tx, ty)
            true
        }.getOrDefault(false)
    }

    override suspend fun scroll(down: Boolean) = withContext(Dispatchers.IO) { acted();
        val w = width.takeIf { it > 0 } ?: context.resources.displayMetrics.widthPixels
        val h = height.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
        hands().scrollPage(down, w, h).let { }
    }

    override suspend fun key(name: String) = withContext(Dispatchers.IO) { acted(); hands().globalAction(name).let { } }

    override suspend fun open(app: String): String = withContext(Dispatchers.IO) { acted();
        val found = com.xarvis.ai.device.DeviceCapabilityManager(context).findApp(app)
            ?: return@withContext "there's no app called \"$app\" on this phone"
        // Settings comes back on whatever page was left open, so steps learned from its first page wouldn't fit: start it afresh.
        if (found.packageName == "com.android.settings") runCatching {
            context.startActivity(
                android.content.Intent(android.provider.Settings.ACTION_SETTINGS)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK),
            )
            kotlinx.coroutines.delay(400)
        }
        if (hands().openApp(found.packageName)) "opened ${found.label}" else "couldn't open ${found.label}"
    }

    override suspend fun stopped(): Boolean = stop

    private companion object {
        const val SCREEN_REUSE_MS = 400L
        /** `read full`: a 56-page note fits; the live line's answer holds ~900 KB. */
        const val FULL_TEXT_MAX = 300_000
    }

    /** A yes/no question on top of whatever app is open (Rex may be looking at WhatsApp, not XARVIS). */
    suspend fun ask(question: String): Boolean = suspendCancellableCoroutine { cont ->
        hands().ask(question) { yes -> if (cont.isActive) cont.resume(yes) }
    }
}

/** The linked phone (the S22, asked on the benco), through its XARVIS over the link. Needs its remote-control switch on. */
class LinkedPhone(private val link: DeviceLink, private val peer: Peer) : PhoneAgent.Target {
    override val name: String = peer.name

    override suspend fun begin() {
        link.remoteAct(peer, "begin")
    }

    override suspend fun end() {
        runCatching { link.remoteAct(peer, "end") }
    }

    override suspend fun screen(): PhoneAgent.Screen = screenFrom(link.remoteAct(peer, "elements"))

    override suspend fun tap(x: Int, y: Int) {
        link.remoteAct(peer, "tapxy", "$x,$y")
    }

    override suspend fun type(text: String): Boolean = link.remoteAct(peer, "type", text).startsWith("Typed")

    override suspend fun scroll(down: Boolean) {
        link.remoteAct(peer, "swipe", if (down) "down" else "up")
    }

    override suspend fun key(name: String) {
        link.remoteAct(peer, "key", name)
    }

    override suspend fun open(app: String): String = link.remoteAct(peer, "open", app)

    // STOP on its banner makes its next answer an error ("STOP was pressed on it"), which ends the task.
    override suspend fun stopped(): Boolean = false
}
