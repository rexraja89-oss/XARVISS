package com.xarvis.ai.view

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RectF
import android.media.MediaCodec
import android.net.ConnectivityManager
import android.net.Network
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.xarvis.ai.hands.LockPad
import com.xarvis.ai.hands.Reconnect
import com.xarvis.ai.hands.StreamMsg
import com.xarvis.ai.net.DeviceLink
import com.xarvis.ai.net.Peer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * Remote control of a linked phone. Shared by XARVIS (RemoteScreenActivity) and the separate XARVIS Remote app
 * (its viewer), so both look and behave the same; each app hands over its own [link]. Smooth mode: the other phone's screen arrives as
 * live H.264 video over one encrypted connection (DeviceLink.Channel) and is decoded by this phone's
 * hardware decoder in low-latency mode; the finger goes back live (down / moves / up), so lists scroll as
 * you drag. Until Rex allows screen sharing on the other phone it shows screenshots (~3 a second) on the
 * same connection, with "⚡ Make it smooth". An older XARVIS on the other phone gets the first version's
 * picture-by-picture requests. The top line shows the real delay (a ping there and back).
 */
abstract class RemoteViewActivity : Activity(), SurfaceHolder.Callback {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val ui = Handler(Looper.getMainLooper())
    private val sender = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var stage: FrameLayout
    private lateinit var video: SurfaceView
    private lateinit var picture: ImageView
    /** The other phone's pattern dots / PIN keys when Android hides that screen from the picture. */
    private lateinit var padView: PadOverlay
    private lateinit var smoothButton: Button
    private lateinit var lockButton: Button
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var exitFull: TextView

    /** Full screen: only the other phone's screen (this phone's own bars hidden too); "⋯" in the corner undoes it. */
    private fun setFull(on: Boolean) {
        topBar.visibility = if (on) View.GONE else View.VISIBLE
        bottomBar.visibility = if (on) View.GONE else View.VISIBLE
        exitFull.visibility = if (on) View.VISIBLE else View.GONE
        if (Build.VERSION.SDK_INT >= 30) window.insetsController?.let { c ->
            if (on) {
                c.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                c.hide(android.view.WindowInsets.Type.systemBars())
            } else {
                c.show(android.view.WindowInsets.Type.systemBars())
            }
        }
        runCatching { getSharedPreferences("remote_view", MODE_PRIVATE).edit().putBoolean("full", on).apply() }
    }

