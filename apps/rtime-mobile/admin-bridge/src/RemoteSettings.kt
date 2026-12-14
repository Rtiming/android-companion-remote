// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import java.util.UUID

/** Owner intent outlives transport leases; system permission alone never enables it. */
class RemoteSettings(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("remote-availability", Context.MODE_PRIVATE)
    val enabled get() = prefs.getBoolean("enabled", false)
    var allowScreenWake: Boolean
        get() = prefs.getBoolean("allow_screen_wake", false)
        set(value) { check(prefs.edit().putBoolean("allow_screen_wake", value).commit()) }
    var allowRemoteUnlock: Boolean
        get() = prefs.getBoolean("allow_remote_unlock", allowScreenWake)
        set(value) { check(prefs.edit().putBoolean("allow_remote_unlock", value).commit()) }
    fun unlockAllowed() = enabled && notificationsReady() && allowScreenWake && allowRemoteUnlock
    val consent get() = prefs.getString("consent", "").orEmpty()
    val allApps get() = prefs.getBoolean("all_apps", true)
    val packages: Set<String> get() = prefs.getStringSet("packages", setOf(app.packageName))!!.toSet()
    fun enable() {
        check(prefs.edit().putString("consent", UUID.randomUUID().toString().replace("-", ""))
            .putBoolean("enabled", true).commit())
    }
    fun disable() { check(prefs.edit().putBoolean("enabled", false).commit()) }
    fun scope(all: Boolean, selected: Set<String> = packages) {
        require(selected.isNotEmpty() && selected.size <= 128)
        check(prefs.edit().putBoolean("all_apps", all).putStringSet("packages", selected).commit())
        if (enabled) { enable(); ControlSessionService.refresh(app) }
    }
    fun notificationsReady() = Build.VERSION.SDK_INT < 33 ||
        app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    fun accessibilityEnabled(): Boolean {
        // The manager list can omit a crashed/unbound service whose owner grant remains on.
        // Read only the public setting; never change grants or restart a disabled service.
        val selected = try { Settings.Secure.getString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) }
            catch (_: SecurityException) { null }
        if (selected != null) return selected.split(':').any {
            ComponentName.unflattenFromString(it) == ComponentName(app, ControlAccessibility::class.java)
        }
        return app.getSystemService(AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .any { it.resolveInfo.serviceInfo.packageName == app.packageName }
    }
}

class RestoreRemoteReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED))
            ControlSessionService.resume(context)
    }
}
