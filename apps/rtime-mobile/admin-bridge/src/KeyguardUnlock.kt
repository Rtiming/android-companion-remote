// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONObject
import rtime.mobile.module.remote_ui.KeypadPolicy
import rtime.mobile.module.remote_ui.RemoteRecovery

internal data class UnlockOutcome(val status: String, val method: String, val error: String? = null)

internal class UnlockBackendUnavailable : Exception()

internal class KeyguardUnlock(private val context: Context) {
    companion object {
        @Volatile private var cooldownUntil = 0L
        fun cooldownActive() = SystemClock.elapsedRealtime() < cooldownUntil
        fun clearCooldown() { cooldownUntil = 0L }
    }

    fun execute(id: String, pin: String, deadline: Long, allowed: () -> Boolean): UnlockOutcome {
        val screen = KeyguardScreen(context, deadline, allowed)
        val shizuku = AdminBackend.enabled(context) && AdminBackend.ready()
        val accessibility = ControlAccessibility.instance
        val method = if (shizuku) "shizuku" else if (accessibility != null) "accessibility" else "none"
        screen.finished(method)?.let { return it }
        if (!KeypadPolicy.validPin(pin)) return UnlockOutcome("failed", "none", "invalid_pin")
        if (cooldownActive()) return UnlockOutcome("disabled", "none", "unlock_cooldown")
        fun accessibilityUnlock() = accessibility?.unlockKeyguard(pin, screen)
            ?: UnlockOutcome("keypad_unavailable", "none", "accessibility_unavailable")
        val shizukuOutcome = if (shizuku) {
            try { AdminBackend.unlock(context, id, pin, deadline, allowed) }
            catch (_: UnlockBackendUnavailable) { UnlockOutcome("fallback_needed", "shizuku", "shizuku_unavailable") }
            catch (_: Exception) {
                // Binder 调用发出后无法确认是否已输过数字，不切换引擎重试。
                screen.finished("shizuku", attempted = true)
                    ?: UnlockOutcome("still_locked", "shizuku", "shizuku_unavailable")
            }
        } else null
        // 仅在 Shizuku 明确确认尚未输入任何数字前（如权限被拒、键盘未就绪或连接失败）才切到无障碍兜底。
        val outcome = when {
            shizukuOutcome == null -> accessibilityUnlock()
            shizukuOutcome.status == "fallback_needed" -> {
                if (accessibility != null) accessibilityUnlock()
                else UnlockOutcome("keypad_unavailable", "shizuku", shizukuOutcome.error)
            }
            else -> shizukuOutcome
        }
        if (outcome.status in setOf("pin_rejected", "still_locked") && screen.locked()) {
            cooldownUntil = SystemClock.elapsedRealtime() + RemoteRecovery.UNLOCK_COOLDOWN_MS
            if (!screen.locked()) clearCooldown()
        }
        return outcome
    }
}

internal class KeyguardScreen(
    private val isInteractive: () -> Boolean,
    private val isLocked: () -> Boolean,
    private val deadline: Long,
    private val allowed: () -> Boolean,
) {
    constructor(context: Context, deadline: Long, allowed: () -> Boolean) : this(
        context.getSystemService(PowerManager::class.java)::isInteractive,
        context.getSystemService(KeyguardManager::class.java)::isKeyguardLocked,
        deadline,
        allowed,
    )
    fun interactive() = isInteractive()
    fun locked() = isLocked()

    fun finished(method: String, attempted: Boolean = false): UnlockOutcome? = when {
        !allowed() -> UnlockOutcome("disabled", method)
        !locked() && interactive() -> UnlockOutcome(if (attempted) "unlocked" else "already_unlocked", method)
        SystemClock.elapsedRealtime() >= deadline ->
            UnlockOutcome(if (attempted) "still_locked" else "expired", method, "unlock_deadline")
        else -> null
    }

    fun waitFor(ms: Long, condition: () -> Boolean): Boolean {
        val until = minOf(deadline, SystemClock.elapsedRealtime() + ms)
        while (allowed()) {
            if (condition()) return true
            val remaining = until - SystemClock.elapsedRealtime()
            if (remaining <= 0) return false
            SystemClock.sleep(minOf(150L, remaining))
        }
        return false
    }
}

