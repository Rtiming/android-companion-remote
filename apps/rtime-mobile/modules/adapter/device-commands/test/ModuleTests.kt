// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.device_commands

import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.time.Instant
import java.time.ZoneId

fun moduleTests() {
    fun refused(block: () -> Unit) { check(runCatching(block).isFailure) }
    for (capability in listOf("device.app_info", "device.app_crashes")) {
        DevicePolicy.arguments(capability, mapOf("package" to "com.miui.passwords"))
        for (pkg in listOf("--help", "com.app;id", "com.app\n", "com." + "a".repeat(241))) refused { DevicePolicy.arguments(capability, mapOf("package" to pkg)) }
        refused { DevicePolicy.arguments(capability, mapOf("package" to "com.app", "shell" to "id")) }
    }
    refused { DevicePolicy.arguments("device.auth_status", mapOf("package" to "com.app")) }
    check(AppDiagnostics.components("com.miui.passwords/.Service") == listOf("com.miui.passwords/.Service"))
    check(AppDiagnostics.components("com.app/com.app.Service:org.app/.Service")?.size == 2)
    check(AppDiagnostics.components("null")!!.isEmpty())
    check(AppDiagnostics.components("https://private.invalid?token=secret") == null)
    val now = 1_792_500_100_000L
    fun log(text: String, pid: String = "42", time: Long = now-1000) = "${time/1000}.${(time%1000).toString().padStart(3,'0')} $pid 42 E AndroidRuntime: $text"
    val crash = listOf(
        log("FATAL EXCEPTION: main"), log("Process: com.miui.passwords, PID: 42"),
        log("java.lang.NullPointerException: owner@example.invalid https://private.invalid token=secret"),
        log("\tat com.miui.passwords.Provider.getCredential(Provider.kt:12)"),
        log("\tat https://private.invalid/token=secret"),
        log("Process: com.unrelated.app, PID: 42"), log("java.lang.IllegalArgumentException: unrelated"),
        log("java.lang.IllegalStateException: old", "43", now-600001),
        log("java.lang.IllegalStateException: future", "43", now+1)
    ).joinToString("\n")
    val events = AppDiagnostics.crashes(crash, "com.miui.passwords", emptySet(), now)
    check(events.size == 1 && events.single().exception == "java.lang.NullPointerException")
    check(events.single().frames == listOf("com.miui.passwords.Provider.getCredential"))
    check(!events.toString().contains("secret") && !events.toString().contains("example.invalid"))
    val handled = log("java.lang.ClassCastException: private", "53")
    check(AppDiagnostics.crashes(handled, "com.miui.passwords", emptySet(), now).isEmpty())
    check(AppDiagnostics.crashes(handled, "com.miui.passwords", setOf("53"), now).size == 1)
    val bounded = (1..40).flatMap { listOf(log("java.lang.IllegalStateException: secret", "53")) + (1..30).map { log("\tat com.app.Safe.call(Source.java:9)", "53") } }.joinToString("\n")
    check(AppDiagnostics.crashes(bounded, "com.miui.passwords", setOf("53"), now).let { it.size == 12 && it.all { row -> row.frames.size <= 12 } })
    for (path in listOf("/data/data", "../escape", "a/../b", "a//b", "a\\b", ".secret", "a\nb")) refused { DevicePolicy.path(path) }
    val temp = Files.createTempDirectory("device-command-test").toFile()
    try {
        val public = File(temp, "shared").apply { mkdir() }
        val camera = File(public, "DCIM/Camera").apply { mkdirs() }
        val publicFiles = SharedFiles(mapOf("shared" to public, "camera" to camera))
        val capture = File(camera, "IMG_20260426_145515.jpg").apply { writeText("original"); setLastModified(1) }
        File(camera, "IMG_20260502_000000.jpg").writeText("outside")
        File(camera, "IMG_20260426_145515.txt").writeText("not an image")
        val begin = Instant.parse("2026-04-26T00:00:00Z").toEpochMilli()
        val end = Instant.parse("2026-05-02T00:00:00Z").toEpochMilli()
        check(mediaTime(capture.name, 1, ZoneId.of("Asia/Shanghai")).millis == Instant.parse("2026-04-26T06:55:15Z").toEpochMilli())
        check(mediaTime("IMG_20260230_145515.jpg", 123).source == "mtime_not_capture_time")
        check(mediaTime("saved-wechat.jpg", 123).millis == 123L)
        val zone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"))
            val images = publicFiles.list("shared", "DCIM/Camera", 0, false, "images", begin, end)
            check(images.items.map { it.name } == listOf(capture.name))
        } finally { java.util.TimeZone.setDefault(zone) }
        File(public, ".owner-file").writeText("visible on explicit shared root")
        check(publicFiles.resolve("shared", ".owner-file").isFile)
        refused { publicFiles.resolve("shared", "../outside") }
        Files.createSymbolicLink(File(public, "escape").toPath(), temp.toPath())
        refused { publicFiles.resolve("shared", "escape/shared/.owner-file") }
        for (index in 1..5100) File(camera, "f$index.jpg").writeText("")
        val large = publicFiles.list("camera", "", 5000, false)
        check(!large.truncated && large.items.isNotEmpty())
        val scope = mapOf("package" to "site.rtime.mobile.control", "root" to "shared", "path" to "DCIM/Camera", "offset" to "0", "kind" to "images", "since" to begin.toString(), "until" to end.toString())
        DevicePolicy.arguments("files.list", scope)
        refused { DevicePolicy.arguments("files.list", scope + ("until" to begin.toString())) }
        refused { DevicePolicy.arguments("files.list", scope + ("kind" to "shell")) }
        refused { DevicePolicy.arguments("files.list", scope + ("path" to "DCIM/../private")) }
        refused { DevicePolicy.arguments("files.list", scope - "until") }
        check(SharedFiles.digest(capture) == SharedFiles.hash("original".toByteArray()))
        val roots = mapOf("recordings" to File(temp, "recordings").apply { mkdir() }, "inbox" to File(temp, "inbox").apply { mkdir() })
        val files = SharedFiles(roots)
        val audio = File(roots.getValue("recordings"), "sample.mp3").apply { writeText("first") }
        File(roots.getValue("recordings"), "ignore.txt").writeText("private")
        val page = files.list("recordings", "", 0, true); check(page.items.size == 1)
        val selected = page.items.single()
        check(String(files.read("recordings", selected.path, selected.version, 0)) == "first")
        audio.writeText("changed-longer")
        refused { files.read("recordings", selected.path, selected.version, 0) }
        Files.createSymbolicLink(File(roots.getValue("recordings"), "link.mp3").toPath(), audio.toPath())
        refused { files.resolve("recordings", "link.mp3") }
        val bytes = ByteArray(70000) { (it%211).toByte() }
        val args = mapOf("package" to "site.rtime.mobile.control", "path" to "roundtrip.bin", "transfer" to "a".repeat(32), "sha256" to SharedFiles.hash(bytes), "bytes" to bytes.size.toString())
        fun chunk(offset: Int, value: ByteArray) = args + mapOf("offset" to offset.toString(), "data" to Base64.getEncoder().encodeToString(value))
        val first = chunk(0, bytes.take(65536).toByteArray())
        check(files.write(first)["offset"] == 65536L)
        check(files.write(first)["offset"] == 65536L)
        refused { files.write(chunk(1, byteArrayOf(99))) }
        refused { files.write(chunk(66000, byteArrayOf(99))) }
        check(files.write(chunk(65536, bytes.drop(65536).toByteArray()))["complete"] == true)
        check(files.write(chunk(0, byteArrayOf()))["complete"] == true)
        refused { files.write(first + ("transfer" to "b".repeat(32))) }
        check(File(roots.getValue("inbox"), "roundtrip.bin").readBytes().contentEquals(bytes))
        refused { files.recordingCopy("roundtrip.bin", files.entry("inbox", "roundtrip.bin").version) }
        val sample = File(roots.getValue("inbox"), "sample.wav").apply { writeBytes(bytes) }
        val version = files.entry("inbox", "sample.wav").version
        val (copied, sha) = files.recordingCopy("sample.wav", version)
        check(copied.path == "app_rec/Rtime/rtime-copy-$sha.wav")
        check(files.resolve("recordings", copied.path).readBytes().contentEquals(bytes))
        check(sample.readBytes().contentEquals(bytes))
        val originalModified = copied.modified
        check(files.recordingCopy("sample.wav", version).first.modified == originalModified)
        files.resolve("recordings", copied.path).writeText("preexisting conflict")
        refused { files.recordingCopy("sample.wav", version) }
        check(files.resolve("recordings", copied.path).readText() == "preexisting conflict")
        sample.appendText("changed")
        refused { files.recordingCopy("sample.wav", version) }
        val owned = File(roots.getValue("recordings"), "app_rec/Rtime")
        check(owned.listFiles()!!.none { it.name.startsWith(".stage-") })
        owned.deleteRecursively()
        Files.createSymbolicLink(owned.toPath(), roots.getValue("inbox").toPath())
        refused { files.recordingCopy("sample.wav", files.entry("inbox", "sample.wav").version) }
        DevicePolicy.arguments("files.recording_copy", mapOf("package" to "site.rtime.mobile.control", "root" to "inbox", "path" to "sample.wav", "version" to version))
        refused { DevicePolicy.arguments("files.recording_copy", mapOf("package" to "site.rtime.mobile.control", "root" to "recordings", "path" to "sample.wav", "version" to version)) }
        DevicePolicy.arguments("photos.status", mapOf("package" to "site.rtime.mobile.control"))
        DevicePolicy.arguments("photos.cancel", mapOf("package" to "site.rtime.mobile.control"))
        DevicePolicy.arguments("photos.configure", mapOf("package" to "site.rtime.mobile.control", "endpoint" to "https://photos.example.com", "token" to "12345678abcd", "device_id" to "xiaomi-15"))
        refused { DevicePolicy.arguments("photos.configure", mapOf("package" to "site.rtime.mobile.control", "endpoint" to "http://photos.example.com", "token" to "12345678abcd", "device_id" to "xiaomi-15")) }
        DevicePolicy.arguments("photos.sync", mapOf("package" to "site.rtime.mobile.control", "folders" to "DCIM/Camera,Pictures/Gallery/owner/证件照", "kind" to "images", "limit" to "50", "since" to "0"))
        refused { DevicePolicy.arguments("photos.sync", mapOf("package" to "site.rtime.mobile.control", "folders" to "DCIM/.globalTrash", "kind" to "all", "limit" to "0", "since" to "0")) }
        refused { DevicePolicy.arguments("photos.sync", mapOf("package" to "site.rtime.mobile.control", "folders" to "MIUI/Gallery/cloud/secretAlbum", "kind" to "all", "limit" to "0", "since" to "0")) }
    } finally { temp.deleteRecursively() }
}
