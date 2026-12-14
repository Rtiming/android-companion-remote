// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import org.json.JSONObject

/** 一条已批准指令最多注入一次；取消可能已有局部效果，不能自动重放。 */
internal object RemoteGestures {
    fun dispatch(service: AccessibilityService, paths: List<Path>, duration: Long,
                 stillAllowed: () -> Unit, complete: (String, JSONObject) -> Unit) {
        stillAllowed()
        val gesture = GestureDescription.Builder().apply {
            paths.forEach { addStroke(GestureDescription.StrokeDescription(it, 0, duration)) }
        }.build()
        val accepted = service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(description: GestureDescription?) {
                try {
                    stillAllowed()
                    complete("executed", JSONObject().put("method", "touch").put("gesture_completed", true).put("effect_verified", false))
                } catch (_: Exception) {
                    complete("unknown", JSONObject().put("error", "scope_changed_after_gesture").put("partial_effect_possible", true))
                }
            }
            override fun onCancelled(description: GestureDescription?) {
                complete("unknown", JSONObject().put("error", "gesture_cancelled").put("partial_effect_possible", true))
            }
        }, null)
        if (!accepted) complete("refused", JSONObject().put("error", "gesture_not_accepted"))
    }

    fun paths(capability: String, bounds: Rect, other: Rect?, args: Map<String, String>): List<Path> {
        check(bounds.width() > 2 && bounds.height() > 2) { "gesture_bounds_unavailable" }
        val x=bounds.exactCenterX(); val y=bounds.exactCenterY()
        fun path(x1: Float, y1: Float, x2: Float=x1, y2: Float=y1) = Path().apply { moveTo(x1,y1); if(x1!=x2 || y1!=y2) lineTo(x2,y2) }
        val left=bounds.left+bounds.width()*.2f; val right=bounds.left+bounds.width()*.8f
        val top=bounds.top+bounds.height()*.2f; val bottom=bounds.top+bounds.height()*.8f
        return when(capability) {
            "ui.tap", "ui.long_press" -> listOf(path(x,y))
            "ui.drag" -> listOf(path(x,y,checkNotNull(other).exactCenterX(),other.exactCenterY()))
            "ui.swipe" -> listOf(when(args.getValue("direction")) {
                "up" -> path(x,bottom,x,top); "down" -> path(x,top,x,bottom)
                "left" -> path(right,y,left,y); else -> path(left,y,right,y)
            })
            "ui.pinch" -> {
                check(bounds.width() >= 80 && bounds.height() >= 80) { "pinch_bounds_too_small" }
                val far=bounds.width()*.3f; val near=bounds.width()*.07f
                val start=if(args["direction"]=="in") far else near
                val end=if(args["direction"]=="in") near else far
                listOf(path(x-start,y,x-end,y),path(x+start,y,x+end,y))
            }
            else -> {
                fun coordinate(key: String, origin: Int, size: Int) = origin + args.getValue(key).toInt()/10000f*(size-1)
                listOf(path(coordinate("x1",bounds.left,bounds.width()),coordinate("y1",bounds.top,bounds.height()),
                    coordinate("x2",bounds.left,bounds.width()),coordinate("y2",bounds.top,bounds.height())))
            }
        }
    }
}
