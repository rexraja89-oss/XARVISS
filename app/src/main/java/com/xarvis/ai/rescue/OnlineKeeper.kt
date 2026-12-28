package com.xarvis.ai.rescue

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.provider.Settings
import com.xarvis.ai.hands.HandsBridge
import com.xarvis.ai.hands.ScreenHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Keeps this phone reachable without any message from outside: cut off with Wi-Fi switched off, XARVIS presses Wi-Fi in
 * the quick settings itself ([OfflineLogic] says when). Android lets no ordinary app flip that switch, so Hands taps it.
 * It only ever switches Wi-Fi ON; it touches nothing else and never enters a pattern.
 */
object OnlineKeeper {
    private const val LOOK_MS = 10_000L
    private val logic = OfflineLogic()
    @Volatile private var poke = false

    /** [online]: Rex's other phones can reach this one. [say] shows a line here and sends it to them once back. */
    fun start(context: Context, scope: CoroutineScope, online: () -> Boolean?, say: (String) -> Unit) {
        val app = context.applicationContext
        scope.launch {
            var cpu: PowerManager.WakeLock? = null
            var waitingToTell: String? = null
            while (true) {
                var slept = 0L
                while (slept < LOOK_MS && !poke) { delay(1_000); slept += 1_000 }
                poke = false
                try {
                    val up = online() ?: continue // no other phone linked: nobody to be reached by
                    if (up) waitingToTell?.let { waitingToTell = null; say(it) }
                    val now = System.currentTimeMillis()
                    val wifi = wifiOn(app)
                    val power = app.getSystemService(PowerManager::class.java)
                    // Asleep, the processor would stop counting: hold it for the ten minutes this can take.
                    if (!up && !wifi && cpu == null) {
                        cpu = runCatching { power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "xarvis:online")?.apply { acquire(12 * 60_000L) } }.getOrNull()
                    } else if (up || wifi) {
                        runCatching { cpu?.takeIf { it.isHeld }?.release() }
                        cpu = null
                    }
                    val locked = app.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false
                    val flight = Settings.Global.getInt(app.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1
                    when (logic.next(now, up, wifi, flight, power?.isInteractive == true && !locked, ScreenHost.remoteTouchAt)) {
                        OfflineLogic.Do.WIFI_ON -> {
                            val how = wifiOnByHands(app)
                            HandsBridge.log("Offline: $how")
                            if (wifiOn(app)) waitingToTell = "🌐 I was cut off with Wi-Fi switched off, so I switched it back on myself. I'm reachable again."
                        }
                        OfflineLogic.Do.CALL_OUT -> Rescuer.callForHelp(app, "Excuse me. This is XARVIS, Rex's phone. I have lost the internet. Please swipe down from the top, and tap Wi-Fi. Thank you.")
                        OfflineLogic.Do.NOTHING -> Unit
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    HandsBridge.log("Offline check: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
    }

    /** Every notification passes here; the text message "XARVIS WIFI ON" is the road that needs no internet. */
    fun onNotification(pkg: String, text: String) {
        if (!OfflineLogic.isAsk(pkg, text)) return
        logic.asked(System.currentTimeMillis())
        poke = true
    }

    private fun wifiOn(c: Context): Boolean =
        runCatching { c.getSystemService(WifiManager::class.java)?.isWifiEnabled }.getOrNull() ?: true

    /** Presses the Wi-Fi switch and checks that it took; what happened, in words. */
    suspend fun wifiOnByHands(c: Context): String {
        if (wifiOn(c)) return "Wi-Fi is already on."
        val hands = HandsBridge.service ?: return "Wi-Fi is off and XARVIS Hands is off here, so I can't press the switch."
        val power = c.getSystemService(PowerManager::class.java)
        val wasOff = power?.isInteractive == false
        Rescuer.wakeScreen(c)
        delay(1_200)
        var seen = ""
        try {
            for (way in 0..1) {
                if (way == 0) hands.globalAction("quick") else {
                    // Android's own Wi-Fi panel; it can't show over the lock screen.
                    if (c.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked != false) break
                    hands.globalAction("back")
                    delay(600)
                    runCatching { c.startActivity(Intent(Settings.Panel.ACTION_WIFI).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
                delay(1_500)
                repeat(2) { // the tile; then, where the tile opens a small window, the switch in it
                    val els = JSONObject(hands.screenElements(120)).optJSONArray("els") ?: return@repeat
                    val all = (0 until els.length()).map { els.getJSONObject(it) }
                    val i = OfflineLogic.wifiTile(all.map { if (it.optBoolean("c")) it.optString("t") else "" })
                    seen = all.take(25).joinToString(" · ") { it.optString("t").take(24) }
                    if (i < 0) return@repeat
                    hands.gesture("tap", all[i].getDouble("x").toFloat(), all[i].getDouble("y").toFloat(), 0f, 0f, 60)
                    repeat(6) { delay(500); if (wifiOn(c)) return "pressed “${all[i].optString("t")}”; Wi-Fi is on again." }
                }
            }
            return "couldn't switch Wi-Fi on. The screen showed: $seen"
        } finally {
            hands.globalAction("back")
            delay(500)
            Rescuer.release()
            if (wasOff) hands.globalAction("lock")
        }
    }
}
