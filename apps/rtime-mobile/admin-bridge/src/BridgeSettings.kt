// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast

internal class BridgeSettings(private val activity: Activity, private val changed: () -> Unit) {
    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
    private fun toast(value: String) { Toast.makeText(activity, value, Toast.LENGTH_LONG).show() }
    fun chooseScope() {
        val remote = RemoteSettings(activity)
        AlertDialog.Builder(activity).setTitle("允许操作的应用")
            .setSingleChoiceItems(arrayOf("全部应用（自用默认）", "只允许自选应用"), if (remote.allApps) 0 else 1) { dialog, which ->
                dialog.dismiss()
                if (which == 0) { remote.scope(true); toast("已允许全部应用") } else choosePackages()
            }.setNegativeButton("取消", null).show()
    }
    private fun choosePackages() {
        val apps = activity.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName to it.loadLabel(activity.packageManager).toString() }
            .plus(activity.packageName to "Rtime 远控（含测试页）").distinctBy { it.first }.sortedBy { it.second }
        val remote = RemoteSettings(activity)
        val selected = remote.packages.toMutableSet()
        AlertDialog.Builder(activity).setTitle("允许操作的应用")
            .setMultiChoiceItems(apps.map { it.second }.toTypedArray(), apps.map { it.first in selected }.toBooleanArray()) { _, index, checked ->
                if (checked) selected.add(apps[index].first) else selected.remove(apps[index].first)
            }.setPositiveButton("保存") { _, _ ->
                if (selected.isEmpty() || selected.size > 128) toast("请选择1至128个应用")
                else { remote.scope(false, selected); toast("应用范围已保存") }
            }.setNegativeButton("取消", null).show()
    }
    fun backgroundSettings() {
        val power = activity.getSystemService(PowerManager::class.java)
        if (!power.isIgnoringBatteryOptimizations(activity.packageName)) {
            try { activity.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${activity.packageName}"))); return }
            catch (_: Exception) { }
        }
        AlertDialog.Builder(activity).setTitle("让全天远控稳定待命")
            .setMessage("请在小米应用设置中允许自启动，并把省电策略设为无限制。系统仍可能回收应用，当前状态会显示是否已连接。")
            .setPositiveButton("打开应用设置") { _, _ -> activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}"))) }
            .setNegativeButton("返回", null).show()
    }
    fun connection() {
        val settings = BridgeConnection(activity)
        val panel = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), 0, dp(20), 0) }
        val address = EditText(activity).apply { setText(settings.endpoint); hint = "服务地址"; isSingleLine = true }
        val token = EditText(activity).apply { hint = "连接密钥（留空保留原值）"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; isSingleLine = true }
        panel.addView(address); panel.addView(token)
        val dialog = AlertDialog.Builder(activity).setTitle("连接自己的中继服务").setView(android.widget.ScrollView(activity).apply { addView(panel) })
            .setPositiveButton("保存", null).setNegativeButton("取消", null).create()
        dialog.setOnShowListener { dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            try { settings.save(address.text.toString().trim(), token.text.toString().trim()); toast("已保存"); changed(); dialog.dismiss() }
            catch (_: Exception) { toast("请检查HTTPS地址和连接密钥"); address.error = "请输入有效的HTTPS服务地址" }
        } }
        dialog.show()
    }
}
