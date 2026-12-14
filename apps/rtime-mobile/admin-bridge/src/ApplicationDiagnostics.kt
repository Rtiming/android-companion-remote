// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import rtime.mobile.module.device_commands.AppDiagnostics

/** Public APIs only. Missing visibility is unknown, not evidence of uninstallation. */
object ApplicationDiagnostics {
    private val servicePermissions = setOf("android.permission.BIND_AUTOFILL_SERVICE", "android.permission.BIND_CREDENTIAL_PROVIDER_SERVICE")
    fun appInfo(context: Context, target: String): JSONObject {
        val result = JSONObject().put("package", target).put("observed_at_ms", System.currentTimeMillis())
            .put("source", "package_manager").put("crash_access", if (AdminBackend.ready() && AdminBackend.enabled(context)) "available" else "admin_permission_required")
        try {
            val manager = context.packageManager
            val info = manager.getPackageInfo(target, PackageManager.GET_SERVICES or PackageManager.MATCH_DISABLED_COMPONENTS)
            val app = checkNotNull(info.applicationInfo)
            result.put("lookup", "available").put("version", info.versionName).put("code", info.longVersionCode)
                .put("first_install_ms", info.firstInstallTime).put("last_update_ms", info.lastUpdateTime)
                .put("enabled", app.enabled).put("enabled_setting", manager.getApplicationEnabledSetting(target))
                .put("stopped", app.flags and ApplicationInfo.FLAG_STOPPED != 0).put("suspended", app.flags and ApplicationInfo.FLAG_SUSPENDED != 0)
                .put("system", app.flags and ApplicationInfo.FLAG_SYSTEM != 0)
            val services = JSONArray()
            for (service in (info.services ?: emptyArray()).filter { it.permission in servicePermissions }.take(32)) {
                services.put(JSONObject().put("component", "$target/${service.name}").put("enabled", service.enabled)
                    .put("exported", service.exported).put("permission", service.permission)
                    .put("enabled_setting", manager.getComponentEnabledSetting(android.content.ComponentName(target, service.name))))
            }
            result.put("auth_services", services)
            try { result.put("installer", manager.getInstallSourceInfo(target).installingPackageName ?: JSONObject.NULL) }
            catch (_: SecurityException) { result.put("installer_status", "permission_required") }
        } catch (_: PackageManager.NameNotFoundException) { result.put("lookup", "not_visible_or_missing") }
        catch (_: SecurityException) { result.put("lookup", "permission_required") }
        return result
    }
    fun authStatus(context: Context): JSONObject {
        val settings = JSONObject()
        for (key in listOf("autofill_service", "credential_service", "credential_service_primary")) {
            val row = JSONObject()
            try {
                val raw = Settings.Secure.getString(context.contentResolver, key)
                val values = raw?.let { AppDiagnostics.components(it) }
                row.put("status", when { raw == null -> "unset_or_unavailable"; values == null -> "unrecognized"; values.isEmpty() -> "empty"; else -> "available" })
                if (values != null) row.put("components", JSONArray(values))
            } catch (_: SecurityException) { row.put("status", "permission_required") }
            catch (_: Exception) { row.put("status", "unavailable") }
            settings.put(key, row)
        }
        return JSONObject().put("observed_at_ms", System.currentTimeMillis()).put("source", "settings_secure_read_only")
            .put("settings", settings).put("credential_contents_read", false)
    }
    fun crashes(context: Context, target: String, run: (List<String>) -> JSONObject): JSONObject {
        val info = try { context.packageManager.getApplicationInfo(target, 0) }
        catch (_: PackageManager.NameNotFoundException) { return JSONObject().put("package", target).put("status", "not_visible_or_missing") }
        val before = run(listOf("/system/bin/pidof", target)).optString("stdout").trim().split(Regex("\\s+")).filter { it.matches(Regex("[0-9]{1,8}")) }.toSet()
        val captured = run(listOf("/system/bin/logcat", "-d", "-b", "main", "-b", "crash", "-t", "600", "-v", "epoch", "--uid=${info.uid}", "*:E"))
        val after = run(listOf("/system/bin/pidof", target)).optString("stdout").trim().split(Regex("\\s+")).filter { it.matches(Regex("[0-9]{1,8}")) }.toSet()
        val now = System.currentTimeMillis()
        // Shared system UIDs need an explicit Process identity; current pid alone is insufficient.
        val shared = context.packageManager.getPackagesForUid(info.uid)?.size != 1
        val events = AppDiagnostics.crashes(captured.optString("stdout"), target, if (shared) emptySet() else before.intersect(after), now)
        val rows = JSONArray()
        for (event in events) rows.put(JSONObject().put("at_ms", event.atMs).put("exception", event.exception).put("frames", JSONArray(event.frames)))
        val available = captured.optInt("exit_code", -1) == 0 && !captured.optBoolean("timed_out") && !captured.optBoolean("output_limited")
        return JSONObject().put("package", target).put("status", if (available) "captured" else "incomplete")
            .put("observed_at_ms", now).put("since_ms", now-AppDiagnostics.WINDOW_MS).put("events", rows)
            .put("source", "uid_filtered_logcat").put("no_match_is_healthy", false).put("raw_messages_included", false)
            .put("timed_out", captured.optBoolean("timed_out")).put("output_limited", captured.optBoolean("output_limited"))
            .put("exit_code", captured.opt("exit_code") ?: JSONObject.NULL)
    }
}
