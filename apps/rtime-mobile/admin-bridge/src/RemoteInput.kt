// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.accessibilityservice.AccessibilityService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import org.json.JSONObject

internal object RemoteInput {
    fun execute(service: AccessibilityService, capability: String, target: String,
                node: AccessibilityNodeInfo, args: Map<String,String>): JSONObject {
        check(!node.isPassword) { "password_field" }
        if(capability=="ui.select_text") {
            check(node.isEditable) { "not_editable" }
            val start=args.getValue("start").toInt();val end=args.getValue("end").toInt()
            check(end <= (node.text?.length ?: 0)) { "selection_outside_text" }
            val accepted=node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION,Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT,start)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT,end)
            })
            check(accepted) { "selection_not_accepted" }
            return JSONObject().put("android_action_accepted",true).put("effect_verified",false)
        }
        check(Build.VERSION.SDK_INT>=33) { "input_connection_requires_android_13" }
        // A WebView can leave an old focused node in the accessibility cache.
        // Re-read focus instead of weakening the exact editor/node checks.
        service.clearCache()
        check(node.refresh() && node.isFocused && node.isEditable && !node.isPassword) { "input_focus_changed" }
        val method=checkNotNull(service.inputMethod) { "input_method_unavailable" }
        val editor=checkNotNull(method.currentInputEditorInfo) { "input_editor_unavailable" }
        check(editor.packageName==target) { "input_editor_package_changed" }
        val kind=editor.inputType and InputType.TYPE_MASK_CLASS
        val variation=editor.inputType and InputType.TYPE_MASK_VARIATION
        check(!(kind==InputType.TYPE_CLASS_TEXT && variation in setOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)) &&
            !(kind==InputType.TYPE_CLASS_NUMBER && variation==InputType.TYPE_NUMBER_VARIATION_PASSWORD)) { "password_field" }
        val root=checkNotNull(service.rootInActiveWindow) { "window_unavailable" }
        val focused=root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        try { check(focused!=null && focused==node && focused.packageName?.toString()==target && !focused.isPassword) { "input_focused_node_changed" } }
        finally { focused?.recycle();root.recycle() }
        val connection=checkNotNull(method.currentInputConnection) { "input_connection_unavailable" }
        if(capability=="ui.commit_text") connection.commitText(args.getValue("text"),1,null)
        else {
            val action=args.getValue("action")
            val editorAction=mapOf("GO" to EditorInfo.IME_ACTION_GO,"SEARCH" to EditorInfo.IME_ACTION_SEARCH,
                "SEND" to EditorInfo.IME_ACTION_SEND,"NEXT" to EditorInfo.IME_ACTION_NEXT,"DONE" to EditorInfo.IME_ACTION_DONE,
                "PREVIOUS" to EditorInfo.IME_ACTION_PREVIOUS)[action]
            if(editorAction!=null) connection.performEditorAction(editorAction)
            else {
                val key=mapOf("ENTER" to KeyEvent.KEYCODE_ENTER,"TAB" to KeyEvent.KEYCODE_TAB,"ESCAPE" to KeyEvent.KEYCODE_ESCAPE,
                    "BACKSPACE" to KeyEvent.KEYCODE_DEL,"LEFT" to KeyEvent.KEYCODE_DPAD_LEFT,"RIGHT" to KeyEvent.KEYCODE_DPAD_RIGHT,
                    "UP" to KeyEvent.KEYCODE_DPAD_UP,"DOWN" to KeyEvent.KEYCODE_DPAD_DOWN).getValue(action)
                val now=SystemClock.uptimeMillis()
                for(event in listOf(KeyEvent.ACTION_DOWN,KeyEvent.ACTION_UP)) connection.sendKeyEvent(KeyEvent(now,now,event,key,0,0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD,0,KeyEvent.FLAG_SOFT_KEYBOARD))
            }
        }
        return JSONObject().put("method","accessibility_input_connection").put("android_action_accepted",true).put("effect_verified",false)
    }
}