    /** The less-used buttons. */
    private fun moreMenu(anchor: View) {
        val m = android.widget.PopupMenu(this, anchor)
        m.menu.add(0, 1, 0, "📋 Paste to it")
        m.menu.add(0, 2, 1, "📋 Copy from it")
        if (canSendFiles) m.menu.add(0, 3, 2, "📁 Send file")
        m.menu.add(0, 4, 3, "⛶ Full screen")
        m.menu.add(0, 5, 4, if (link.remoteOverMobile) "📶 Stop using mobile data" else "📶 Faster: use mobile data")
        m.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> pasteToIt()
                2 -> copyFromIt()
                3 -> pickFile()
                4 -> setFull(true)
                5 -> if (link.remoteOverMobile) overMobile(false) else askMobile()
            }
            true
        }
        m.show()
    }

    /** It costs mobile data, so say so before switching it on. */
    private fun askMobile() {
        android.app.AlertDialog.Builder(this)
            .setTitle("Faster remote view with mobile data?")
            .setMessage(
                "This phone stays on Wi-Fi. Only the remote view goes over this phone's mobile data, and only when the " +
                    "Wi-Fi networks don't allow a direct line. It uses your data plan: the MB used are shown at the top.",
            )
            .setPositiveButton("Use mobile data") { _, _ -> overMobile(true) }
            .setNegativeButton("No", null)
            .show()
    }

    private fun overMobile(on: Boolean) {
        link.remoteOverMobile = on
        val ch = channel
        if (on && ch != null && ch.route != "relay") return // already a quick line; the switch waits for a slow one
        if (on && link.mobileNetwork() == null) {
            android.widget.Toast.makeText(this, "Switched on, but mobile data isn't on beside Wi-Fi right now.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        // Say goodbye; the other phone closes the line and this one connects again by the new road.
        if (on || ch?.overMobile == true) send(StreamMsg.BYE)
    }
    @Volatile private var remoteLocked = false

    private var peer: Peer? = null
    @Volatile private var channel: DeviceLink.Channel? = null
    @Volatile private var mode = "" // "video", "jpeg", or "poll" (older XARVIS on the other phone)
    @Volatile private var leaving = false
    /** In the background: the session is closed (no data, the other phone's screen is free) until it's shown again. */
    @Volatile private var hidden = false
    @Volatile private var shownAgain: CompletableDeferred<Unit>? = null
    /** Choosing a file to send: only a moment away, so the session stays. */
    @Volatile private var picking = false
    private var screenW = 0
    private var screenH = 0
    private var videoW = 0
    private var videoH = 0
    @Volatile private var decoder: MediaCodec? = null
    @Volatile private var surfaceReady = false
    @Volatile private var framesShown = 0
    @Volatile private var rttMs = -1L
    private var shown: Bitmap? = null
    private var tracking = false
    private var lastMoveAt = 0L
    private val gate by lazy { com.xarvis.ai.hands.TouchGate(android.view.ViewConfiguration.get(this).scaledTouchSlop.toFloat()) }
    private val holdCheck = Runnable { if (tracking) fingers(gate.hold(System.currentTimeMillis())) }
    /** The finger's path on a locked screen, sent whole when it lifts ({x, y, ms since down}). */
    private var drawn: org.json.JSONArray? = null
    private var drawnAt = 0L
    // Older-XARVIS mode: the whole touch is sent when the finger lifts.
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L

    /** The app's link to its phones (XARVIS's, or XARVIS Remote's own). */
    protected abstract val link: DeviceLink

    /** Whether the other side takes files (XARVIS phones do; XARVIS Remote doesn't). */
    protected open val canSendFiles: Boolean = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val d = resources.displayMetrics.density
        // Small, icon-only buttons in one row: the other phone's screen gets the room (Rex, 5 Dec 2026: "increase the
        // screen area by reducing controls & info… I can easily read and tap small information").
        fun button(t: String, onClick: () -> Unit) = Button(this).apply {
            text = t; isAllCaps = false; textSize = 15f; setOnClickListener { onClick() }
            minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
            setPadding(0, (6 * d).toInt(), 0, (6 * d).toInt())
        }
        fun row(vararg views: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            views.forEach { addView(it, LinearLayout.LayoutParams(0, (40 * d).toInt(), 1f)) }
        }
        status = TextView(this).apply {
            text = "Connecting…"; textSize = 11f; setTextColor(Color.WHITE)
            maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding((10 * d).toInt(), (3 * d).toInt(), (6 * d).toInt(), (3 * d).toInt())
            // Tap the line to try again now (while waiting to reconnect, or after the other phone said no).
            setOnClickListener { tryNow() }
        }
        video = SurfaceView(this).apply { holder.addCallback(this@RemoteViewActivity) }
        picture = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        padView = PadOverlay(this) { content() }
        // Full screen: a small see-through button in the corner brings the controls back.
        exitFull = TextView(this).apply {
            text = "⋯"; textSize = 20f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(110, 0, 0, 0)); visibility = View.GONE
            setOnClickListener { setFull(false) }
        }
        stage = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(picture, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(video, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
            addView(padView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(exitFull, FrameLayout.LayoutParams((44 * d).toInt(), (44 * d).toInt(), Gravity.TOP or Gravity.END))
            setOnTouchListener { _, e -> onTouch(e) }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                fitVideo()
                padView.invalidate()
            }
        }
        smoothButton = button("⚡ Live") { makeSmooth() }.apply { visibility = View.GONE; textSize = 12f; setPadding((8 * d).toInt(), 0, (8 * d).toInt(), 0) }
        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(status, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(smoothButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (32 * d).toInt()))
            addView(button("⛶") { setFull(true) }.apply { textSize = 14f }, LinearLayout.LayoutParams((40 * d).toInt(), (32 * d).toInt()))
        }
        lockButton = button("🔒") { if (remoteLocked) unlock() else confirmLock() }
        lateinit var more: Button
        more = button("⋯") { moreMenu(more) }
        bottomBar = row(
            button("◀") { key("back") }, button("⬤") { key("home") }, button("▢") { key("recents") },
            button("🔔") { key("notifications") }, button("⚙") { key("quick") }, button("⌨") { type() },
            lockButton, more, button("✖") { finish() },
        )
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#101418"))
            addView(topBar)
            addView(stage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(bottomBar)
        }
        setContentView(col)
        if (runCatching { getSharedPreferences("remote_view", MODE_PRIVATE).getBoolean("full", false) }.getOrDefault(false)) setFull(true)
        scope.launch { run() }
        ui.postDelayed(ticker, 1000)
        watchNetwork()
    }

    // ---- connecting ----

    private suspend fun run() {
        running = true
        try {
            connectAndStay()
        } finally {
            running = false
        }
    }

    /**
     * Finds the phone, then keeps a session going: when the line drops (Wi-Fi ↔ mobile data, a call pausing data, the
     * direct line going quiet) it reconnects by itself, keeping the last picture on screen. Only a "no" from the other
     * phone (STOP, a switch off) or leaving the screen ends it.
     */
    private suspend fun connectAndStay() {
        val wanted = intent.getStringExtra(EXTRA_DEVICE)
        val wantedId = intent.getStringExtra(EXTRA_PEER_ID)
        var tries = 0
        var found: Peer? = null
        while (found == null && scope.isActive && !leaving) {
            found = withContext(Dispatchers.IO) {
                wantedId?.let { link.peerById(it) }
                    ?: wanted?.let { link.findPeer(it) }
                    ?: runCatching { link.reachable().firstOrNull()?.first }.getOrNull()
                    // Just one linked phone: keep trying it (the sessions below retry until it answers).
                    ?: link.pairedPeers().singleOrNull()
            }
            if (found == null) {
                if (link.pairedPeers().isEmpty()) {
                    status.text = "⚠ No phone is linked yet. Link one first (say \"pair with …\" with both phones on the same Wi-Fi)."
                    return
                }
                tries++
                status.text = "🔄 I can't reach your linked phones yet. Trying again… ${Reconnect.hint(tries)}".trimEnd()
                waitToRetry(tries)
            }
        }
        val p = found ?: return
        peer = p
        var fails = 0
        while (scope.isActive && !leaving) {
            if (hidden) {
                status.text = "⏸ Paused while this screen is hidden"
                val back = CompletableDeferred<Unit>()
                shownAgain = back
                if (hidden) back.await()
                shownAgain = null
                fails = 0
                if (leaving) return
            }
            when (session(p, fails)) {
                End.VIDEO -> {
                    status.text = "⚡ Switching to live video…"
                    fails = 0
                }
                End.LOST -> {
                    fails = 1
                    waitToRetry(fails)
                }
                End.DROPPED -> {
                    fails++
                    waitToRetry(fails)
                }
                End.STOP -> return
            }
        }
    }

    /** How a session ended: switch to video, lost after working, couldn't connect, or a "no" (don't retry). */
    private enum class End { VIDEO, LOST, DROPPED, STOP }

    @Volatile private var running = false
    @Volatile private var retryNow: CompletableDeferred<Unit>? = null

    private suspend fun waitToRetry(n: Int) {
        if (hidden) return
        val kick = CompletableDeferred<Unit>()
        retryNow = kick
        withTimeoutOrNull(Reconnect.waitMs(n)) { kick.await() }
        retryNow = null
    }

    /** Tapping the status line: skip the wait, or start again after a "no". */
    private fun tryNow() {
        if (leaving) return
        val waiting = retryNow
        if (waiting != null) {
            waiting.complete(Unit)
        } else if (!running) {
            status.text = "Connecting…"
            scope.launch { run() }
        }
    }

    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    /** A network came (back): Wi-Fi joined, mobile data back after a call — reconnect without waiting. */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // A moment for the relay to reconnect on the new network first.
                ui.postDelayed({ retryNow?.complete(Unit) }, 1_500)
            }
        }
        if (runCatching { cm.registerDefaultNetworkCallback(cb) }.isSuccess) networkCallback = cb
    }

    /** One connection to [p] ([attempt] > 0: reconnecting after [attempt] failed tries). */
    private suspend fun session(p: Peer, attempt: Int): End {
        status.text = if (attempt == 0) "Connecting to ${p.name}…" else "🔄 Reconnecting to ${p.name}…"
        val opened = runCatching {
            withContext(Dispatchers.IO) {
                link.openChannel(p, "stream", JSONObject().put("max", MAX_SIDE).put("kbps", KBPS))
            }
        }
        val (head, ch) = opened.getOrElse { e ->
            if (e is CancellationException) throw e
            val why = e.message ?: e.javaClass.simpleName
            if (why.contains("unknown request", ignoreCase = true)) {
                pollLoop(p) // the other phone has an older XARVIS
                return if (hidden && !leaving) End.LOST else End.STOP
            }
            return if (Reconnect.isRefusal(why)) {
                status.text = "⚠ ${p.name}: $why\n(Tap here to try again.)"
                End.STOP
            } else {
                status.text = "🔄 ${p.name}: $why. Trying again… ${Reconnect.hint(attempt + 1)}".trimEnd()
                End.DROPPED
            }
        }
        if (hidden) { // hidden while it was connecting
            runCatching { sender.execute { runCatching { ch.send(StreamMsg.BYE) }; runCatching { ch.close() } } }
            return End.LOST
        }
        channel = ch
        lastFrameAt = System.currentTimeMillis()
        screenW = head.optInt("w")
        screenH = head.optInt("h")
        mode = head.optString("mode")
        if (mode == "video") {
            videoW = head.optInt("vw")
            videoH = head.optInt("vh")
            picture.visibility = View.GONE
            smoothButton.visibility = View.GONE
            fitVideo()
            startDecoder()
        } else {
            video.layoutParams = FrameLayout.LayoutParams(1, 1, Gravity.CENTER)
            picture.visibility = View.VISIBLE
            // The benco can't do live video (no screen sharing in its build): no "Make it smooth" there.
            smoothButton.visibility = if (head.optBoolean("smoothable", true)) View.VISIBLE else View.GONE
        }
        status.text = "🖥 ${p.name} · connected"
        // XARVIS Helper without its Accessibility switch: Rex can see but not tap (the ticker keeps saying so).
        viewOnly = !head.optBoolean("control", true)
        val next = withContext(Dispatchers.IO) { readLoop(p, ch) }
        channel = null
        ch.close()
        stopDecoder()
        padView.pad = null
        return next
    }

    /** Everything the other phone sends, until the connection closes. Blocks: runs on an IO thread. */
    private fun readLoop(p: Peer, ch: DeviceLink.Channel): End {
        try {
            while (true) {
                val (type, payload) = ch.receive()
                when (type) {
                    StreamMsg.VIDEO_CONFIG -> feed(payload, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                    StreamMsg.VIDEO_FRAME -> {
                        lastFrameAt = System.currentTimeMillis()
                        send(StreamMsg.VIDEO_SHOWN) // "got it": the host holds back while frames pile up (VideoPacer)
                        feed(payload, 0)
                    }
                    StreamMsg.JPEG -> {
                        lastFrameAt = System.currentTimeMillis()
                        send(StreamMsg.SHOWN) // "got it": the host sends the next only then (no backlog)
                        val bmp = BitmapFactory.decodeByteArray(payload, 0, payload.size) ?: continue
                        framesShown++
                        runOnUiThread {
                            picture.setImageBitmap(bmp)
                            shown = bmp
                            if (padView.pad != null) padView.invalidate()
                        }
                    }
                    StreamMsg.PONG -> if (payload.size == 8) rttMs = (System.nanoTime() - ByteBuffer.wrap(payload).long) / 1_000_000
                    StreamMsg.INFO -> {
                        val info = JSONObject(String(payload))
                        if (info.optString("switch") == "video") return End.VIDEO
                        if (info.has("clip")) runOnUiThread { gotClip(if (info.isNull("clip")) null else info.optString("clip")) }
                        if (info.has("locked")) info.optBoolean("locked").let { locked -> runOnUiThread { setLocked(locked) } }
                        if (info.has("pad")) {
                            val pad = if (info.isNull("pad")) null else runCatching { LockPad.fromJson(info.getJSONObject("pad")) }.getOrNull()
                            runOnUiThread { padView.pad = pad }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (leaving) return End.STOP
            if (hidden) return End.LOST
            val why = e.message ?: "disconnected"
            if (Reconnect.isRefusal(why)) {
                runOnUiThread { status.text = "⚠ ${p.name}: $why\n(Tap here to try again.)" }
                return End.STOP
            }
            // The last picture stays; taps wait (no channel) until the line is back.
            runOnUiThread { status.text = "🔄 ${p.name}: $why. Reconnecting…" }
            return End.LOST
        }
    }

    // ---- video ----

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        startDecoder()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        stopDecoder()
    }

    private fun startDecoder() {
        if (mode != "video" || !surfaceReady || decoder != null || videoW == 0 || videoH == 0) return
        val d = createDecoder(video.holder.surface)
        if (d == null) {
            status.text = "⚠ This phone couldn't start its video decoder."
            return
        }
        decoder = d
        Thread({ drain(d) }, "xarvis-remote-decode").start()
        send(StreamMsg.KEY_FRAME) // start from a full picture
    }

    private fun createDecoder(out: Surface): MediaCodec? {
        fun make(lowLatency: Boolean): MediaCodec? = runCatching {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, videoW, videoH)
            if (lowLatency && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                codec.configure(format, out, null, 0)
                codec.start()
            } catch (e: Exception) {
                codec.release()
                throw e
            }
            codec
        }.getOrNull()
        return make(true) ?: make(false)
    }

    /** Network thread: hand one encoded frame to the decoder (dropped if the decoder isn't ready). */
    private fun feed(bytes: ByteArray, flags: Int) {
        val d = decoder ?: return
        try {
            val i = d.dequeueInputBuffer(30_000)
            if (i < 0) {
                send(StreamMsg.KEY_FRAME) // fell behind: start again from a full picture
                return
            }
            val buf = d.getInputBuffer(i) ?: return
            buf.clear()
            if (bytes.size > buf.capacity()) {
                d.queueInputBuffer(i, 0, 0, 0, 0)
                send(StreamMsg.KEY_FRAME)
                return
            }
            buf.put(bytes)
            d.queueInputBuffer(i, 0, bytes.size, System.nanoTime() / 1000, flags)
        } catch (e: IllegalStateException) {
            // The decoder is being stopped (screen turned off / leaving).
        }
    }

    /** Show each decoded picture at once — no waiting for its time, which is what keeps the delay low. */
    private fun drain(d: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (decoder === d) {
            val i = try {
                d.dequeueOutputBuffer(info, 20_000)
            } catch (e: IllegalStateException) {
                break
            }
            if (i >= 0) {
                try {
                    d.releaseOutputBuffer(i, true)
                } catch (e: IllegalStateException) {
                    break
                }
                framesShown++
            }
        }
    }

    private fun stopDecoder() {
        val d = decoder ?: return
        decoder = null
        runCatching { d.stop() }
        runCatching { d.release() }
    }

    /** Size the video to the other phone's screen shape, centred. */
    private fun fitVideo() {
        if (mode != "video" || screenW == 0 || screenH == 0 || stage.width == 0 || stage.height == 0) return
        val scale = minOf(stage.width.toFloat() / screenW, stage.height.toFloat() / screenH)
        val w = (screenW * scale).toInt()
        val h = (screenH * scale).toInt()
        val lp = video.layoutParams
        if (lp.width != w || lp.height != h) video.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }

    // ---- touches and buttons ----

    /** Where the other phone's screen is drawn on this one. */
    private fun content(): RectF? {
        if (mode == "video") {
            return if (video.width > 1) RectF(video.left.toFloat(), video.top.toFloat(), video.right.toFloat(), video.bottom.toFloat()) else null
        }
        val b = shown ?: return null
        val scale = minOf(stage.width.toFloat() / b.width, stage.height.toFloat() / b.height)
        val left = (stage.width - b.width * scale) / 2
        val top = (stage.height - b.height * scale) / 2
        return RectF(left, top, left + b.width * scale, top + b.height * scale)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun onTouch(e: MotionEvent): Boolean {
        val r = content() ?: return true
        val nx = ((e.x - r.left) / r.width()).coerceIn(0f, 1f).toDouble()
        val ny = ((e.y - r.top) / r.height()).coerceIn(0f, 1f).toDouble()
        if (mode == "poll") return pollTouch(e, nx, ny)
        // A locked screen (pattern, PIN pad): the pattern only counts as one unbroken swipe, and sent piece by piece
        // over the network the gaps broke it (Rex, 5 Dec 2026: four tries, "too slow to draw it correctly"). So the
        // drawing is kept here and sent whole when the finger lifts; the other phone replays it as one smooth gesture.
        if (remoteLocked || padView.pad != null) return drawWhole(e, r, nx, ny)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Taps always go through, even while the picture is still (Rex, 12 Nov 2026: the "frozen" pause got in
                // the way more than it helped). "Down" itself waits until it's clear what the touch is (TouchGate:
                // sent at once, a scroll looked like a long-press on the other phone and selected text, 9 Dec 2026).
                tracking = r.contains(e.x, e.y)
                if (tracking) {
                    gate.down(e.x, e.y, nx, ny, System.currentTimeMillis())
                    ui.removeCallbacks(holdCheck)
                    ui.postDelayed(holdCheck, gate.holdMs)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val now = System.currentTimeMillis()
                if (tracking && (!gate.sent || now - lastMoveAt >= MOVE_EVERY_MS)) {
                    val out = gate.move(e.x, e.y, nx, ny)
                    if (out.isNotEmpty()) {
                        lastMoveAt = now
                        ui.removeCallbacks(holdCheck)
                        fingers(out)
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (tracking) {
                tracking = false
                ui.removeCallbacks(holdCheck)
                fingers(gate.up(nx, ny))
            }
        }
        return true
    }

    private fun drawWhole(e: MotionEvent, r: RectF, nx: Double, ny: Double): Boolean {
        val now = System.currentTimeMillis()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!r.contains(e.x, e.y)) return true
                drawnAt = now
                drawn = org.json.JSONArray().put(org.json.JSONArray().put(nx).put(ny).put(0))
                padView.trail = listOf(nx to ny)
            }
            MotionEvent.ACTION_MOVE -> drawn?.let { pts ->
                if (now - lastMoveAt >= MOVE_EVERY_MS) {
                    lastMoveAt = now
                    pts.put(org.json.JSONArray().put(nx).put(ny).put(now - drawnAt))
                    padView.trail = padView.trail + (nx to ny)
                }
            }
            MotionEvent.ACTION_UP -> drawn?.let { pts ->
                drawn = null
                pts.put(org.json.JSONArray().put(nx).put(ny).put(now - drawnAt))
                command(JSONObject().put("kind", "path").put("pts", pts))
                // Keep the line on screen a moment so it's clear what was sent.
                padView.postDelayed({ if (drawn == null) padView.trail = emptyList() }, 900)
            }
            MotionEvent.ACTION_CANCEL -> { drawn = null; padView.trail = emptyList() }
        }
        return true
    }

    private fun fingers(out: List<com.xarvis.ai.hands.TouchGate.Out>) = out.forEach { finger(it.action, it.x, it.y) }

    private fun finger(action: String, x: Double, y: Double) =
        send(StreamMsg.TOUCH, JSONObject().put("a", action).put("x", x).put("y", y).toString().toByteArray())

    private fun key(name: String) = command(JSONObject().put("kind", "key").put("name", name))

    /** Lock asks first: getting back in means drawing the other phone's pattern (or typing its PIN) here. */
    private fun confirmLock() {
        val name = peer?.name ?: "the other phone"
        AlertDialog.Builder(this)
            .setTitle("Lock $name?")
            .setMessage("Its screen turns off. To get back in, tap 🔓 Unlock here and draw its pattern (or type its PIN) on the picture.")
            .setPositiveButton("Lock") { _, _ ->
                key("lock")
                setLocked(true)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Wake the other phone and open its pattern / PIN screen, for Rex to draw on the picture. */
    private fun unlock() {
        command(JSONObject().put("kind", "unlock"))
        android.widget.Toast.makeText(
            this, "Waking ${peer?.name ?: "it"}… now draw its pattern (or type its PIN) on the picture.", android.widget.Toast.LENGTH_LONG,
        ).show()
    }

    private fun setLocked(locked: Boolean) {
        remoteLocked = locked
        lockButton.text = if (locked) "🔓" else "🔒"
    }

    private fun makeSmooth() {
        command(JSONObject().put("kind", "smooth"))
        status.text = "On ${peer?.name ?: "the other phone"}'s screen (shown here), tap “Start now”. Live video starts right after."
    }

    private fun type() {
        val box = EditText(this).apply { hint = "Text to type on the other phone" }
        val enter = CheckBox(this).apply { text = "Then press Enter / Send"; isChecked = false }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (16 * resources.displayMetrics.density).toInt()
            setPadding(p, p / 2, p, 0)
            addView(box); addView(enter)
        }
        AlertDialog.Builder(this)
            .setTitle("Type on ${peer?.name ?: "the other phone"}")
            .setMessage("Tap a text box on its screen first, so the text goes there.")
            .setView(form)
            .setPositiveButton("Type") { _, _ ->
                command(JSONObject().put("kind", "text").put("text", box.text.toString()).put("enter", enter.isChecked))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** A key / text / gesture: on the stream, or (older XARVIS) as its own request. */
    private fun command(cmd: JSONObject) {
        if (mode != "poll") {
            send(StreamMsg.INPUT, cmd.toString().toByteArray())
            return
        }
        val p = peer ?: return
        scope.launch {
            val done = runCatching { withContext(Dispatchers.IO) { link.remoteInput(p, cmd) } }
            done.exceptionOrNull()?.let { if (it !is CancellationException) status.text = "⚠ ${it.message ?: it.javaClass.simpleName}" }
            if (done.getOrNull() == false && cmd.optString("kind") == "text") {
                status.text = "⚠ No text box is selected on ${p.name}: tap one on its screen first, then Type."
            }
        }
    }

    // ---- clipboard and files ----

    /** This phone's clipboard → the other phone's clipboard and its selected text box. */
    private fun pasteToIt() {
        val clip = getSystemService(android.content.ClipboardManager::class.java)?.primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isEmpty()) {
            status.text = "⚠ Your clipboard here is empty: copy something first."
            return
        }
        command(JSONObject().put("kind", "paste").put("text", text))
        status.text = "📋 Pasted on ${peer?.name ?: "it"} (and put on its clipboard)."
    }

    /** The other phone's selected text → this phone's clipboard (arrives as an INFO message). */
    private fun copyFromIt() {
        if (mode == "poll") {
            status.text = "⚠ Update XARVIS on ${peer?.name ?: "the other phone"} to copy from it."
            return
        }
        send(StreamMsg.INPUT, JSONObject().put("kind", "copy").toString().toByteArray())
    }

    private fun gotClip(text: String?) {
        if (text.isNullOrEmpty()) {
            status.text = "⚠ Nothing to copy: tap a text box on its screen (or select some text) first."
            return
        }
        getSystemService(android.content.ClipboardManager::class.java)
            ?.setPrimaryClip(android.content.ClipData.newPlainText("From ${peer?.name ?: "linked phone"}", text))
        status.text = "📋 Copied here: " + text.take(60) + if (text.length > 60) "…" else ""
    }

    private fun pickFile() {
        val pick = android.content.Intent(android.content.Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(android.content.Intent.CATEGORY_OPENABLE).setType("*/*")
        picking = runCatching { startActivityForResult(pick, PICK_FILE) }.isSuccess
    }

    @Deprecated("A plain Activity's result callback; this screen has no Compose")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        if (requestCode == PICK_FILE) picking = false
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != PICK_FILE || resultCode != RESULT_OK || uri == null) return
        val p = peer ?: return
        val name = displayName(uri)
        status.text = "📁 Sending $name to ${p.name}…"
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: error("couldn't read it")
                    if (bytes.size > MAX_FILE_BYTES) error("it's over ${MAX_FILE_BYTES / 1_000_000} MB")
                    link.sendFile(p, name, contentResolver.getType(uri) ?: "application/octet-stream", bytes)
                }
            }
            status.text = result.fold(
                { "📁 Sent: $it is in ${p.name}'s Downloads › XARVIS." },
                { "⚠ Couldn't send $name: ${it.message ?: it.javaClass.simpleName}" },
            )
        }
    }

    private fun displayName(uri: android.net.Uri): String =
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"

    /** Off the main thread, in order. */
    private fun send(type: Int, payload: ByteArray = ByteArray(0)) {
        val ch = channel ?: return
        runCatching { sender.execute { runCatching { ch.send(type, payload) } } }
    }

    /** How the stream travels: home Wi-Fi, Tailscale, or the relay (away from home, lighter pictures). */
    private fun routeLabel(): String = when (channel?.route) {
        "relay" -> " · 🌐 Relay"
        "direct" -> channel?.takeIf { it.overMobile }?.let { " · ⚡ Direct · 📶 mobile data %.1f MB".format(java.util.Locale.US, it.bytes / 1_000_000.0) } ?: " · ⚡ Direct"
        "tailscale" -> " · Tailscale"
        "wifi" -> " · 🏠 Wi-Fi"
        else -> ""
    }

    /** When the last picture arrived. */
    @Volatile private var lastFrameAt = 0L

    /** No new picture for a while (live video comes several times a second even on a still screen). */
    private fun still(): Boolean =
        channel != null && padView.pad == null &&
            System.currentTimeMillis() - lastFrameAt > if (mode == "video") STILL_VIDEO_MS else STILL_PICTURE_MS

    /** The only note about a still picture: the other phone said it's locked (its screen is off). Taps are never paused. */
    private fun lockedNote(): String? =
        if (remoteLocked && still()) "🔒 ${peer?.name ?: "The other phone"} is locked and its screen is off. Tap 🔓 Unlock (or ⬤ Home): it wakes up and shows its pattern for you to draw."
        else null

    /** XARVIS Helper on the other phone without its Accessibility switch: seeing works, tapping doesn't. */
    @Volatile private var viewOnly = false

    /** Once a second: measure the delay, and show how smooth it is. */
    private val ticker = object : Runnable {
        private var lastFrames = 0
        override fun run() {
            if (leaving) return
            send(StreamMsg.PING, ByteBuffer.allocate(8).putLong(System.nanoTime()).array())
            val fps = framesShown - lastFrames
            lastFrames = framesShown
            val p = peer
            if (p != null && channel != null) {
                val delay = if (rttMs >= 0) " · ${rttMs} ms delay" else ""
                val line = lockedNote() ?: when (mode) {
                    "video" -> "⚡ ${p.name} · live · $fps fps$delay${routeLabel()}" +
                        if (viewOnly) "\n👀 View only: to let you tap, they use \"✋ Allow tapping\" in XARVIS Helper" else ""
                    "jpeg" -> "🖥 ${p.name} · $fps pictures/s$delay${routeLabel()}" 
                    else -> null
                }
                if (line != null) {
                    status.text = line + if (padView.pad != null) "\n🔐 This screen is hidden from pictures: draw your pattern on the dots shown." else ""
                }
            }
            ui.postDelayed(this, 1000)
        }
    }

    // ---- older XARVIS on the other phone: one picture per request ----

    private suspend fun pollLoop(p: Peer) {
        mode = "poll"
        picture.visibility = View.VISIBLE
        var fails = 0
        while (scope.isActive && !leaving && !hidden) {
            try {
                val f = withContext(Dispatchers.IO) { link.remoteScreen(p, POLL_MAX_SIDE) }
                val bmp = withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(f.jpeg, 0, f.jpeg.size) }
                if (bmp != null) {
                    picture.setImageBitmap(bmp)
                    shown = bmp
                }
                fails = 0
                status.text = "🖥 ${p.name} · update XARVIS on it for live video"
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                fails++
                val why = e.message ?: e.javaClass.simpleName
                status.text = "⚠ ${p.name}: $why"
                if (fails >= 3 || STOPPERS.any { why.contains(it, ignoreCase = true) }) return
                delay(1_500)
            }
        }
    }

    private fun pollTouch(e: MotionEvent, nx: Double, ny: Double): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = nx.toFloat(); downY = ny.toFloat(); downAt = System.currentTimeMillis()
            }
            MotionEvent.ACTION_UP -> {
                val held = System.currentTimeMillis() - downAt
                val moved = Math.hypot(nx - downX, ny - downY) > 0.02
                val kind = if (moved) "swipe" else if (held > 600) "long" else "tap"
                command(
                    JSONObject().put("kind", kind).put("x", downX.toDouble()).put("y", downY.toDouble())
                        .put("x2", nx).put("y2", ny).put("ms", held.coerceIn(120, 2000)),
                )
            }
        }
        return true
    }

    /** Hidden (another app, the home screen, the screen off): end the session so it costs nothing meanwhile. */
    override fun onStop() {
        super.onStop()
        if (leaving || isChangingConfigurations || isFinishing || picking) return
        hidden = true
        retryNow?.complete(Unit)
        val ch = channel
        runCatching {
            sender.execute {
                runCatching { ch?.send(StreamMsg.BYE) }
                runCatching { ch?.close() }
            }
        }
        if (mode == "poll") peer?.let { p -> CoroutineScope(Dispatchers.IO).launch { runCatching { link.remoteScreenStop(p) } } }
    }

    /** Shown again: reconnect at once. */
    override fun onStart() {
        super.onStart()
        if (!hidden) return
        hidden = false
        shownAgain?.complete(Unit)
    }

    override fun onDestroy() {
        leaving = true
        shownAgain?.complete(Unit)
        ui.removeCallbacks(ticker)
        networkCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }
        networkCallback = null
        scope.cancel()
        val ch = channel
        channel = null
        // Say goodbye so the other phone ends at once (its red banner goes away).
        runCatching {
            sender.execute {
                runCatching { ch?.send(StreamMsg.BYE) }
                runCatching { ch?.close() }
            }
        }
        sender.shutdown()
        stopDecoder()
        if (mode == "poll") peer?.let { p -> CoroutineScope(Dispatchers.IO).launch { runCatching { link.remoteScreenStop(p) } } }
        super.onDestroy()
    }

    companion object {
        /** The linked phone to control, by name (optional: else the first one that answers). */
        const val EXTRA_DEVICE = "device"
        private const val STILL_VIDEO_MS = 2_500L
        private const val STILL_PICTURE_MS = 8_000L
        /** Or by id (a family phone with XARVIS Helper, from ☰ → Help a family phone or its help notification). */
        const val EXTRA_PEER_ID = "peer_id"
        /** Video: long side and bit rate — sharp text, and light enough for Tailscale on mobile data. */
        private const val MAX_SIDE = 1440
        private const val KBPS = 4000
        private const val MOVE_EVERY_MS = 12L
        private const val POLL_MAX_SIDE = 1100
        private const val PICK_FILE = 7401
        /** Files sent from the remote view (the other phone's limit too). */
        private const val MAX_FILE_BYTES = 25_000_000L
        private val STOPPERS = listOf("switched off", "STOP was pressed", "can't be controlled")
    }
}
