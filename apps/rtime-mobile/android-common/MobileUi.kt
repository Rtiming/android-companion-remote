// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.platform

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** 两个独立APK共用视觉语言，不持有功能状态、凭据或操作权限。 */
class MobileUi(val activity: Activity) {
    val ink = Color.rgb(25, 44, 48)
    val muted = Color.rgb(91, 109, 112)
    val brand = Color.rgb(16, 106, 96)
    val canvas = Color.rgb(243, 247, 246)
    val soft = Color.rgb(227, 240, 236)
    fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()
    fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    fun surface(color: Int, radius: Int = 18) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }
    fun text(parent: LinearLayout, value: String, size: Float = 15f, color: Int = muted, bold: Boolean = false): TextView = TextView(activity).apply {
        text = value; textSize = size; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(5), 0, dp(5)); setLineSpacing(dp(3).toFloat(), 1f)
        parent.addView(this)
    }
    fun card(parent: LinearLayout, title: String, subtitle: String = "", emphasis: Boolean = false): LinearLayout = column().apply {
        setPadding(dp(18), dp(14), dp(18), dp(16))
        background = surface(if (emphasis) soft else Color.WHITE)
        parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
        text(this, title, 20f, ink, true)
        if (subtitle.isNotBlank()) text(this, subtitle)
    }
    fun button(parent: LinearLayout, title: String, primary: Boolean = false, enabled: Boolean = true, action: () -> Unit): Button = Button(activity).apply {
        text = title; isAllCaps = false; textSize = 15f; isEnabled = enabled
        minHeight = dp(48); minimumHeight = dp(48)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        setTextColor(if (primary) Color.WHITE else brand)
        backgroundTintList = ColorStateList.valueOf(if (primary) brand else soft)
        alpha = if (enabled) 1f else .45f
        parent.addView(this, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        setOnClickListener { action() }
    }
    fun row(parent: LinearLayout, label: String, value: String) {
        text(parent, "$label · $value", 15f, ink)
    }
    fun footer(parent: LinearLayout, value: String) {
        text(parent, value, 13f).gravity = Gravity.CENTER_HORIZONTAL
    }
}
