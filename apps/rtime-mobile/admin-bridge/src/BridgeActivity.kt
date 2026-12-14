// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import site.rtime.mobile.platform.SecureConnection
import site.rtime.mobile.platform.MobileUi
import site.rtime.mobile.platform.MobileShell
import rikka.shizuku.Shizuku

class BridgeConnection(context: Context) : SecureConnection(context, "", "remote-control")

class BridgeActivity : Activity() {
    private lateinit var shell: MobileShell
    private lateinit var pages: BridgePages
    private lateinit var dialogs: BridgeSettings
    private var configured = false
    private val handler = Handler(Looper.getMainLooper())
    private val commandPermission = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == 40 && result == PackageManager.PERMISSION_GRANTED) {
            try { AdminBackend.enable(this); toast("命令控制已开启，本次开机有效") }
            catch (_: Exception) { toast("命令权限暂不可用") }
        }
    }
    private val refresh = object : Runnable {
        override fun run() { render(); handler.postDelayed(this, 1000) }
    }
    private fun toast(value: String) { Toast.makeText(this, value, Toast.LENGTH_LONG).show() }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        Shizuku.addRequestPermissionResultListener(commandPermission)
        try { BridgeConnection(this).consumeBootstrap() } catch (_: Exception) { toast("连接配置导入失败") }
        configured = BridgeConnection(this).token().isNotBlank()
        shell = MobileShell(MobileUi(this), BridgePages.destinations, state) { render() }
        pages = BridgePages(shell, ::act)
        pages.restore(state)
        dialogs = BridgeSettings(this) { configured = BridgeConnection(this).token().isNotBlank(); render() }
        render()
    }
    private fun render() {
        val remote = RemoteSettings(this)
        pages.render(BridgeViewState(remote.enabled, configured, remote.accessibilityEnabled(), ControlAccessibility.instance != null,
            remote.notificationsReady(), if (remote.allApps) "全部应用" else "自选${remote.packages.size}个应用",
            try { AdminBackend.status(this) } catch (_: Exception) { "命令控制：状态暂不可用" }, ControlSessionService.connectionMessage(remote.enabled),
            getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName),
            packageManager.getPackageInfo(packageName, 0).versionName.orEmpty(),
            AdminBackend.ready() && AdminBackend.enabled(this),
            runCatching { packageManager.getPackageInfo("site.rtime.mobile", 0).longVersionCode }.getOrDefault(0L), remote.allowScreenWake, remote.allowRemoteUnlock))
    }
    private fun act(action: BridgeAction) {
        when (action) {
            BridgeAction.FILES -> startActivity(Intent(this,FileActivity::class.java))
            BridgeAction.UPDATE -> site.rtime.mobile.update.UpdateSource.open(this)
            BridgeAction.SCREEN_WAKE -> {
                val remote = RemoteSettings(this)
                remote.allowScreenWake = !remote.allowScreenWake
                ControlSessionService.screenPolicyChanged()
                toast(if (remote.allowScreenWake) "远程亮屏已开启" else "远程亮屏已关闭")
            }
            BridgeAction.REMOTE_UNLOCK -> {
                val remote = RemoteSettings(this)
                remote.allowRemoteUnlock = !remote.allowRemoteUnlock
                ControlSessionService.screenPolicyChanged()
                toast(if (remote.allowRemoteUnlock) "远程解锁已开启，需同时允许远程亮屏" else "远程解锁已关闭")
            }
            BridgeAction.START -> startRemote()
            BridgeAction.STOP -> ControlSessionService.closeNow(this)
            BridgeAction.RECONNECT -> ControlSessionService.refresh(this)
            BridgeAction.ACCESSIBILITY -> AlertDialog.Builder(this).setTitle("允许自己的控制端操作界面")
                .setMessage("开启后，可查看允许应用的界面和截图、点击与输入。内容经加密连接发到自己的中继服务。\n\n请在系统无障碍设置中找到“Rtime 远控”并开启。")
                .setPositiveButton("前往设置") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .setNegativeButton("取消", null).show()
            BridgeAction.SCOPE -> dialogs.chooseScope()
            BridgeAction.COMMAND -> AlertDialog.Builder(this).setTitle("自己的手机命令控制")
                .setMessage("通过Shizuku选择公开录音、传输文件、查看系统状态与应用日志，或启动应用和操作按键。使用当前远控范围，锁屏暂停；本次开机有效。")
                .setPositiveButton("开启") { _, _ -> try { AdminBackend.request(this) } catch (error: Exception) { toast(error.message ?: "命令权限暂不可用") } }
                .setNeutralButton("关闭命令控制") { _, _ -> AdminBackend.disable(this); toast("命令控制已关闭") }
                .setNegativeButton("返回", null).show()
            BridgeAction.NOTIFICATIONS -> {
                if (Build.VERSION.SDK_INT >= 33 && !RemoteSettings(this).notificationsReady()) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
                else startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }
            BridgeAction.BACKGROUND -> dialogs.backgroundSettings()
            BridgeAction.CONNECTION -> dialogs.connection()
            BridgeAction.TEST -> startActivity(Intent(this, TestActivity::class.java))
        }
        render()
    }
    private fun startRemote() {
        val remote = RemoteSettings(this)
        if (!remote.accessibilityEnabled()) { toast("请先开启界面授权"); shell.navigate("permissions"); return }
        if (BridgeConnection(this).token().isBlank()) { toast("请先完成连接配置"); dialogs.connection(); return }
        if (!remote.notificationsReady()) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            toast("允许通知后，再点开启；通知中可以随时停止"); return
        }
        if (!remote.enabled) remote.enable()
        ControlSessionService.resume(this)
    }
    @Deprecated("Uses the platform Activity back entry for SDK-only compatibility")
    override fun onBackPressed() { if (!shell.back()) super.onBackPressed() }
    override fun onSaveInstanceState(state: Bundle) { shell.save(state); pages.save(state); super.onSaveInstanceState(state) }
    override fun onResume() {
        super.onResume(); configured = BridgeConnection(this).token().isNotBlank()
        handler.removeCallbacks(refresh); handler.post(refresh); ControlSessionService.resume(this)
    }
    override fun onPause() { handler.removeCallbacks(refresh); super.onPause() }
    override fun onDestroy() { shell.close(); handler.removeCallbacks(refresh); Shizuku.removeRequestPermissionResultListener(commandPermission); super.onDestroy() }
}
