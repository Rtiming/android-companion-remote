// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.device_commands

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

data class MediaTime(val millis: Long, val source: String)

/** Filename capture times use the phone zone; modified times remain explicit fallbacks. */
fun mediaTime(name: String, modified: Long, zone: ZoneId = ZoneId.systemDefault()): MediaTime {
    val match = Regex("(?:IMG|VID)_(\\d{8}_\\d{6})(?:[_.].*)?").matchEntire(name)
    if (match != null) runCatching {
        val formatter = DateTimeFormatter.ofPattern("uuuuMMdd_HHmmss").withResolverStyle(ResolverStyle.STRICT)
        return MediaTime(LocalDateTime.parse(match.groupValues[1], formatter).atZone(zone).toInstant().toEpochMilli(), "filename")
    }
    return MediaTime(modified, "mtime_not_capture_time")
}
