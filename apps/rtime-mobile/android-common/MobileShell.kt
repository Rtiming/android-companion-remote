// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.platform

import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** 页面来自本机装配；服务端内容永远不能注册可执行路由。 */
data class MobileDestination(val id: String, val label: String, val title: String)

class MobileShell(
    val ui: MobileUi,
    private val destinations: List<MobileDestination>,
    state: Bundle?,
    private val changed: () -> Unit,
) {
    private val root = ui.column()
    private val body = ui.column().apply { setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(20)) }
    private val scroll = ScrollView(ui.activity).apply { isFillViewport = true; addView(body) }
    private val title: TextView
    private val tabs = mutableMapOf<String, android.widget.Button>()
    private val positions = mutableMapOf<String, Int>()
    private var fingerprint = ""
    private var generation = 0
    private var backCallback: Any? = null
    var page: String = state?.getString("shell.page")?.takeIf { saved -> destinations.any { it.id == saved } } ?: destinations.first().id
        private set
    init {
        require(destinations.isNotEmpty() && destinations.map { it.id }.distinct().size == destinations.size)
        for (destination in destinations) positions[destination.id] = state?.getInt("shell.scroll.${destination.id}") ?: 0
        root.setBackgroundColor(ui.canvas)
        val header = ui.column().apply { setPadding(ui.dp(22), ui.dp(14), ui.dp(22), ui.dp(8)) }
        ui.text(header, "RTIME  /  个人助手", 12f, ui.brand, true)
        title = ui.text(header, "", 28f, ui.ink, true)
        root.addView(header)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val navigation = LinearLayout(ui.activity).apply {
            gravity = Gravity.CENTER; setPadding(ui.dp(14), ui.dp(6), ui.dp(14), ui.dp(8))
        }
        for (destination in destinations) {
            val tab = ui.button(navigation, destination.label) { navigate(destination.id) }
            tab.layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = ui.dp(4); marginEnd = ui.dp(4) }
            tabs[destination.id] = tab
        }
        root.addView(navigation)
        root.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            } else view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            insets
        }
        ui.activity.setContentView(root)
        // 浅色页面需深色系统图标，避免状态栏在全面屏设备上失去对比度。
        if (Build.VERSION.SDK_INT >= 30) {
            val appearance = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            ui.activity.window.insetsController?.setSystemBarsAppearance(appearance, appearance)
        } else ui.activity.window.decorView.systemUiVisibility = android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        updateNavigation()
    }
    fun navigate(id: String) {
        if (id == page || destinations.none { it.id == id }) return
        positions[page] = scroll.scrollY
        page = id; fingerprint = ""; updateNavigation(); changed()
    }
    fun back(): Boolean {
        if (page == destinations.first().id) return false
        navigate(destinations.first().id); return true
    }
    fun save(state: Bundle) {
        positions[page] = scroll.scrollY
        state.putString("shell.page", page)
        positions.forEach { (id, position) -> state.putInt("shell.scroll.$id", position) }
    }
    fun close() {
        if (Build.VERSION.SDK_INT >= 33) unregisterBack()
    }
    @android.annotation.TargetApi(33)
    private fun unregisterBack() {
        (backCallback as? android.window.OnBackInvokedCallback)?.let { ui.activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
        backCallback = null
    }
    private fun updateNavigation() {
        if (Build.VERSION.SDK_INT >= 33) {
            unregisterBack()
            if (page != destinations.first().id) {
                val callback = android.window.OnBackInvokedCallback { back() }
                ui.activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
                backCallback = callback
            }
        }
        title.text = destinations.first { it.id == page }.title
        tabs.forEach { (id, tab) ->
            tab.isSelected = id == page
            tab.setTextColor(if (id == page) ui.brand else ui.muted)
            tab.backgroundTintList = android.content.res.ColorStateList.valueOf(if (id == page) ui.soft else ui.canvas)
            tab.contentDescription = "${tab.text}${if (id == page) "，已选中" else ""}"
        }
    }
    fun render(key: String, force: Boolean = false, renderPage: (LinearLayout) -> Unit) {
        if (!force && key == fingerprint) return
        val position = if (fingerprint.isBlank()) positions[page] ?: 0 else scroll.scrollY
        fingerprint = key
        val version = ++generation
        body.removeAllViews(); renderPage(body)
        scroll.post { if (version == generation) scroll.scrollTo(0, position) }
    }
}
