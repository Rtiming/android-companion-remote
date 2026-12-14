// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.remote_ui

import rtime.mobile.kernel.ActionPlan
import rtime.mobile.kernel.ActionState
import rtime.mobile.kernel.CapabilityKey
import rtime.mobile.kernel.RiskLevel

// Deep Compose and virtual views can put the only editor below 32 levels.
// Keep one slot for verified input focus until the walker encounters it.
internal class SnapshotBudget(private val reserveFocus: Boolean) {
    var depthLimited = false
        private set
    var countLimited = false
        private set
    var deepest = 0
        private set
    var focusSeen = false
        private set
    private var count = 0
    fun accept(depth: Int, focus: Boolean): Boolean {
        if (depth > 96) { depthLimited = true; return false }
        val limit = if (reserveFocus && !focusSeen && !focus) 399 else 400
        if (count >= limit) { countLimited = true; return false }
        count++
        if (focus) focusSeen = true
        deepest = maxOf(deepest, depth)
        return true
    }
}

object RemotePolicy {
    fun invalidatesSnapshot(eventType: Int, eventWindow: Int, observedWindow: Int): Boolean =
        eventType == 32 || (eventType in setOf(8,16,2048,4096,8192) && (eventWindow == -1 || eventWindow == observedWindow))
    // KEEP IN SYNC: deploy/bin/rtime-mobile-control CAPABILITIES; checked by the relay tests.
    val capabilities = setOf("ui.foreground", "ui.windows", "app.list", "ui.snapshot", "ui.screenshot", "ui.click", "ui.tap", "ui.long_press", "ui.swipe", "ui.drag", "ui.pinch", "ui.gesture", "ui.text", "ui.commit_text", "ui.editor_action", "ui.select_text", "ui.scroll", "ui.global", "ui.back", "ui.home", "app.launch")
    val globalActions = setOf("RECENTS", "NOTIFICATIONS", "QUICK_SETTINGS", "DISMISS_SHADE", "POWER_DIALOG", "LOCK_SCREEN")
    val editorActions = setOf("GO", "SEARCH", "SEND", "NEXT", "DONE", "PREVIOUS", "ENTER", "TAB", "ESCAPE", "BACKSPACE", "LEFT", "RIGHT", "UP", "DOWN")
    fun arguments(capability: String, args: Map<String, String>) {
        require(capability in capabilities) { "unsupported_command" }
        val fields = when (capability) {
            "ui.foreground", "ui.windows", "app.list" -> emptySet()
            "ui.click", "ui.tap", "ui.long_press" -> setOf("package", "snapshot", "node")
            "ui.text", "ui.commit_text" -> setOf("package", "snapshot", "node", "text")
            "ui.scroll", "ui.swipe", "ui.pinch" -> setOf("package", "snapshot", "node", "direction")
            "ui.drag" -> setOf("package", "snapshot", "node", "to_node", "duration")
            "ui.gesture" -> setOf("package", "snapshot", "x1", "y1", "x2", "y2", "duration")
            "ui.editor_action" -> setOf("package", "snapshot", "node", "action")
            "ui.select_text" -> setOf("package", "snapshot", "node", "start", "end")
            "ui.global" -> setOf("package", "action")
            else -> setOf("package")
        }
        require(args.keys == fields) { "invalid_arguments" }
        if ("package" in args) require(args.getValue("package").matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))) { "invalid_package" }
        require(args.values.all { it.length <= 4000 && '\u0000' !in it }) { "argument_limit" }
        if ("snapshot" in args) require(args.getValue("snapshot").matches(Regex("[a-f0-9]{32}"))) { "invalid_snapshot" }
        if ("node" in args) require(args.getValue("node").matches(Regex("[0-9]{1,4}"))) { "invalid_node" }
        args["to_node"]?.let { require(it.matches(Regex("[0-9]{1,4}"))) { "invalid_node" } }
        if (capability == "ui.scroll") require(args["direction"] in setOf("forward", "backward")) { "invalid_direction" }
        if (capability == "ui.swipe") require(args["direction"] in setOf("up", "down", "left", "right")) { "invalid_direction" }
        if (capability == "ui.pinch") require(args["direction"] in setOf("in", "out")) { "invalid_direction" }
        if (capability == "ui.global") require(args["action"] in globalActions) { "invalid_action" }
        if (capability == "ui.editor_action") require(args["action"] in editorActions) { "invalid_action" }
        for (key in listOf("x1", "y1", "x2", "y2", "start", "end", "duration")) args[key]?.let {
            require(it.matches(Regex("0|[1-9][0-9]{0,4}"))) { "invalid_number" }
            val value = it.toInt()
            require(value in if (key == "duration") 50..2000 else if (key in setOf("start", "end")) 0..4000 else 0..10000) { "invalid_number" }
        }
        if (capability == "ui.select_text") require(args.getValue("start").toInt() <= args.getValue("end").toInt()) { "invalid_selection" }
    }
    fun action(id: String): ActionPlan = ActionPlan(CapabilityKey("device.remote.ui.action.v1"), RiskLevel.MEDIUM, id).apply {
        transitionTo(ActionState.PLANNED)
        transitionTo(ActionState.PREVIEWED)
        // The relay delivered only an explicitly applied plan; the local lease is checked separately.
        transitionTo(ActionState.APPROVED)
        transitionTo(ActionState.APPLYING)
    }
}

