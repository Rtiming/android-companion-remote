// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.update

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import rtime.mobile.module.app_update.UpdateCandidate
import rtime.mobile.module.app_update.UpdatePolicy
import java.io.File
import java.security.MessageDigest

object UpdateInstaller {
    fun parameters(target: String, bytes: Long): PackageInstaller.SessionParams {
        require(target in UpdatePolicy.packages && bytes in 1..UpdatePolicy.MAX_APK) { "invalid_update_artifact" }
        return PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(target); setSize(bytes)
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
        }
    }
    private fun signers(info: PackageInfo): Set<String> {
        val values = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return values.orEmpty().map { signature -> MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) } }.toSet()
    }
    fun verify(context: Context, selected: UpdateCandidate, file: File, bytes: Long, hash: String) {
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val archive = checkNotNull(context.packageManager.getPackageArchiveInfo(file.absolutePath, flags)) { "invalid_apk" }
        val owner = signers(context.packageManager.getPackageInfo(context.packageName, flags))
        val store = UpdateStore(context)
        UpdatePolicy.verify(selected, archive.packageName, if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode else archive.versionCode.toLong(),
            archive.versionName.orEmpty(), bytes, hash, owner.isNotEmpty() && signers(archive) == owner && store.trustedInstalled(selected.packageName), store.installed(selected.packageName))
    }
    fun commit(context: Context, record: JSONObject, file: File, attempting: () -> Unit) {
        if (record.optString("mode") == "silent") { SilentUpdate.commit(context, record, file, attempting); return }
        check(context.packageManager.canRequestPackageInstalls()) { "install_permission_required" }
        val installer = context.packageManager.packageInstaller
        val params = parameters(record.getString("package"), file.length())
        val sessionId = installer.createSession(params); var attempted = false
        try {
            installer.openSession(sessionId).use { session ->
                session.openWrite("base.apk", 0, file.length()).use { output -> file.inputStream().use { it.copyTo(output) }; session.fsync(output) }
                val id = record.getString("id")
                val callback = Intent(context, UpdateResultReceiver::class.java).setAction(context.packageName + ".UPDATE_RESULT")
                    .setData(Uri.parse("rtime-update://result/$id"))
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val pending = PendingIntent.getBroadcast(context, sessionId, callback, flags)
                UpdateStore(context).change(id, "installing", session = sessionId)
                attempted = true; attempting()
                session.commit(pending.intentSender)
            }
        } finally { if (!attempted) installer.abandonSession(sessionId) }
    }
}

class UpdateResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val store = UpdateStore(context); val record = store.record() ?: return
        val id = record.getString("id")
        if (record.optString("state") !in UpdatePolicy.pending && record.optString("state") != "unknown") return
        if (intent.action != context.packageName + ".UPDATE_RESULT" || intent.data?.toString() != "rtime-update://result/$id" ||
            intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -2) != record.optInt("session", -1)) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(UpdateService.CHANNEL, "软件更新", NotificationManager.IMPORTANCE_DEFAULT))
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirmation = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            if (confirmation == null) { store.change(id, "unknown", "installer_confirmation_missing"); return }
            store.change(id, "waiting_user")
            val open = Intent(context, UpdateActivity::class.java).putExtra("confirmation", confirmation).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val pending = PendingIntent.getActivity(context, record.getInt("session"), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(UpdateService.RESULT_NOTIFICATION, Notification.Builder(context, UpdateService.CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle("更新已准备好")
                .setContentText("点击确认安装，原配置和数据会保留").setContentIntent(pending).setAutoCancel(true).build())
            // A stopped activity or ROM background restriction must leave the
            // durable notification usable, rather than crash the receiver.
            if (UpdateActivity.resumed) runCatching { context.startActivity(open) }
        } else {
            if (status == PackageInstaller.STATUS_SUCCESS) {
                store.reconcile()
                if (store.record()?.getString("state") != "installed") store.change(id, "unknown", "awaiting_installed_version")
            } else store.change(id, "failed", "installer_status_$status")
            manager.cancel(UpdateService.RESULT_NOTIFICATION)
        }
    }
}
