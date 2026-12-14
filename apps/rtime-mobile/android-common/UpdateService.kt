// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.update

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.StatFs
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import rtime.mobile.module.app_update.UpdatePolicy

/** A bounded, visible download task. It never restarts or retries itself. */
class UpdateService : Service() {
    companion object {
        @Volatile var active = false; private set
        const val CHANNEL = "software-updates"
        const val DOWNLOAD_NOTIFICATION = 840
        const val RESULT_NOTIFICATION = 841
    }
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var cancelled = false
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (active) return START_NOT_STICKY
        val store = UpdateStore(this); val record = store.record()
        if (record == null || record.optString("id") != intent?.getStringExtra("id") || record.optString("state") != "ready") { stopSelf(); return START_NOT_STICKY }
        active = true
        val id = record.getString("id")
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "软件更新", NotificationManager.IMPORTANCE_LOW))
        startForeground(DOWNLOAD_NOTIFICATION, notification("正在下载并校验更新"))
        worker.execute {
            var committed = false
            val file = File(cacheDir, "update-$id.apk")
            try {
                check(System.currentTimeMillis() - record.getLong("approved_at") in 0..1_800_000L) { "update_approval_expired" }
                val selected = candidate(record)
                check(StatFs(cacheDir.absolutePath).availableBytes > selected.bytes * 3 + 10_000_000) { "update_storage_low" }
                store.change(id, "downloading")
                val digest = MessageDigest.getInstance("SHA-256"); var size = 0L; val started = System.nanoTime()
                val wire = UpdateSource.connection(selected.url)
                try {
                    check(wire.responseCode == 200) { "update_download_failed" }
                    check(wire.contentLengthLong == selected.bytes) { "apk_size_mismatch" }
                    wire.inputStream.use { input -> FileOutputStream(file).use { output ->
                        val chunk = ByteArray(32_768)
                        while (true) {
                            check(!cancelled && (System.nanoTime() - started) < 180_000_000_000L) { "update_download_interrupted" }
                            val count = input.read(chunk); if (count < 0) break
                            size += count; check(size <= selected.bytes && size <= UpdatePolicy.MAX_APK) { "apk_size_mismatch" }
                            digest.update(chunk, 0, count); output.write(chunk, 0, count)
                        }
                        output.fd.sync()
                    } }
                } finally { wire.disconnect() }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                UpdateInstaller.verify(this, selected, file, size, hash)
                check(!cancelled) { "update_cancelled" }
                UpdateInstaller.commit(this, record, file) { committed = true }
            } catch (error: Exception) {
                // Once commit was attempted the installer owns the result, not this worker.
                if (!committed) store.change(id, "failed", error.message?.takeIf { it.matches(Regex("[a-z0-9_]{1,100}")) } ?: "update_failed")
                else store.change(id, "unknown", "install_result_pending")
            } finally {
                file.delete(); active = false
                stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            }
        }
        return START_NOT_STICKY
    }
    private fun notification(message: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, UpdateActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Rtime 软件更新").setContentText(message).setContentIntent(open)
            .setOnlyAlertOnce(true).setOngoing(true).build()
    }
    override fun onTimeout(startId: Int, fgsType: Int) { cancelled = true; stopForeground(STOP_FOREGROUND_REMOVE); stopSelf() }
    override fun onDestroy() { cancelled = true; worker.shutdown(); super.onDestroy() }
}
