// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import java.util.UUID
import org.json.JSONObject

/** System metadata only. No foreground package, UI, address, identifier or content. */
class ControlHealth(
    private val context: Context,
    private val acquireScreenWake: () -> PowerManager.WakeLock?,
    private val releaseScreenWake: (PowerManager.WakeLock) -> Unit,
) {
    val instance = UUID.randomUUID().toString().replace("-", "")
    var sessions = 0
    var failures = 0; private set
    var lastError = "none"; private set
    var lastNetworkException = "none"; private set
    private var nextAt = 0L
    private var wakeAck: JSONObject? = null
    fun send(wire: ControlTransport, settings: RemoteSettings, force: Boolean = false, closing: Boolean = false,
             deadline: Long? = null): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (!force && now < nextAt) return false
        val consent = settings.consent
        val reply = wire.request("/v1/device/health", JSONObject().put("instance", instance)
            .put("consent", consent).put("health", snapshot(settings)), closing, deadline)
        if (!closing) handleWake(reply, settings, consent, now, deadline)
        nextAt = now + 60_000
        return !closing && reply.optBoolean("unlock_pending")
    }
    private fun handleWake(reply: JSONObject, settings: RemoteSettings, consent: String, started: Long, deadline: Long?) {
        reply.optJSONObject("screen_wake")?.let { offer ->
            val id = offer.getString("id")
            val epoch = offer.getString("epoch")
            require(id.matches(Regex("[a-f0-9]{32}")) && epoch.matches(Regex("[a-f0-9]{32}")))
            if (wakeAck?.optString("id") == id && wakeAck?.optString("epoch") == epoch) return@let
            val remaining = offer.getInt("remaining_seconds")
            val state = when {
                remaining !in 1..1800 || SystemClock.elapsedRealtime() - started >= remaining * 1000L -> "expired"
                !settings.enabled || !settings.notificationsReady() || !settings.allowScreenWake || settings.consent != consent -> "disabled"
                else -> try { screenWake(deadline) } catch (_: SecurityException) { "failed" }
            }
            wakeAck = JSONObject().put("id", id).put("epoch", epoch).put("consent", consent)
                .put("instance", instance).put("status", state)
        }
        val ack = wakeAck ?: return
        // 亮屏会打断原有传输；丢失回执时仅重报状态。
        try {
            ControlTransport(BridgeConnection(context)).request("/v1/device/wake-result", ack, deadline = deadline)
            wakeAck = null
        } catch (failure: RemoteFailure) {
            if (failure.code in setOf(403, 404, 409, 410)) wakeAck = null else throw failure
        }
    }

    private fun screenWake(probeDeadline: Long?): String {
        val power = context.getSystemService(PowerManager::class.java)
        var acquired = false
        if (!power.isInteractive) {
            val deadline = minOf(SystemClock.elapsedRealtime() + 2200L, probeDeadline ?: Long.MAX_VALUE)
            if (SystemClock.elapsedRealtime() >= deadline) return "failed"
            val light = acquireScreenWake() ?: return "failed"
            acquired = true
            var confirmed = false
            try {
                while (!power.isInteractive) {
                    val remaining = deadline - SystemClock.elapsedRealtime()
                    if (remaining <= 0) break
                    SystemClock.sleep(minOf(100L, remaining))
                }
                confirmed = power.isInteractive
            } finally {
                if (!confirmed) releaseScreenWake(light)
            }
        }
        if (!power.isInteractive) return "failed"
        val locked = context.getSystemService(KeyguardManager::class.java).isKeyguardLocked
        if (!acquired && locked) acquireScreenWake()
        return if (locked) "awake_locked" else "awake"
    }

    fun failed(kind: String, error: Exception? = null) {
        lastError = kind
        if (kind == "network") {
            failures++
            lastNetworkException = error?.javaClass?.simpleName
                ?.takeIf { it.matches(Regex("[A-Za-z0-9_]{1,64}")) } ?: "none"
        }
    }
    private fun snapshot(settings: RemoteSettings): JSONObject {
        val power = context.getSystemService(PowerManager::class.java)
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val network = connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val kind = when {
            network == null -> "none"
            network.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            network.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            network.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
        return JSONObject().put("enabled", settings.enabled).put("interactive", power.isInteractive)
            .put("locked", context.getSystemService(KeyguardManager::class.java).isKeyguardLocked)
            .put("accessibility_enabled", settings.accessibilityEnabled())
            .put("accessibility_connected", ControlAccessibility.instance != null)
            .put("notifications", settings.notificationsReady()).put("admin_enabled", AdminBackend.enabled(context))
            .put("admin_ready", AdminBackend.ready()).put("battery_exempt", power.isIgnoringBatteryOptimizations(context.packageName))
            .put("battery", if (level >= 0 && scale > 0) (level*100/scale).coerceIn(0, 100) else -1)
            .put("charging", (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0)
            .put("network", kind).put("validated", network?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ?: false)
            .put("metered", connectivity.isActiveNetworkMetered)
            .put("boot", Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1))
            .put("uptime_seconds", SystemClock.elapsedRealtime()/1000)
            .put("version_code", context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode)
            .put("sessions", sessions).put("network_failures", failures).put("last_error", lastError)
    }
}
