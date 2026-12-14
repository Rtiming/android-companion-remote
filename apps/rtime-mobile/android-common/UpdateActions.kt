// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.update

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject

/** UI and command entry resume the same durable task; installer uncertainty never creates a new one. */
object UpdateActions {
    /** 只由前台明确点击调用；后台命令不能自行换模式或重放未知安装。 */
    fun useSystemInstaller(context: Context, target: String, id: String): JSONObject {
        val store = UpdateStore(context); store.reconcile()
        val record = checkNotNull(store.record()) { "update_task_missing" }
        check(record.getString("id") == id && record.getString("package") == target) { "update_task_changed" }
        check(record.optString("mode") == "silent" && record.getString("state") in setOf("permission_required", "ready") && !UpdateService.active) { "update_in_flight_use_status" }
        val hash = record.getString("sha256")
        cancel(context, target, id)
        val next = store.begin(target, hash, java.util.UUID.randomUUID().toString().replace("-", ""), "interactive")
        return resume(context, target, next.getString("id"))
    }
    fun resume(context: Context, target: String, id: String): JSONObject {
        val store = UpdateStore(context); store.reconcile()
        val record = checkNotNull(store.record()) { "update_task_missing" }
        check(record.getString("id") == id && record.getString("package") == target) { "update_task_changed" }
        val state = record.getString("state")
        if (state == "waiting_user") {
            check(record.optString("mode") != "silent") { "silent_update_cannot_open_ui" }
            val intent = Intent(context, UpdateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pending = PendingIntent.getActivity(context, record.getInt("session"), intent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
            checkNotNull(pending) { "installer_confirmation_unavailable" }.send()
        } else if (state in setOf("permission_required", "ready")) {
            val notifications = Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            val silent = record.optString("mode") == "silent"
            val allowed = if (silent) SilentUpdate.ready(context) else context.packageManager.canRequestPackageInstalls()
            if (notifications && allowed) {
                store.change(id, "ready")
                try { context.startForegroundService(Intent(context, UpdateService::class.java).putExtra("id", id)) }
                catch (_: Exception) { store.change(id, "permission_required", "foreground_required") }
            } else store.change(id, "permission_required", if (!notifications) "notification_permission_required" else if (silent) "silent_update_permission_required" else "install_permission_required")
        }
        return store.status(target)
    }
    fun cancel(context: Context, target: String, id: String): JSONObject {
        val store=UpdateStore(context); store.reconcile(); val record=checkNotNull(store.record()) { "update_task_missing" }
        check(record.getString("id") == id && record.getString("package") == target) { "update_task_changed" }
        check(record.getString("state") in setOf("permission_required", "ready", "waiting_user", "cancelled")) { "update_in_flight_use_status" }
        if (record.getString("state") != "cancelled") {
            check(!UpdateService.active) { "update_in_flight_use_status" }
            val session = record.optInt("session", -1)
            if (session >= 0) context.packageManager.packageInstaller.abandonSession(session)
            context.getSystemService(NotificationManager::class.java).cancel(UpdateService.RESULT_NOTIFICATION)
            store.change(id, "cancelled")
        }
        return store.status(target)
    }
}
