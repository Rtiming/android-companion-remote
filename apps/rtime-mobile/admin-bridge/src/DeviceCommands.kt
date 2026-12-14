// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import rtime.mobile.module.device_commands.DevicePolicy
import site.rtime.mobile.platform.CompanionContract

object DeviceCommands {
    fun localAllowed(context: Context, allowScreenOff: Boolean = false) {
        check(AdminBackend.enabled(context) && AdminBackend.ready()) { "admin_permission_required" }
        if (!allowScreenOff) {
            check(context.getSystemService(PowerManager::class.java).isInteractive && !context.getSystemService(KeyguardManager::class.java).isDeviceLocked) { "device_locked" }
        }
    }
    fun execute(context: Context, command: JSONObject, permitted: () -> Unit): JSONObject {
        val capability = command.getString("capability")
        val fields = command.getJSONObject("args")
        val args = fields.keys().asSequence().associateWith { val value=fields.get(it); require(value is String) { "invalid_arguments" }; value }
        DevicePolicy.arguments(capability, args); permitted()
        if (capability == "device.app_info") return ApplicationDiagnostics.appInfo(context, args.getValue("package"))
        if (capability == "device.auth_status") return ApplicationDiagnostics.authStatus(context)
        if (capability == "photos.status") return PhotoSyncManager.status(context)
        if (capability == "photos.cancel") return PhotoSyncManager.cancel(context)
        if (capability == "photos.configure") return PhotoSyncManager.configure(context, args)
        if (capability == "photos.sync") return PhotoSyncManager.startSync(context, args)
        if (capability == "device.diagnostics") {
            val power = context.getSystemService(PowerManager::class.java)
            val memory = ActivityManager.MemoryInfo(); context.getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
            val own = JSONArray()
            for (pkg in listOf(CompanionContract.RECORDING, CompanionContract.REMOTE)) {
                val row = JSONObject().put("package", pkg)
                runCatching { context.packageManager.getPackageInfo(pkg, 0) }.onSuccess { row.put("version", it.versionName).put("code", it.longVersionCode).put("battery_exempt", power.isIgnoringBatteryOptimizations(pkg)) }
                    .onFailure { row.put("installed", false) }
                own.put(row)
            }
            return JSONObject().put("android", Build.VERSION.RELEASE).put("sdk", Build.VERSION.SDK_INT).put("model", Build.MODEL)
                .put("boot_count", Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1))
                .put("screen_on", power.isInteractive).put("device_idle", power.isDeviceIdleMode).put("power_save", power.isPowerSaveMode)
                .put("storage_free", StatFs(context.filesDir.absolutePath).availableBytes).put("memory_available", memory.availMem)
                .put("admin_ready", AdminBackend.ready()).put("admin_enabled", AdminBackend.enabled(context)).put("apps", own)
                .put("accessibility", AccessibilityDiagnostics.capture())
                .put("remote", ControlSessionService.diagnostics(context))
                .put("commands", JSONArray(DevicePolicy.capabilities.toList()))
        }
        if (capability in setOf("recording.queue", "recording.pause", "recording.retry", "recording.check")) {
            return CompanionContract.call(context, CompanionContract.recordingUri, capability, command)
        }
        localAllowed(context, allowScreenOff = capability in DevicePolicy.screenOffCapabilities)
        if (capability == "recording.upload") {
            // The recording app copies from a read-only PFD, then owns its normal durable queue.
            val uri = CompanionContract.filesUri.buildUpon().appendPath("read").appendQueryParameter("root", args.getValue("root"))
                .appendQueryParameter("path", args.getValue("path")).appendQueryParameter("version", args.getValue("version")).build()
            command.put("uri", uri.toString())
            return CompanionContract.call(context, CompanionContract.recordingUri, capability, command)
        }
        return AdminBackend.execute(context, command, permitted).also { permitted() }
    }
}
