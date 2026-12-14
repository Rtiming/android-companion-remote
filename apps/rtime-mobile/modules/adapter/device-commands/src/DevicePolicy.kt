// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.device_commands

object DevicePolicy {
    // KEEP IN SYNC: deploy/bin/rtime-mobile-control CAPABILITIES and device_arguments; tests compare.
    val capabilities = setOf(
        "device.diagnostics", "device.logs", "device.app_info", "device.auth_status", "device.app_crashes",
        "files.list", "files.stat", "files.read", "files.write", "files.recording_copy",
        "recording.library", "recording.queue", "recording.upload", "recording.pause", "recording.retry", "recording.check",
        "photos.configure", "photos.sync", "photos.status", "photos.cancel"
    )
    val screenOffCapabilities = capabilities
    val queries = setOf(
        "device.diagnostics", "device.logs", "device.app_info", "device.auth_status", "device.app_crashes",
        "files.list", "files.stat", "files.read",
        "recording.library", "recording.queue",
        "photos.status"
    )
    const val CHUNK = 65_536
    const val READ_CHUNK = 262_144
    const val LIST_LIMIT = 20_000
    const val MAX_WRITE = 16L * 1024 * 1024
    fun path(value: String, empty: Boolean = false, hidden: Boolean = false) {
        require(value.length <= 1024 && (empty && value.isEmpty() || value.isNotEmpty() && value.split('/').all { it.isNotBlank() && it != "." && it != ".." && (hidden || !it.startsWith('.')) && it.none { c -> c == '\\' || c.code < 32 || c.code == 127 } })) { "invalid_file_path" }
    }
    fun photoFolder(value: String) {
        path(value, false, false)
        val lowered = value.lowercase()
        require(!lowered.contains("secretalbum") && !lowered.contains(".globalt") && !lowered.contains(".thumb")) { "photo_folder_forbidden" }
    }
    fun arguments(capability: String, args: Map<String, String>) {
        require(capability in capabilities) { "unsupported_device_command" }
        val extra = when (capability) {
            "files.list" -> setOf("root", "path", "offset")
            "recording.library" -> setOf("offset")
            "files.stat", "recording.upload", "files.recording_copy" -> setOf("root", "path", "version")
            "files.read" -> setOf("root", "path", "version", "offset")
            "files.write" -> setOf("path", "transfer", "sha256", "bytes", "offset", "data")
            "photos.configure" -> setOf("endpoint", "token", "device_id")
            "photos.sync" -> setOf("folders", "kind", "limit", "since")
            else -> emptySet()
        }
        val filters = setOf("kind", "since", "until")
        require(args.keys == extra + "package" || capability == "files.list" && args.keys == extra + "package" + filters) { "invalid_arguments" }
        if (capability in setOf("device.app_info", "device.app_crashes")) {
            require(args.getValue("package").length <= 240 && args.getValue("package").matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))) { "invalid_package" }
        } else require(args["package"] == if (capability.startsWith("recording.")) "site.rtime.mobile" else "site.rtime.mobile.control") { "package_not_allowed" }
        args["root"]?.let { require(it in setOf("recordings", "inbox", "shared", "camera")) { "root_not_allowed" } }
        if (capability == "recording.upload") require(args["root"] == "recordings") { "root_not_allowed" }
        if (capability == "files.recording_copy") require(args["root"] == "inbox") { "root_not_allowed" }
        args["path"]?.let { path(it, capability == "files.list", args["root"] == "shared") }
        args["version"]?.let { require(it.matches(Regex("[a-f0-9]{64}"))) { "invalid_file_version" } }
        args["offset"]?.let { require(it.matches(Regex("0|[1-9][0-9]{0,10}")) && it.toLong() <= 2L*1024*1024*1024) { "invalid_offset" } }
        if (capability in setOf("files.list", "recording.library")) require(args.getValue("offset").toLong() <= LIST_LIMIT) { "invalid_offset" }
        if (capability == "files.list" && "kind" in args) {
            require(args["kind"] in setOf("all", "images", "audio", "video")) { "invalid_kind" }
            for (key in listOf("since", "until")) require(args.getValue(key).matches(Regex("0|[1-9][0-9]{0,14}"))) { "invalid_time" }
            require(args.getValue("since").toLong() < args.getValue("until").toLong()) { "invalid_time_window" }
        }
        if (capability == "files.write") {
            require(!args.getValue("path").contains('/') && args.getValue("path").toByteArray().size <= 180) { "invalid_file_path" }
            require(args.getValue("transfer").matches(Regex("[a-f0-9]{32}")) && args.getValue("sha256").matches(Regex("[a-f0-9]{64}"))) { "invalid_transfer" }
            require(args.getValue("bytes").toLongOrNull() in 1..MAX_WRITE) { "invalid_size" }
            require(args.getValue("data").length <= 87_384 && args.getValue("data").matches(Regex("[A-Za-z0-9+/]*={0,2}"))) { "invalid_chunk" }
        }
        if (capability == "photos.configure") {
            val endpoint = args.getValue("endpoint")
            val token = args.getValue("token")
            val deviceId = args.getValue("device_id")
            require(endpoint.startsWith("https://") && endpoint.length in 12..256 && endpoint.none { it.isWhitespace() || it.code < 32 }) { "invalid_endpoint" }
            require(token.length in 8..256 && token.none { it == '\r' || it == '\n' }) { "invalid_token" }
            require(deviceId.matches(Regex("[A-Za-z0-9._-]{1,64}"))) { "invalid_device_id" }
        }
        if (capability == "photos.sync") {
            val raw = args.getValue("folders")
            require(raw.length in 1..2048) { "invalid_folders" }
            val parts = raw.split(',').map { it.trim() }
            require(parts.size in 1..32 && parts.all { it.isNotEmpty() }) { "invalid_folders" }
            for (folder in parts) photoFolder(folder)
            require(args.getValue("kind") in setOf("all", "images")) { "invalid_kind" }
            require(args.getValue("limit").matches(Regex("0|[1-9][0-9]{0,5}"))) { "invalid_limit" }
            require(args.getValue("since").matches(Regex("0|[1-9][0-9]{0,14}"))) { "invalid_time" }
        }
    }
}
