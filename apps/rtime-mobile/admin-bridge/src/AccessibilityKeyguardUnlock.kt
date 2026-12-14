// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Point
import android.graphics.Rect
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import rtime.mobile.module.remote_ui.KeypadPolicy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Runs on the supervisor worker. Password digits never enter the ordinary snapshot/action path. */
@Suppress("DEPRECATION")
internal class AccessibilityKeyguardUnlock(
    private val service: ControlAccessibility, private val screen: KeyguardScreen,
) {
    private val method = "accessibility"
    private val systemUi = "com.android.systemui"
    private val display = Point().also {
        service.getSystemService(WindowManager::class.java).defaultDisplay.getRealSize(it)
    }

    private data class Candidate(
        val node: AccessibilityNodeInfo, val key: KeypadPolicy.Key, val parents: List<Int>,
    )
    private data class Group(val container: Int, val path: List<Int>, val pad: KeypadPolicy.Pad)

    private fun gesture(path: Path, duration: Long): Boolean {
        if (!canTouch()) return false
        val done = CountDownLatch(1)
        var completed = false
        val stroke = GestureDescription.StrokeDescription(path, 0, duration)
        val accepted = service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(),
            object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(description: GestureDescription?) { completed = true; done.countDown() }
                override fun onCancelled(description: GestureDescription?) { done.countDown() }
            }, null)
        return accepted && done.await(1200, TimeUnit.MILLISECONDS) && completed
    }

    private fun canTouch() = ControlAccessibility.instance === service &&
        screen.finished(method) == null && screen.interactive() && screen.locked()

    private fun match(node: AccessibilityNodeInfo, index: Int): KeypadPolicy.Key? {
        if (node.packageName?.toString() != systemUi || !node.isVisibleToUser ||
            !node.isEnabled || node.isPassword) return null
        val bounds = Rect().also(node::getBoundsInScreen)
        if (bounds.isEmpty || bounds.left < 0 || bounds.top < 0 ||
            bounds.right > display.x || bounds.bottom > display.y) return null
        val id = node.viewIdResourceName.orEmpty()
        val text = node.text?.toString().orEmpty()
        val description = node.contentDescription?.toString().orEmpty()
        return KeypadPolicy.Key(index, id, text, description,
            listOf(bounds.left, bounds.top, bounds.right, bounds.bottom))
    }

    private fun click(candidate: Candidate): Boolean {
        val (node, original) = candidate
        if (!canTouch() || !node.refresh() || match(node, original.index) != original || !canTouch()) return false
        if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        val (left, top, right, bottom) = original.bounds
        return gesture(Path().apply { moveTo((left + right) / 2f, (top + bottom) / 2f) }, 60)
    }

    private class Scan : AutoCloseable {
        val nodes = mutableListOf<AccessibilityNodeInfo>()
        val candidates = mutableMapOf<Int, Candidate>()
        val named = mutableSetOf<Int>()
        override fun close() { nodes.forEach { it.recycle() } }
    }

    private fun collect(node: AccessibilityNodeInfo, parents: List<Int>, scan: Scan) {
        val index = scan.nodes.size
        scan.nodes.add(node)
        if (node.packageName?.toString() != systemUi || parents.size >= 32 || index >= 1500) return
        val shortId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase().orEmpty()
        if (shortId.contains("pin_pad") || shortId.contains("keyguard_pin") ||
            shortId.contains("pin_view") || shortId.contains("num_pad")) {
            scan.named.add(index)
        }
        match(node, index)?.let { key -> scan.candidates[index] = Candidate(node, key, parents) }
        for (child in 0 until node.childCount) {
            if (scan.nodes.size >= 1500) break
            node.getChild(child)?.let { collect(it, parents + index, scan) }
        }
    }

    private var lastWinCount = 0
    private var lastNodeCount = 0
    private var lastCandCount = 0

    private fun find(scan: Scan, required: Set<Char>): KeypadPolicy.Pad? {
        val windows = service.windows.orEmpty()
        lastWinCount = windows.size.coerceAtMost(99)
        try {
            for (window in windows) window.root?.let { collect(it, emptyList(), scan) }
        } finally { windows.forEach { it.recycle() } }
        lastNodeCount = scan.nodes.size.coerceAtMost(999)
        lastCandCount = scan.candidates.size.coerceAtMost(999)
        // An incomplete traversal cannot establish uniqueness.
        if (scan.nodes.size >= 1500) return null
        val groups = mutableMapOf<Int, MutableList<KeypadPolicy.Key>>()
        val paths = mutableMapOf<Int, List<Int>>()
        for (candidate in scan.candidates.values) {
            candidate.parents.forEachIndexed { depth, index ->
                groups.getOrPut(index) { mutableListOf() }.add(candidate.key)
                paths[index] = candidate.parents.take(depth)
            }
        }
        val pads = groups.mapNotNull { (index, keys) ->
            KeypadPolicy.resolve(keys, required, index in scan.named)?.let { Group(index, paths.getValue(index), it) }
        }
        val enclosing = pads.flatMap { it.path }.toSet()
        return pads.filter { it.container !in enclosing }.singleOrNull()?.pad
    }

    fun execute(pin: String): UnlockOutcome {
        var attempted = false
        val required = pin.toSet()
        try {
            repeat(3) { attempt ->
                screen.finished(method, attempted)?.let { return it }
                if (!canTouch()) return UnlockOutcome("failed", method, "screen_off")
                Scan().use { scan ->
                    find(scan, required)?.let { pad ->
                        for (digit in pin) {
                            screen.finished(method, attempted)?.let { return it }
                            attempted = true
                            if (!click(scan.candidates.getValue(pad.digits.getValue(digit)))) {
                                return screen.finished(method, attempted)
                                    ?: UnlockOutcome("still_locked", method, "accessibility_input_failed")
                            }
                            SystemClock.sleep(140)
                        }
                        SystemClock.sleep(450)
                        screen.finished(method, attempted)?.let { return it }
                        pad.enter?.let { click(scan.candidates.getValue(it)) }
                        screen.waitFor(2500) { screen.interactive() && !screen.locked() }
                        return screen.finished(method, attempted)
                            ?: UnlockOutcome(if (screen.interactive()) "pin_rejected" else "still_locked", method)
                    }
                }
                if (attempt < 2) {
                    gesture(Path().apply {
                        moveTo(display.x * .5f, display.y * .82f)
                        lineTo(display.x * .5f, display.y * .25f)
                    }, 320)
                    SystemClock.sleep(700)
                }
            }
        } catch (_: Exception) {
            return screen.finished(method, attempted)
                ?: UnlockOutcome(if (attempted) "still_locked" else "failed", method, "accessibility_input_failed")
        }
        return UnlockOutcome(
            "keypad_unavailable",
            method,
            "accessibility_keypad_w${lastWinCount}_n${lastNodeCount}_c${lastCandCount}",
        )
    }
}
