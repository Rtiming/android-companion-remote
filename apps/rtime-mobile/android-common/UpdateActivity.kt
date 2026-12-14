// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.update

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import site.rtime.mobile.platform.MobileDestination
import site.rtime.mobile.platform.MobileShell
import site.rtime.mobile.platform.MobileUi
import rtime.mobile.module.app_update.UpdatePolicy
import java.util.UUID
import java.util.concurrent.Executors

class UpdateActivity : Activity() {
    companion object { @Volatile var resumed = false; private set }
    private lateinit var shell: MobileShell
    private lateinit var store: UpdateStore
    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper())
    private var checking = false
    private var message = "通过自己的更新源获取安装包，保留已有配置和数据。"
    private val refresh = object : Runnable { override fun run() { render(); handler.postDelayed(this, 1000) } }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state); store = UpdateStore(this)
        shell = MobileShell(MobileUi(this), listOf(MobileDestination("updates", "软件更新", "软件更新")), state) { render() }
        render(); confirmInstaller(intent)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); confirmInstaller(intent) }
    private fun confirmInstaller(intent: Intent) {
        val confirmation = intent.getParcelableExtra<Intent>("confirmation") ?: return
        intent.removeExtra("confirmation")
        if (store.record()?.optString("state") == "waiting_user") startActivity(confirmation)
    }
    private fun notifications() = Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    private fun render() {
        store.reconcile()
        val statuses = UpdatePolicy.packages.map { store.status(it) }
        shell.render("$statuses|$checking|$message|${notifications()}") { parent ->
            val ui = shell.ui
            val intro = ui.card(parent, "更新自己的应用", message, true)
            ui.button(intro, if (checking) "正在检查…" else "检查更新", true, !checking) { checkUpdates() }
            for (status in statuses) {
                val target = status.getString("package"); val available = status.optJSONObject("candidate")
                val label = if (target == "site.rtime.mobile") "Rtime Mobile" else "Rtime 远控"
                val card = ui.card(parent, label)
                val installed = status.getLong("installed_code")
                val version = try { packageManager.getPackageInfo(target, 0).versionName.orEmpty() } catch (_: Exception) { "尚未安装" }
                ui.row(card, "当前版本", version)
                if (!status.getBoolean("trusted")) { ui.text(card, "现有应用签名不一致，不能覆盖安装。"); continue }
                if (available == null) ui.text(card, "检查后显示可用版本")
                else {
                    ui.row(card, "发布版本", available.getString("version"))
                    val busy = store.record()?.optString("state") in UpdatePolicy.pending || store.record()?.optString("state") == "unknown"
                    if (available.getLong("code") > installed) ui.button(card, if (installed == 0L) "下载并安装" else "下载并更新", true, !busy) {
                        try {
                            store.begin(target, available.getString("sha256"), UUID.randomUUID().toString().replace("-", ""), if (SilentUpdate.ready(this)) "silent" else "interactive")
                            resumeApproved(); render()
                        } catch (_: Exception) { message = "更新暂不可开始，请检查当前任务后重试。"; render() }
                    } else ui.text(card, "已是当前发布版本")
                }
                val attempt = status.optJSONObject("attempt") ?: continue
                val state = attempt.getString("state")
                ui.text(card, stateLabel(state), color = ui.ink)
                if (state == "permission_required") {
                    if (!notifications()) ui.button(card, "允许更新通知") { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 83) }
                    else if (attempt.optString("mode") == "silent" && !SilentUpdate.ready(this)) {
                        ui.text(card, "后台安装权限尚未就绪，可开启命令控制，或选择系统确认安装。")
                        ui.button(card, "改用系统安装") {
                            try { UpdateActions.useSystemInstaller(this, target, attempt.getString("id")) }
                            catch (_: Exception) { message = "任务状态已变化，请先查看结果。" }
                            render()
                        }
                    }
                    else if (attempt.optString("mode") != "silent" && !packageManager.canRequestPackageInstalls()) ui.button(card, "允许安装应用") {
                        startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                    } else ui.button(card, "继续更新") { resumeApproved() }
                }
                if (state == "waiting_user") ui.button(card, "继续系统安装") {
                    try { UpdateActions.resume(this, target, attempt.getString("id")) }
                    catch (_: Exception) { Toast.makeText(this, "系统确认暂不可用，请查看任务状态。", Toast.LENGTH_LONG).show() }
                }
                if (state in setOf("permission_required", "ready", "waiting_user")) ui.button(card, "取消本次更新") {
                    try { UpdateActions.cancel(this, target, attempt.getString("id")) }
                    catch (_: Exception) { Toast.makeText(this, "安装或下载正在处理，请稍后查看结果。", Toast.LENGTH_LONG).show() }
                    render()
                }
                if (state in setOf("failed", "interrupted", "unknown")) ui.text(card, when (attempt.optString("error")) {
                    "installer_status_3" -> "系统中止了安装，可查看系统提示后重新尝试。"
                    "apk_signer_mismatch", "installed_signer_mismatch" -> "签名校验未通过，安装已停止。"
                    "update_storage_low" -> "手机可用空间不足。"
                    "apk_integrity_mismatch", "apk_size_mismatch" -> "安装包校验未通过，请重新检查后下载。"
                    else -> if (state == "unknown") "正在核对系统安装结果，请稍后查看；不会重复提交。" else "本次未完成，原版本和数据仍保留，可检查后重试。"
                })
            }
            ui.footer(parent, "命令控制就绪时，远控应用在后台安装。更新远控时连接会暂时中断。")
            ui.button(parent, "返回") { finish() }
        }
    }
    private fun checkUpdates() {
        if (checking) return
        checking = true; render()
        worker.execute {
            val outcome = runCatching { UpdatePolicy.packages.forEach { UpdateSource.check(this, it) } }
            handler.post {
                checking = false; message = if (outcome.isSuccess) "检查完成。选择需要更新的应用即可。" else "暂时无法检查更新，请确认网络后重试。"
                if (!isDestroyed) render()
            }
        }
    }
    private fun resumeApproved() {
        store.reconcile(); val record = store.record() ?: return
        if (record.optString("state") in setOf("permission_required", "ready"))
            UpdateActions.resume(this, record.getString("package"), record.getString("id"))
    }
    private fun stateLabel(state: String) = when (state) {
        "permission_required" -> "需要一次系统授权"
        "ready" -> "准备下载"
        "downloading" -> "正在下载并校验"
        "installing", "unknown" -> "等待系统安装结果"
        "waiting_user" -> "等待确认安装"
        "installed" -> "安装成功，已核对版本"
        "superseded" -> "已安装更高版本"
        "cancelled" -> "本次已取消"
        "expired" -> "本次更新已过期，请重新检查"
        else -> "本次更新未完成"
    }
    override fun onResume() { super.onResume(); resumed = true; resumeApproved(); handler.post(refresh) }
    override fun onPause() { resumed = false; handler.removeCallbacks(refresh); super.onPause() }
    override fun onDestroy() { shell.close(); handler.removeCallbacks(refresh); worker.shutdown(); super.onDestroy() }
}
