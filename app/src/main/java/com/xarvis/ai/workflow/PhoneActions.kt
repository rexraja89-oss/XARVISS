package com.xarvis.ai.workflow

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.AlarmClock
import android.provider.Settings
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import com.xarvis.ai.tools.ContactsDirectory
import com.xarvis.ai.tools.PermissionGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Things Gemma can do on the phone: calls, WhatsApp and SMS, flashlight, alarms and timers,
 * Bluetooth and Wi-Fi. Calls open the dialer and messages open ready to send, so the user
 * always makes the final tap.
 */
class PhoneActions(context: Context) {

    private val appContext = context.applicationContext
    private val contacts = ContactsDirectory(appContext)

    /**
     * A rehearsal, for XARVIS's check of itself (agent/ExamRunner): alarms, timers and calls to [person] go as far as the
     * order to Android, which is handed to [caught] instead. Nothing rings and nobody is called. Null: the real thing.
     */
    class Rehearsal(val person: String, val number: String, val caught: (Intent) -> Unit)

    @Volatile var rehearsal: Rehearsal? = null

    /** [start], or in a rehearsal only what would have been started. */
    private fun startOrRehearse(intent: Intent, successMessage: String): StepResult {
        val r = rehearsal ?: return start(intent, successMessage)
        r.caught(intent)
        return StepResult(true, successMessage)
    }

    // ---- Calls and messages ----

