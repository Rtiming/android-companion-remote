// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.app.KeyguardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.PowerManager
import android.view.WindowManager
import android.util.Base64
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import rtime.mobile.module.remote_ui.RemotePolicy
import rtime.mobile.module.remote_ui.SnapshotBudget

class ControlAccessibility : AccessibilityService() {
    companion object { @Volatile var instance: ControlAccessibility? = null; private set }
    @Volatile var connectedAt = 0L; private set
    @Volatile var observedEvents = 0L; private set
    @Volatile var lastEventAt = 0L; private set
    private var generation = 0L
    private var capturedGeneration = -1L
    private var contentGeneration = 0L
    private var capturedContent = -1L
    private var snapshot = ""
    private var capturedAt = 0L
    private var observedWindow = -1
    private val nodes = mutableMapOf<String, AccessibilityNodeInfo>()
    private val signatures = mutableMapOf<String, String>()
    private var frame = Rect()
    private val passwordBounds=mutableListOf<Rect>()
    override fun onCreateInputMethod(): InputMethod = InputMethod(this)
    override fun onServiceConnected() { super.onServiceConnected(); connectedAt = SystemClock.elapsedRealtime(); instance = this; ControlSessionService.accessibilityChanged(this) }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || ControlSessionService.lease == null) return
        observedEvents++; lastEventAt = SystemClock.elapsedRealtime()
        // 状态栏更新不改变目标窗口；切换窗口和目标内容变化仍使旧节点失效。
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) generation++
        else if (RemotePolicy.invalidatesSnapshot(event.eventType,event.windowId,observedWindow)) contentGeneration++
    }
    // A feedback interruption (including a separate UI inspector) is not owner revocation.
    override fun onInterrupt() { clearSnapshot() }
    override fun onDestroy() {
        if (instance === this) instance = null
        clearSnapshot(); ControlSessionService.accessibilityChanged(this); super.onDestroy()
    }
    internal fun unlockKeyguard(pin: String, screen: KeyguardScreen) =
        AccessibilityKeyguardUnlock(this, screen).execute(pin)

    fun clearSnapshot() { nodes.values.forEach { it.recycle() }; nodes.clear(); signatures.clear(); passwordBounds.clear(); snapshot = "" }
    private fun signature(node: AccessibilityNodeInfo): String {
        val bounds=Rect();node.getBoundsInScreen(bounds)
        return listOf(node.windowId,node.packageName,node.className,node.viewIdResourceName,node.text,node.contentDescription,
            node.isEnabled,node.isVisibleToUser,node.isPassword,bounds.toShortString()).joinToString("\u0000")
    }
    private fun selected(id: String, target: String): AccessibilityNodeInfo {
        val node=checkNotNull(nodes[id]) { "node_unavailable" }
        check(node.refresh() && node.isVisibleToUser && node.isEnabled && !node.isPassword && node.packageName?.toString()==target &&
            signature(node)==signatures[id]) { "node_changed" }
        return node
    }
    private fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also {
        node.getBoundsInScreen(it)
        check(it.intersect(frame) && it.width()>2 && it.height()>2) { "node_outside_window" }
    }
    private fun safeEditorPath(editor: AccessibilityNodeInfo, root: AccessibilityNodeInfo, target: String): Boolean {
        var cursor = editor.parent
        repeat(160) {
            val parent = cursor ?: return false
            try {
                if (parent.isPassword || parent.windowId != root.windowId ||
                    parent.packageName?.toString() != target) return false
                if (parent == root) return true
                cursor = parent.parent
            } finally {
                if (parent !== root && parent !== editor) parent.recycle()
            }
        }
        cursor?.recycle()
        return false
    }
    private fun unlocked() {
        check(getSystemService(PowerManager::class.java).isInteractive) { "screen_off" }
        check(!getSystemService(KeyguardManager::class.java).isKeyguardLocked) { "device_locked" }
    }
    private fun foreground(target: String): AccessibilityNodeInfo {
        unlocked()
        val root = checkNotNull(rootInActiveWindow) { "window_unavailable" }
        check(root.packageName?.toString() == target) { "foreground_changed" }
        return root
    }
    fun execute(command: JSONObject, complete: (String, JSONObject) -> Unit) {
        try {
            val lease = checkNotNull(ControlSessionService.lease) { "session_closed" }
            val argsJson = command.getJSONObject("args")
            val args = argsJson.keys().asSequence().associateWith { key ->
                val value = argsJson.get(key); require(value is String) { "invalid_arguments" }; value
            }
            val capability = command.getString("capability")
            RemotePolicy.arguments(capability, args)
            val target = args["package"]
            lease.check(command.getString("epoch"), command.getString("session"), target, SystemClock.elapsedRealtime())
            check(System.currentTimeMillis() <= command.getLong("expires_at_ms")) { "command_expired" }
            unlocked()
            if (capability == "ui.foreground") {
                val root = checkNotNull(rootInActiveWindow) { "window_unavailable" }
                val foregroundPackage = root.packageName?.toString().orEmpty(); root.recycle()
                check(lease.allows(foregroundPackage)) { "package_not_allowed" }
                complete("executed", JSONObject().put("package", foregroundPackage)); return
            }
            if(capability=="ui.windows") {
                val result=JSONArray()
                windows.orEmpty().forEach { window ->
                    val root=window.root
                    try {
                        val pkg=root?.packageName?.toString().orEmpty()
                        if(pkg.isNotBlank() && lease.allows(pkg)) {
                            val rect=Rect();window.getBoundsInScreen(rect)
                            result.put(JSONObject().put("package",pkg).put("id",window.id).put("active",window.isActive)
                                .put("focused",window.isFocused).put("type",window.type)
                                .put("bounds",JSONArray(listOf(rect.left,rect.top,rect.right,rect.bottom))))
                        }
                    } finally { root?.recycle();window.recycle() }
                }
                complete("executed",JSONObject().put("windows",result));return
            }
            if (capability == "app.list") {
                val apps = packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                    .filter { lease.allows(it.activityInfo.packageName) }.distinctBy { it.activityInfo.packageName }
                    .sortedBy { it.activityInfo.packageName }
                val entries = JSONArray()
                apps.take(400).forEach { entries.put(JSONObject().put("package", it.activityInfo.packageName).put("label", it.loadLabel(packageManager).toString().take(160))) }
                complete("executed", JSONObject().put("apps", entries).put("limited", apps.size > 400)); return
            }
            checkNotNull(target) { "invalid_package" }
            if (capability == "app.launch") {
                val intent = checkNotNull(packageManager.getLaunchIntentForPackage(target)) { "app_unavailable" }
                startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                clearSnapshot()
                val deadline=SystemClock.elapsedRealtime()+3000
                fun observe() {
                    try {
                        lease.check(command.getString("epoch"),command.getString("session"),target,SystemClock.elapsedRealtime());unlocked()
                        val observed=rootInActiveWindow
                        val pkg=observed?.packageName?.toString().orEmpty();observed?.recycle()
                        if(pkg==target || SystemClock.elapsedRealtime()>=deadline) {
                            complete("executed",JSONObject().put("android_action_accepted",true).put("opened",pkg==target)
                                .put("effect_verified",pkg==target).put("observed_package",if(lease.allows(pkg))pkg else "outside_scope")
                                .put("state",if(pkg==target)"opened" else "confirmation_or_background_blocked"))
                        } else Handler(Looper.getMainLooper()).postDelayed({observe()},150)
                    } catch(_:Exception) {complete("unknown",JSONObject().put("error","launch_observation_unavailable"))}
                }
                observe();return
            }
            val root = foreground(target)
            if (capability == "ui.snapshot") {
                observedWindow = root.windowId
                clearSnapshot(); snapshot = UUID.randomUUID().toString().replace("-", "")
                val currentSnapshot = snapshot
                Handler(Looper.getMainLooper()).postDelayed({ if (snapshot == currentSnapshot) clearSnapshot() }, 10_000)
                capturedAt = SystemClock.elapsedRealtime(); capturedGeneration = generation;capturedContent=contentGeneration
                root.getBoundsInScreen(frame)
                check(frame.intersect(getSystemService(WindowManager::class.java).currentWindowMetrics.bounds)) { "window_bounds_unavailable" }
                val entries = JSONArray()
                val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                val hasEditor = focus != null && focus.windowId == root.windowId &&
                    focus.packageName?.toString() == target && focus.isFocused && focus.isEditable &&
                    focus.isVisibleToUser && focus.isEnabled && !focus.isPassword
                val budget = SnapshotBudget(hasEditor)
                var focusId = ""
                var focusRecovered = false
                fun walk(node: AccessibilityNodeInfo, depth: Int, parent: String = "", leaf: Boolean = false) {
                    val isEditor = hasEditor && node == focus && node.isEditable && node.isFocused && !node.isPassword
                    if (!budget.accept(depth, isEditor)) { node.recycle(); return }
                    val rect = Rect(); node.getBoundsInScreen(rect)
                    val id = entries.length().toString()
                    if (isEditor) focusId = id
                    val privateField = node.isPassword
                    if(privateField && node.isVisibleToUser)passwordBounds.add(Rect(rect))
                    val item = JSONObject().put("id", id).put("class", node.className?.toString().orEmpty())
                        .put("text", if (privateField) "[密码字段]" else node.text?.toString()?.take(240).orEmpty())
                        .put("description", if (privateField) "" else node.contentDescription?.toString()?.take(240).orEmpty())
                        .put("resource", node.viewIdResourceName.orEmpty()).put("clickable", node.isClickable)
                        .put("editable", node.isEditable && !privateField).put("scrollable", node.isScrollable)
                        .put("enabled", node.isEnabled).put("visible", node.isVisibleToUser)
                        .put("parent", parent).put("checkable", node.isCheckable).put("checked", node.isChecked)
                        .put("selected", node.isSelected).put("focused", node.isFocused).put("long_clickable", node.isLongClickable)
                        .put("bounds", JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom)))
                        .put("actions",JSONArray(node.actionList.map { it.id }))
                    entries.put(item)
                    if (!privateField) {
                        nodes[id] = node
                        signatures[id]=signature(node)
                        if (!leaf) for (i in 0 until node.childCount) {
                            node.getChild(i)?.let { walk(it, depth+1, id) }
                            if (budget.countLimited) break
                        }
                    } else node.recycle()
                }
                walk(root, 0)
                // Never recover an orphan, foreign window or password descendant.
                // Retain all existing refresh / package / signature checks on use.
                if (focus != null) {
                    if (hasEditor && !budget.focusSeen && safeEditorPath(focus, root, target)) {
                        walk(focus, 0, leaf = true)
                        focusRecovered = budget.focusSeen
                    } else if (focus !== root && nodes.values.none { it === focus }) focus.recycle()
                }
                complete("executed", JSONObject().put("package", target).put("snapshot", snapshot).put("nodes", entries)
                    .put("bounds",JSONArray(listOf(frame.left,frame.top,frame.right,frame.bottom)))
                    .put("captured_at_ms", System.currentTimeMillis()).put("expires_in_ms", 10_000).put("limited", budget.countLimited || budget.depthLimited)
                    .put("depth_limited", budget.depthLimited).put("count_limited", budget.countLimited)
                    .put("max_depth_seen", budget.deepest).put("focused_editor", focusId)
                    .put("focus_recovered", focusRecovered))
                return
            }
            val windowId = root.windowId
            root.recycle()
            if (capability == "ui.screenshot") {
                check(Build.VERSION.SDK_INT >= 34) { "window_screenshot_unavailable" }
                val expectedGeneration = generation
                takeScreenshotOfWindow(windowId, mainExecutor, object : TakeScreenshotCallback {
                    override fun onFailure(errorCode: Int) { complete("refused", JSONObject().put("error", "screenshot_unavailable").put("android_code", errorCode)) }
                    override fun onSuccess(result: ScreenshotResult) {
                        try {
                            lease.check(command.getString("epoch"), command.getString("session"), target, SystemClock.elapsedRealtime())
                            check(System.currentTimeMillis() <= command.getLong("expires_at_ms")) { "command_expired" }
                            val currentRoot = foreground(target)
                            val sameWindow = currentRoot.windowId == windowId
                            currentRoot.recycle()
                            check(sameWindow) { "foreground_changed" }
                            check(generation == expectedGeneration) { "foreground_changed" }
                            val original = checkNotNull(Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace))
                            val ratio = minOf(1.0, 1280.0 / maxOf(original.width, original.height))
                            val software = checkNotNull(original.copy(Bitmap.Config.ARGB_8888, false)); original.recycle()
                            val small = Bitmap.createScaledBitmap(software, (software.width*ratio).toInt().coerceAtLeast(1), (software.height*ratio).toInt().coerceAtLeast(1), true)
                            val buffer = ByteArrayOutputStream(); small.compress(Bitmap.CompressFormat.JPEG, 75, buffer)
                            val bytes = buffer.toByteArray()
                            val width = small.width; val height = small.height
                            if (small !== software) small.recycle(); software.recycle()
                            check(bytes.size <= 900_000) { "screenshot_limit" }
                            complete("executed", JSONObject().put("package", target).put("mime_type", "image/jpeg")
                                .put("width", width).put("height", height).put("image_base64", Base64.encodeToString(bytes, Base64.NO_WRAP)))
                        } catch (_: Exception) { complete("refused", JSONObject().put("error", "screenshot_changed_or_unavailable")) }
                        finally { result.hardwareBuffer.close() }
                    }
                })
                return
            }
            fun allowed() {
                lease.check(command.getString("epoch"),command.getString("session"),target,SystemClock.elapsedRealtime());unlocked()
                check(System.currentTimeMillis()<=command.getLong("expires_at_ms")) { "command_expired" }
            }
            val nodeAction=capability !in setOf("ui.back","ui.home","ui.global")
            if(nodeAction) check(args["snapshot"]==snapshot && generation==capturedGeneration &&
                SystemClock.elapsedRealtime()-capturedAt<=10_000 && windowId==observedWindow) { "snapshot_stale" }
            if(capability in setOf("ui.tap","ui.long_press","ui.swipe","ui.drag","ui.pinch","ui.gesture")) {
                val rectangle=if(capability=="ui.gesture") {
                    check(capturedContent==contentGeneration) { "snapshot_stale" };Rect(frame)
                } else bounds(selected(args.getValue("node"),target))
                val other=args["to_node"]?.let {bounds(selected(it,target))}
                val paths=RemoteGestures.paths(capability,rectangle,other,args)
                // Parent/coordinate gestures cannot bypass protected password nodes.
                paths.forEach {path -> val touched=android.graphics.RectF();path.computeBounds(touched,true)
                    touched.inset(-2f,-2f)
                    check(passwordBounds.none {android.graphics.RectF.intersects(touched,android.graphics.RectF(it))}) {"password_field"}
                }
                val duration=when(capability) {"ui.tap"->100L;"ui.long_press"->800L;else->args["duration"]?.toLong() ?: 450L}
                clearSnapshot();RemoteGestures.dispatch(this,paths,duration,::allowed,complete);return
            }
            if(capability in setOf("ui.commit_text","ui.editor_action","ui.select_text")) {
                val result=RemoteInput.execute(this,capability,target,selected(args.getValue("node"),target),args)
                clearSnapshot();complete("executed",result);return
            }
            val accepted = when (capability) {
                "ui.back" -> performGlobalAction(GLOBAL_ACTION_BACK)
                "ui.home" -> performGlobalAction(GLOBAL_ACTION_HOME)
                "ui.global" -> performGlobalAction(when(args.getValue("action")) {
                    "RECENTS"->GLOBAL_ACTION_RECENTS;"NOTIFICATIONS"->GLOBAL_ACTION_NOTIFICATIONS
                    "QUICK_SETTINGS"->GLOBAL_ACTION_QUICK_SETTINGS;"POWER_DIALOG"->GLOBAL_ACTION_POWER_DIALOG
                    "LOCK_SCREEN"->GLOBAL_ACTION_LOCK_SCREEN;else->GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
                })
                else -> {
                    val node = selected(args.getValue("node"),target)
                    when (capability) {
                        "ui.click" -> node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        "ui.text" -> {check(node.isEditable) { "not_editable" };node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, args.getValue("text")) })}
                        "ui.scroll" -> node.performAction(if (args["direction"] == "forward") AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
                        else -> false
                    }
                }
            }
            clearSnapshot()
            complete(if (accepted) "executed" else "refused", JSONObject().put("android_action_accepted", accepted).put("effect_verified",false).put("method","accessibility_action"))
        } catch (error: IllegalStateException) { complete("refused", JSONObject().put("error", error.message?.take(80) ?: "unavailable")) }
        catch (error: IllegalArgumentException) { complete("refused", JSONObject().put("error", error.message?.take(80) ?: "invalid_arguments")) }
        catch (_: Exception) { complete("error", JSONObject().put("error", "android_operation_failed")) }
    }
}
