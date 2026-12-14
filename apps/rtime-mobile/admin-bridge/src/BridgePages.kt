// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.widget.LinearLayout
import site.rtime.mobile.platform.MobileDestination
import site.rtime.mobile.platform.MobileShell

internal enum class BridgeAction { START, STOP, RECONNECT, SCREEN_WAKE, REMOTE_UNLOCK, FILES, ACCESSIBILITY, SCOPE, COMMAND, NOTIFICATIONS, BACKGROUND, CONNECTION, TEST, UPDATE }
internal data class BridgeViewState(
    val enabled: Boolean, val configured: Boolean, val granted: Boolean, val connected: Boolean,
    val notifications: Boolean, val scope: String, val command: String, val message: String,
    val batteryExempt: Boolean, val version: String,
    val adminReady: Boolean, val recordingCode: Long, val allowScreenWake: Boolean, val allowRemoteUnlock: Boolean,
) {
    val interfaceStatus get() = when {
        connected -> "已就绪"
        granted -> "已授权，等待系统连接"
        else -> "未授权"
    }
}

/** 状态快照不授予权限；按钮只发出本机具名操作。 */
internal class BridgePages(private val shell: MobileShell, private val action: (BridgeAction) -> Unit) {
    private val commands = CommandPages(shell.ui)
    fun save(state: android.os.Bundle) = commands.save(state)
    fun restore(state: android.os.Bundle?) = commands.restore(state)
    companion object {
        val destinations = listOf(MobileDestination("status", "状态", "自己的手机，随时接续"),
            MobileDestination("commands", "命令", "手机命令"),
            MobileDestination("permissions", "授权", "权限与操作范围"), MobileDestination("settings", "设置", "连接与维护"))
    }
    private val ui get() = shell.ui
    fun render(state: BridgeViewState) {
        shell.render("${shell.page}|$state|${commands.key}") { parent ->
            when (shell.page) {
                "status" -> status(parent, state)
                "permissions" -> permissions(parent, state)
                "settings" -> settings(parent, state)
                "commands" -> commands.render(parent, state, { render(state) }, { action(BridgeAction.COMMAND) }, { action(BridgeAction.UPDATE) })
            }
        }
    }
    private fun status(parent: LinearLayout, state: BridgeViewState) {
        val card = ui.card(parent, if (state.enabled) "全天待命已开启" else "远控已关闭", state.message, true)
        ui.row(card, "连接配置", if (state.configured) "已配置" else "待配置")
        ui.row(card, "界面服务", state.interfaceStatus)
        if (state.enabled) {
            ui.button(card, "恢复连接") { action(BridgeAction.RECONNECT) }
            ui.button(card, "关闭全天远控", true) { action(BridgeAction.STOP) }
        }
        else ui.button(card, "开启全天远控", true) { action(BridgeAction.START) }
        if (!state.configured) ui.button(card, "配置连接") { action(BridgeAction.CONNECTION) }
        if (!state.granted || !state.notifications || !state.connected) ui.button(card, "检查所需授权") { shell.navigate("permissions") }
        val ability = ui.card(parent, "当前能力")
        ui.row(ability, "界面操作", state.interfaceStatus)
        ui.row(ability, "操作范围", state.scope)
        ui.text(ability, state.command, color = ui.ink)
        ui.button(ability, "查看可用命令", true) { shell.navigate("commands") }
        ui.button(ability, "文件收发") { action(BridgeAction.FILES) }
        ui.button(ability, "管理权限与范围") { shell.navigate("permissions") }
        ui.footer(parent, "锁屏暂停操作，解锁后自动恢复\n通知里也可以随时关闭")
    }
    private fun permissions(parent: LinearLayout, state: BridgeViewState) {
        val screen = ui.card(parent, "界面授权", state.interfaceStatus)
        ui.text(screen, "允许查看界面与截图、点击和输入。授权后仍需在状态页开启远控。")
        if (state.granted && !state.connected) ui.text(screen, "授权仍在；若长时间未恢复，请在系统设置中关闭后重新开启。")
        ui.button(screen, "打开界面授权设置") { action(BridgeAction.ACCESSIBILITY) }
        val scope = ui.card(parent, "操作范围", state.scope)
        ui.button(scope, "选择允许操作的应用") { action(BridgeAction.SCOPE) }
        val command = ui.card(parent, "命令控制", state.command)
        ui.text(command, "录音列表、文件传输、系统诊断与应用操作。使用当前范围，本次开机有效。")
        ui.button(command, "管理命令控制") { action(BridgeAction.COMMAND) }
        val background = ui.card(parent, "后台待命")
        ui.row(background, "通知权限", if (state.notifications) "已允许" else "未允许")
        ui.row(background, "电池优化豁免", if (state.batteryExempt) "已允许" else "未允许")
        ui.text(background, "小米自启动和省电策略需到系统设置检查。")
        ui.button(background, if (state.allowScreenWake) "关闭远程亮屏" else "允许远程亮屏") { action(BridgeAction.SCREEN_WAKE) }
        ui.button(background, if (state.allowRemoteUnlock) "关闭远程解锁" else "允许远程解锁") { action(BridgeAction.REMOTE_UNLOCK) }
        ui.button(background, "通知设置") { action(BridgeAction.NOTIFICATIONS) }
        ui.button(background, "后台运行设置") { action(BridgeAction.BACKGROUND) }
    }
    private fun settings(parent: LinearLayout, state: BridgeViewState) {
        val connection = ui.card(parent, "自己的中继服务", if (state.configured) "连接已配置；是否可操作请看状态页。" else "先配置自己的服务地址和连接密钥。")
        ui.button(connection, "连接配置") { action(BridgeAction.CONNECTION) }
        val updates = ui.card(parent, "软件更新", "更新录音和远控应用，保留连接与权限。")
        ui.button(updates, "检查软件更新") { action(BridgeAction.UPDATE) }
        val tools = ui.card(parent, "连接测试", "在独立测试页验证点击和输入，不需要打开私人应用。")
        ui.button(tools, "打开测试页") { action(BridgeAction.TEST) }
        val privacy = ui.card(parent, "诊断与隐私", "待命时回报连接、权限和电量；诊断记录在自己的中继服务保留72小时。")
        ui.text(privacy, "诊断记录不包含界面、录音和文字。系统强制停止或撤权后，需要重新打开应用处理。")
        ui.footer(parent, "Rtime 远控 · ${state.version}")
    }
}