class RemoteLease(val session: String, val packages: Set<String>, val untilElapsed: Long, val allApps: Boolean = false) {
    @Volatile var epoch: String = ""
    @Volatile var closed: Boolean = false
    fun allows(target: String) = allApps || target in packages
    fun check(epoch: String, session: String, target: String?, nowElapsed: Long) {
        check(!closed && nowElapsed < untilElapsed) { "session_closed" }
        check(this.epoch.isNotEmpty() && epoch == this.epoch && session == this.session) { "session_changed" }
        check(target == null || allows(target)) { "package_not_allowed" }
    }
}

enum class Recovery { RETRY, NEW_SESSION, DISABLE }

object RemoteRecovery {
    const val PROBE_BUDGET_MS = 20_000L
    const val STANDBY_PROBE_MS = 5 * 60_000L
    const val SCREEN_WAKE_MS = 45_000L
    const val UNLOCK_POLL_MS = 20_000L
    const val UNLOCK_COOLDOWN_MS = 5 * 60_000L

    fun shouldPollUnlock(allowed: Boolean, interactive: Boolean, locked: Boolean, pending: Boolean) =
        pending || (allowed && interactive && locked)

    fun probeRetryDelay(attempt: Int): Long = if (attempt == 0) 2000L else 4000L

    // attempt为已经失败的请求索引，首次请求为0。
    fun shouldRetryProbe(hasProbe: Boolean, attempt: Int, elapsedMs: Long): Boolean =
        hasProbe && attempt in 0..1 && elapsedMs >= 0 &&
            elapsedMs < PROBE_BUDGET_MS - probeRetryDelay(attempt)

    fun afterFailure(code: Int, reason: String): Recovery = when {
        code == 401 || code == 403 -> Recovery.DISABLE
        code == 409 && reason == "epoch_changed" -> Recovery.NEW_SESSION
        code == 410 -> Recovery.NEW_SESSION
        code >= 500 || code == 408 || code == 429 -> Recovery.RETRY
        else -> Recovery.DISABLE
    }
    fun retryDelay(attempt: Int): Long = minOf(30_000L, 1000L shl attempt.coerceIn(0, 5))
    fun contactFresh(lastSuccess: Long, now: Long): Boolean = lastSuccess > 0 && now >= lastSuccess && now-lastSuccess <= 45_000
    fun controlContact(path: String): Boolean = path in setOf("/v1/device/health","/v1/device/open","/v1/device/poll","/v1/device/result",
        "/v1/device/unlock-poll","/v1/device/unlock-result")
    // An existing service instance is not proof of a running loop: a revived process may skip onStartCommand.
    fun shouldRevive(enabled: Boolean, supervising: Boolean): Boolean = enabled && !supervising
    // After cancellation give the replacement request its full deadline (35 s).
    fun shouldRecover(enabled: Boolean, active: Boolean, ready: Boolean, lastSuccess: Long,
                      lastRecovery: Long, now: Long): Boolean =
        enabled && active && ready && lastSuccess > 0 &&
            !contactFresh(maxOf(lastSuccess, lastRecovery), now)
}