/** Only called inside the allowlisted shell-UID transaction. All key arguments are fixed tokens. */
internal class ShellKeyguardUnlock(
    private val deadline: Long,
    private val queryState: () -> Int,
    private val run: (List<String>, Long) -> JSONObject,
    private val runContains: (List<String>, (String) -> Boolean, Long) -> Boolean,
) {
    private val screen = KeyguardScreen(
        isInteractive = { (queryState() and 2) != 0 },
        isLocked = { (queryState() and 4) != 0 },
        deadline = deadline,
        allowed = { (queryState() and 1) != 0 },
    )
    private val method = "shizuku"
    private val bouncerRegex = Regex(
        """m(?:Primary)?BouncerShowing=true|bouncerShowing=true|(?:KeyguardPINView|KeyguardPinBasedInputView|KeyguardSecurityContainer|MiuiKeyguard\w*(?:Pin|Password)\w*)\{\S+\s+V"""
    )

    private fun command(limit: Long, vararg args: String): JSONObject {
        val remaining = minOf(limit, deadline - SystemClock.elapsedRealtime())
        return if (remaining > 0) run(args.toList(), remaining) else JSONObject()
    }

    private fun sendKey(value: String) =
        command(2500, "/system/bin/input", "keyevent", "KEYCODE_" + value)

    private fun classifyInputFailure(res: JSONObject): String {
        if (res.optBoolean("timed_out", false)) return "shizuku_input_timeout"
        val out = res.optString("stdout")
        if (out.contains("INJECT_EVENTS") || out.contains("SecurityException") || out.contains("Permission Denial")) {
            return "shizuku_input_denied"
        }
        val code = res.optInt("exit_code", -1)
        return if (code in 0..255) "shizuku_input_exit_$code" else "shizuku_input_failed"
    }

    private fun bouncer() = listOf(
        listOf("activity", "service", "SystemUIService"), listOf("window"),
    ).any { args ->
        val remaining = minOf(1500L, deadline - SystemClock.elapsedRealtime())
        remaining > 0 && runContains(
            listOf("/system/bin/dumpsys", "-t", "2") + args,
            bouncerRegex::containsMatchIn,
            remaining,
        )
    }

    fun execute(pin: String): UnlockOutcome {
        var entered = 0
        try {
            screen.finished(method)?.let { return it }
            if (!screen.interactive()) {
                sendKey("WAKEUP")
                screen.waitFor(2500, screen::interactive)
            }
            screen.finished(method)?.let { return it }
            if (!screen.interactive()) return UnlockOutcome("failed", method, "screen_off")
            command(1000, "/system/bin/wm", "dismiss-keyguard")
            var visible = screen.waitFor(1800) { !screen.locked() || bouncer() }
            screen.finished(method)?.let { return it }
            if (!visible && screen.interactive()) {
                val size = Regex("(?:Physical|Override) size: ([0-9]{2,5})x([0-9]{2,5})")
                    .findAll(command(800, "/system/bin/wm", "size").optString("stdout")).lastOrNull()
                val width = size?.groupValues?.get(1)?.toInt() ?: 1080
                val height = size?.groupValues?.get(2)?.toInt() ?: 2400
                screen.finished(method)?.let { return it }
                if (!screen.interactive()) return UnlockOutcome("failed", method, "screen_off")
                val x = (width / 2).toString()
                command(1800, "/system/bin/input", "swipe", x, (height * 3 / 4).toString(), x, (height / 4).toString(), "320")
                visible = screen.waitFor(1800) { !screen.locked() || bouncer() }
            }
            screen.finished(method)?.let { return it }
            if (!visible || !screen.interactive()) {
                return if (!screen.interactive()) UnlockOutcome("failed", method, "screen_off")
                else UnlockOutcome("fallback_needed", method, "shizuku_keypad_unavailable")
            }
            for (digit in pin) {
                screen.finished(method, attempted = entered > 0)?.let { return it }
                if (!screen.interactive() || !screen.locked()) {
                    return screen.finished(method, attempted = entered > 0)
                        ?: UnlockOutcome(if (entered > 0) "still_locked" else "fallback_needed", method, "shizuku_state_changed")
                }
                val res = sendKey(digit.toString())
                if (res.optInt("exit_code", -1) != 0) {
                    val reason = classifyInputFailure(res)
                    // 仅当第0位明确以非零退出（未超时）才确认零按键注入，安全回退无障碍引擎。
                    val canFallback = entered == 0 && !res.optBoolean("timed_out", false) && res.has("exit_code") && !res.isNull("exit_code")
                    return screen.finished(method, attempted = entered > 0)
                        ?: UnlockOutcome(if (canFallback) "fallback_needed" else "still_locked", method, reason)
                }
                entered++
                SystemClock.sleep(80)
            }
            SystemClock.sleep(450)
            screen.finished(method, attempted = true)?.let { return it }
            if (screen.interactive() && screen.locked()) sendKey("ENTER")
            screen.waitFor(2500) { screen.interactive() && !screen.locked() }
            return screen.finished(method, attempted = true)
                ?: UnlockOutcome(if (screen.interactive()) "pin_rejected" else "still_locked", method)
        } catch (error: Exception) {
            val tag = error.javaClass.simpleName.lowercase().replace(Regex("[^a-z0-9]"), "").take(20).ifEmpty { "err" }
            return screen.finished(method, attempted = entered > 0)
                ?: UnlockOutcome(if (entered > 0) "still_locked" else "fallback_needed", method,
                    if (entered > 0) "shizuku_mid_$tag" else "shizuku_pre_$tag")
        }
    }
}
