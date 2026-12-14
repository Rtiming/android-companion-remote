// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONObject
import site.rtime.mobile.platform.MobileUi

/** Bundled descriptions only: copying a recipe cannot execute or grant a capability. */
internal class CommandPages(private val ui: MobileUi) {
    private val entries = JSONObject(ui.activity.assets.open("command-catalog.json").bufferedReader().use { it.readText() }).getJSONArray("commands")
    private var group = "all"
    private val groups = linkedMapOf("all" to "全部", "recordings" to "录音", "files" to "文件", "updates" to "更新", "diagnostics" to "诊断", "apps" to "应用")
    fun save(state: android.os.Bundle) { state.putString("commands.group", group) }
    fun restore(state: android.os.Bundle?) { group = state?.getString("commands.group")?.takeIf { it in groups } ?: "all" }
    val key get() = group
    fun render(parent: LinearLayout, state: BridgeViewState, changed: () -> Unit, authorize: () -> Unit, updates: () -> Unit) {
        val intro = ui.card(parent, "常用命令", "点选查看电脑指令，按需复制。执行方式和所需条件列在下方。", true)
        ui.button(intro, "分类 · ${groups.getValue(group)}") {
            val ids = groups.keys.toList()
            AlertDialog.Builder(ui.activity).setTitle("选择命令分类")
                .setSingleChoiceItems(groups.values.toTypedArray(), ids.indexOf(group)) { dialog, selected -> group = ids[selected]; dialog.dismiss(); changed() }.show()
        }
        for (i in 0 until entries.length()) {
            val entry = entries.getJSONObject(i)
            if (group != "all" && entry.getString("group") != group) continue
            val reasons = mutableListOf<String>()
            val mailbox=entry.optString("connection_mode")=="mailbox"
            if (!state.configured) reasons += "待配置连接"
            if (!mailbox && !state.enabled) reasons += "待开启远控"
            if (!mailbox && (!state.connected || !state.notifications)) reasons += "待检查界面与通知授权"
            if (entry.getJSONArray("requires").toString().contains("\"admin\"") && !state.adminReady) reasons += "待开启命令控制"
            if (state.recordingCode < entry.getInt("minimum_recording_code")) reasons += "录音应用需更新"
            val card = ui.card(parent, entry.getString("title"), entry.getString("description"))
            ui.row(card, "执行方式", if (entry.getString("interface") == "foreground") "会操作当前界面" else "后台指令")
            ui.row(card, "本机条件", if (reasons.isEmpty()) {
                if(mailbox)"连接已配置；在文件收发页或电脑确认收件箱，手机可离线" else "已具备；远端连接以实时诊断为准"
            } else reasons.distinct().joinToString("、"))
            ui.button(card, "查看指令 · ${entry.getString("id")}") {
                val example = entry.getString("example")
                AlertDialog.Builder(ui.activity).setTitle(entry.getString("title")).setMessage("在控制电脑运行：\n\n$example\n\n这里只查看和复制，不执行。")
                    .setPositiveButton("复制指令") { _, _ ->
                        ui.activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Rtime指令", example))
                        Toast.makeText(ui.activity, "已复制；在控制电脑运行", Toast.LENGTH_SHORT).show()
                    }.setNegativeButton("返回", null).show()
            }
        }
        ui.button(parent, "检查命令授权", action = authorize)
        ui.button(parent, "检查软件更新", action = updates)
        ui.footer(parent, "电脑连接诊断：rtime-phone doctor\n未完成任务：rtime-phone tasks\n锁屏暂停操作，未知结果只查询原任务")
    }
}
