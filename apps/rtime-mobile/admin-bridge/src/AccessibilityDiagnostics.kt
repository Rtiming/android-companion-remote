// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.accessibilityservice.AccessibilityServiceInfo
import android.os.Build
import android.os.Process
import android.os.SystemClock
import org.json.JSONObject

/** 只返回窗口通道元信息，不读取或记录界面文字、窗口标题和输入内容。 */
object AccessibilityDiagnostics {
    fun capture(): JSONObject {
        val service = ControlAccessibility.instance
            ?: return JSONObject().put("connected", false).put("state", "service_not_connected")
        val result = JSONObject().put("connected", true).put("process_uid", Process.myUid())
            .put("connected_age_ms", SystemClock.elapsedRealtime() - service.connectedAt)
            .put("event_count", service.observedEvents)
            .put("last_event_age_ms", if (service.lastEventAt > 0) SystemClock.elapsedRealtime() - service.lastEventAt else JSONObject.NULL)
        try {
            val info = service.serviceInfo
            result.put("service_info_available", info != null)
            if (info != null) {
                result.put("flags", info.flags).put("capabilities", info.capabilities).put("event_types", info.eventTypes)
                    .put("can_read_content", info.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_RETRIEVE_WINDOW_CONTENT != 0)
                    .put("interactive_windows_requested", info.flags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS != 0)
                    .put("package_filter_count", info.packageNames?.size ?: 0)
                if (Build.VERSION.SDK_INT >= 31) result.put("accessibility_tool", info.isAccessibilityTool)
            }
            val windows = service.windows.orEmpty()
            try {
                result.put("window_count", windows.size)
                    .put("active_window_count", windows.count { it.isActive })
                    .put("focused_window_count", windows.count { it.isFocused })
            } finally { windows.forEach { it.recycle() } }
            val root = service.rootInActiveWindow
            try { result.put("active_root_available", root != null) } finally { root?.recycle() }
            if (root == null && Build.VERSION.SDK_INT >= 33) {
                // 独立区分系统预取失败和整个窗口通道缺失，不把读取尝试当成修复。
                val direct = service.getRootInActiveWindow(0)
                try { result.put("root_without_prefetch_available", direct != null) } finally { direct?.recycle() }
            }
            result.put("state", if (root != null) "window_readable" else "window_unavailable")
        } catch (error: Exception) {
            result.put("state", "diagnostic_incomplete").put("error_type", error.javaClass.simpleName)
        }
        return result
    }
}