    /**
     * [direct]: Rex typed "call ..." himself, so the call is placed (asking for the call permission
     * once). Otherwise the dialer opens with the number ready and he taps the call button, so a
     * misunderstanding by Gemma can never phone someone.
     */
    suspend fun call(target: String, direct: Boolean): StepResult {
        rehearsal?.let { r ->
            if (!target.trim().equals(r.person, ignoreCase = true)) return StepResult(false, "I'm checking myself just now, so I call nobody.")
            return startOrRehearse(Intent(if (direct) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.fromParts("tel", r.number, null)), "Calling ${r.person}.")
        }
        val who = resolve(target).let { it as? Resolved.Found ?: return (it as Resolved.Problem).result }
        if (direct) {
            if (!PermissionGate.has(appContext, CALL)) PermissionGate.request(CALL)
            if (PermissionGate.has(appContext, CALL)) {
                val asked = start(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", who.number, null)), "Calling ${who.display}.")
                if (!asked.success || inCall()) return asked
                return StepResult(true, "I asked the phone to call ${who.display}, but I can't see a call running. Look at the screen.", unseen = true)
            }
        }
        return start(
            Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", who.number, null)),
            "Opened the dialer for ${who.display}. Tap the green call button to call.",
        )
    }

    /**
     * Dials a literal number (e.g. an emergency service) directly, and tries to put it on handsfree.
     * Used for emergencies, so it places the call without an "Ask me" card. Bluetooth headsets are
     * routed to automatically by the system; the speaker is best-effort (Rex may need one tap).
     */
    suspend fun callNumber(number: String, label: String, handsfree: Boolean): StepResult {
        val digits = number.filter { it.isDigit() || it == '+' }
        if (digits.isBlank()) return StepResult(false, "I don't have a number to call for $label.")
        if (!PermissionGate.has(appContext, CALL)) PermissionGate.request(CALL)
        val canCall = PermissionGate.has(appContext, CALL)
        val intent = Intent(if (canCall) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.fromParts("tel", digits, null))
        val started = start(intent, "")
        if (!started.success) return started
        val where = if (handsfree) {
            kotlinx.coroutines.delay(1200) // let the call begin before routing audio
            runCatching { CallAudio.routeHandsfree(appContext) }.getOrDefault("")
        } else ""
        return StepResult(true, buildString {
            append(if (canCall) "Calling $label now ($digits)." else "I've opened the dialer for $label ($digits) — tap the call button.")
            when {
                where.isNotEmpty() -> append(" You're on $where.")
                handsfree -> append(" Put it on speaker or your earpiece if it doesn't switch on its own.")
            }
        })
    }

    /** Whether a call is running, within a few seconds of placing it (the sound system knows, without a permission). */
    private suspend fun inCall(): Boolean {
        val audio = appContext.getSystemService(AudioManager::class.java) ?: return false
        repeat(20) {
            if (audio.mode == AudioManager.MODE_IN_CALL) return true
            delay(300)
        }
        return false
    }

    suspend fun whatsApp(target: String, text: String?): StepResult {
        val who = resolve(target).let { it as? Resolved.Found ?: return (it as Resolved.Problem).result }
        val phone = international(who.number).filter { it.isDigit() }
        val uri = Uri.parse("https://api.whatsapp.com/send?phone=$phone" + (text?.let { "&text=" + Uri.encode(it) } ?: ""))
        val done = if (text == null) "Opened WhatsApp with ${who.display}."
        else "Opened WhatsApp with your message to ${who.display}. Tap Send to send it."
        for (pkg in WHATSAPP_PACKAGES) {
            try {
                appContext.startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return StepResult(true, done)
            } catch (e: ActivityNotFoundException) {
                // not this WhatsApp; try the next one
            }
        }
        return StepResult(false, "WhatsApp isn't installed on this phone.")
    }

    suspend fun sms(target: String, text: String): StepResult {
        val who = resolve(target).let { it as? Resolved.Found ?: return (it as Resolved.Problem).result }
        return start(
            Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", who.number, null)).putExtra("sms_body", text),
            "Opened a text message to ${who.display}. Tap Send to send it.",
        )
    }

    private sealed interface Resolved {
        class Found(val number: String, val display: String) : Resolved
        class Problem(val result: StepResult) : Resolved
    }

    /** A typed number, or the best-matching contact's number. */
    private suspend fun resolve(target: String): Resolved {
        val t = target.trim()
        if (PHONE_NUMBER.matches(t)) return Resolved.Found(t.filter { it.isDigit() || it == '+' }, t)
        if (!PermissionGate.has(appContext, READ_CONTACTS)) PermissionGate.request(READ_CONTACTS)
        if (!PermissionGate.has(appContext, READ_CONTACTS)) {
            return problem("I need permission to read your contacts to find $t. Allow it when I ask, or say the number instead.")
        }
        val words = ContactsDirectory.nameWords(t)
        val matches = withContext(Dispatchers.IO) { contacts.search(words) }
        if (matches.isEmpty()) return problem("I couldn't find \"$t\" in your contacts.")
        val exact = matches.filter { it.name.equals(t, ignoreCase = true) }
        val top = exact.ifEmpty { matches.filter { it.score == matches.first().score } }
        if (top.size > 1) {
            return problem(
                "I found more than one \"$t\": " + top.take(4).joinToString { it.name } + ". Say the full name."
            )
        }
        val person = top.first()
        val number = person.bestNumber ?: return problem("${person.name} has no phone number saved.")
        return Resolved.Found(number.value, person.name)
    }

    private fun problem(message: String) = Resolved.Problem(StepResult(false, message))

    /** WhatsApp wants the number with its country code; add this phone's when the contact has none. */
    private fun international(number: String): String {
        if (number.trim().startsWith("+")) return number
        val tm = appContext.getSystemService(TelephonyManager::class.java)
        val country = listOfNotNull(tm?.simCountryIso, tm?.networkCountryIso, Locale.getDefault().country)
            .firstOrNull { it.isNotBlank() }?.uppercase(Locale.US) ?: return number
        return PhoneNumberUtils.formatNumberToE164(number, country) ?: number
    }

    // ---- Flashlight ----

    suspend fun flashlight(on: Boolean): StepResult {
        val cameras = appContext.getSystemService(CameraManager::class.java)
            ?: return StepResult(false, "This phone has no flashlight.")
        val id = runCatching {
            cameras.cameraIdList.firstOrNull {
                cameras.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull() ?: return StepResult(false, "This phone has no flashlight.")
        return try {
            cameras.setTorchMode(id, on)
            when (torch(cameras, id, on)) {
                true -> StepResult(true, if (on) "Flashlight on." else "Flashlight off.")
                false -> StepResult(false, "I tried, but the flashlight is still ${if (on) "off" else "on"}.")
                null -> StepResult(true, "I switched the flashlight ${if (on) "on" else "off"}, but Android didn't confirm it.", unseen = true)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            StepResult(false, "I couldn't switch the flashlight ${if (on) "on" else "off"}: the camera is busy.")
        }
    }

    /** Whether Android says the light [id] is as wanted ([on]) within 1.5 s; null when it says nothing. */
    private suspend fun torch(cameras: CameraManager, id: String, on: Boolean): Boolean? {
        val state = MutableStateFlow<Boolean?>(null)
        val callback = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) { if (cameraId == id) state.value = enabled }
        }
        cameras.registerTorchCallback(callback, Handler(Looper.getMainLooper()))
        return try {
            withTimeoutOrNull(1_500) { state.first { it == on } }
            state.value?.let { it == on }
        } finally {
            cameras.unregisterTorchCallback(callback)
        }
    }

    // ---- Alarms and timers ----

    suspend fun alarm(hour: Int, minute: Int, label: String?): StepResult {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        label?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        val shown = String.format(Locale.US, "%d:%02d %s", (hour + 11) % 12 + 1, minute, if (hour < 12) "AM" else "PM")
        val wanted = Landing.nextAt(hour, minute, System.currentTimeMillis())
        val asked = startOrRehearse(intent, "Alarm set for $shown" + (label?.let { " ($it)" } ?: "") + ".")
        if (!asked.success || rehearsal != null) return asked
        val alarms = appContext.getSystemService(AlarmManager::class.java)
        var seen = Landing.Arrival.UNSEEN
        for (i in 1..10) { // the Clock app takes a moment
            delay(300)
            seen = Landing.alarm(wanted, alarms?.nextAlarmClock?.triggerTime)
            if (seen == Landing.Arrival.THERE) return asked
        }
        return if (seen == Landing.Arrival.ELSEWHERE) StepResult(false, "I asked the Clock app for an alarm at $shown, but it isn't set. Please set it yourself.")
        else StepResult(true, "I asked the Clock app for an alarm at $shown. Another alarm rings before it, so I can't see this one: have a look in the Clock app.", unseen = true)
    }

    fun timer(seconds: Int): StepResult {
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        return startOrRehearse(intent, "I asked the Clock app for a timer of ${duration(seconds)}. I can't see it from here: have a look if it matters.").copy(unseen = true)
    }

    private fun duration(seconds: Int): String {
        val h = seconds / 3600
        val m = seconds % 3600 / 60
        val s = seconds % 60
        return listOfNotNull(
            h.takeIf { it > 0 }?.let { "$it hour" + if (it > 1) "s" else "" },
            m.takeIf { it > 0 }?.let { "$it minute" + if (it > 1) "s" else "" },
            s.takeIf { it > 0 }?.let { "$it second" + if (it > 1) "s" else "" },
        ).joinToString(" ")
    }

    // ---- Bluetooth and Wi-Fi ----

    @SuppressLint("MissingPermission") // checked before use
    suspend fun bluetooth(on: Boolean): StepResult {
        val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter
            ?: return StepResult(false, "This phone has no Bluetooth.")
        if (adapter.isEnabled == on) return StepResult(true, "Bluetooth is already ${if (on) "on" else "off"}.")
        if (on) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (!PermissionGate.has(appContext, BT_CONNECT)) PermissionGate.request(BT_CONNECT)
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || PermissionGate.has(appContext, BT_CONNECT)) {
                // Android shows its own "turn on Bluetooth?" prompt.
                val asked = start(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), "Tap Allow to turn Bluetooth on.")
                if (asked.success) return asked
            }
        }
        // Android doesn't let apps turn Bluetooth off (or on without the permission); open the switch instead.
        return start(Intent(Settings.ACTION_BLUETOOTH_SETTINGS), "Android doesn't let apps do that directly, so I opened Bluetooth settings. Use the switch at the top.")
    }

    fun wifi(on: Boolean): StepResult {
        val enabled = runCatching { appContext.getSystemService(WifiManager::class.java)?.isWifiEnabled }.getOrNull()
        if (enabled == on) return StepResult(true, "Wi-Fi is already ${if (on) "on" else "off"}.")
        // Apps can't switch Wi-Fi since Android 10; the quick panel is one tap away.
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Intent(Settings.Panel.ACTION_WIFI)
        else Intent(Settings.ACTION_WIFI_SETTINGS)
        return start(intent, "Android doesn't let apps switch Wi-Fi, so I opened the Wi-Fi switch for you.")
    }

    private fun start(intent: Intent, successMessage: String): StepResult = try {
        appContext.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        StepResult(true, successMessage)
    } catch (e: ActivityNotFoundException) {
        StepResult(false, "Nothing on this phone can do that.")
    } catch (e: SecurityException) {
        StepResult(false, "Android didn't allow that: ${e.message}")
    }

    companion object {
        private const val CALL = Manifest.permission.CALL_PHONE
        private const val READ_CONTACTS = Manifest.permission.READ_CONTACTS
        private const val BT_CONNECT = Manifest.permission.BLUETOOTH_CONNECT
        val WHATSAPP_PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")
        private val PHONE_NUMBER = Regex("""^\+?[\d\s\-()]{5,}$""")
    }
}
