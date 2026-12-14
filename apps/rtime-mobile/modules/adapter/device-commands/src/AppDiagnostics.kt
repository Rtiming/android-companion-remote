// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.device_commands

/** Only structural diagnostic fields may leave the phone. Never return log messages. */
object AppDiagnostics {
    const val WINDOW_MS = 600_000L
    const val MAX_EVENTS = 12
    const val MAX_FRAMES = 12
    private const val NAME = "[A-Za-z_$][A-Za-z0-9_$]*"
    private val component = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+/(?:\\.)?$NAME(?:\\.$NAME)*")
    // logcat -v epoch: timestamp pid tid priority tag: message
    private val header = Regex("^\\s*([0-9]{10}\\.[0-9]{3,6})\\s+([0-9]{1,8})\\s+[0-9]{1,8}\\s+[EF]\\s+([A-Za-z0-9_.-]{1,80})\\s*: (.*)$")
    private val exception = Regex("^(?:Caused by: |Suppressed: )?((?:$NAME\\.)+$NAME(?:Exception|Error))(?::.*)?$")
    private val frame = Regex("^\\s*at ((?:$NAME\\.)+$NAME)\\((?:[A-Za-z0-9_$.-]{1,100}:[0-9]{1,7}|Native Method|Unknown Source)\\)$")
    private val process = Regex("^Process: ([A-Za-z][A-Za-z0-9_.]*(?::[A-Za-z0-9_.]+)?), PID: ([0-9]{1,8})$")
    data class Event(val atMs: Long, val exception: String, val frames: MutableList<String> = mutableListOf())
    fun components(raw: String): List<String>? {
        if (raw.length > 4096) return null
        if (raw.isBlank() || raw == "null") return emptyList()
        val values = raw.split(':')
        return values.takeIf { it.size <= 16 && it.all { value -> value.length <= 240 && component.matches(value) } }
    }
    fun crashes(raw: String, target: String, stablePids: Set<String>, nowMs: Long): List<Event> {
        DevicePolicy.arguments("device.app_crashes", mapOf("package" to target))
        val events = mutableListOf<Event>()
        val owners = mutableMapOf<String, Boolean>()
        val active = mutableMapOf<String, Event>()
        for (line in raw.lineSequence().take(1200)) {
            val match = header.matchEntire(line.take(4096)) ?: continue
            val (stamp, pid, _, message) = match.destructured
            val millis = (stamp.toDoubleOrNull()?.times(1000))?.toLong() ?: continue
            if (millis < nowMs - WINDOW_MS || millis > nowMs) continue
            val identity = process.matchEntire(message)
            if (message.startsWith("FATAL EXCEPTION:")) { owners.remove(pid); active.remove(pid); continue }
            if (identity != null) {
                owners[pid] = identity.groupValues[2] == pid && (identity.groupValues[1] == target || identity.groupValues[1].startsWith("$target:"))
                active.remove(pid); continue
            }
            if (!(owners[pid] ?: (pid in stablePids))) continue
            val type = exception.matchEntire(message)?.groupValues?.get(1)
            if (type != null) {
                val event = Event(millis, type.take(240)); events.add(event); active[pid] = event
                if (events.size > MAX_EVENTS) events.removeAt(0)
            } else {
                val location = frame.matchEntire(message)?.groupValues?.get(1)
                val event = active[pid]
                if (location != null && event != null && event.frames.size < MAX_FRAMES) event.frames.add(location.take(240))
            }
        }
        return events
    }
}
