// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import org.json.JSONArray
import org.json.JSONObject
import rtime.mobile.module.device_commands.SharedFiles
import rtime.mobile.module.device_commands.mediaTime
import java.io.File
import java.util.Base64

internal object DeviceFileExecutor {
    private val files = SharedFiles(mapOf("recordings" to File("/storage/emulated/0/MIUI/sound_recorder"), "inbox" to File("/storage/emulated/0/Download/Rtime"), "shared" to File("/storage/emulated/0"), "camera" to File("/storage/emulated/0/DCIM/Camera")))
    private fun json(entry: rtime.mobile.module.device_commands.SharedEntry) = JSONObject().put("root", entry.root).put("path", entry.path)
        .put("name", entry.name).put("bytes", entry.bytes).put("modified", entry.modified).put("version", entry.version).put("directory", entry.directory)
        .put("time", mediaTime(entry.name, entry.modified).millis).put("time_source", mediaTime(entry.name, entry.modified).source)
    fun execute(capability: String, args: Map<String, String>): JSONObject {
        if (capability == "files.write") return JSONObject(files.write(args))
        if (capability == "files.recording_copy") {
            val (entry, digest) = files.recordingCopy(args.getValue("path"), args.getValue("version"))
            return json(entry).put("sha256", digest).put("complete", true)
        }
        if (capability == "files.list" || capability == "recording.library") {
            val recordings = capability == "recording.library"
            val root = if (recordings) "recordings" else args.getValue("root")
            val path = if (recordings) "" else args.getValue("path")
            val page = files.list(root, path, args.getValue("offset").toInt(), recordings, args["kind"] ?: "all", args["since"]?.toLong() ?: 0, args["until"]?.toLong() ?: Long.MAX_VALUE)
            return JSONObject().put("items", JSONArray(page.items.map(::json))).put("next", page.next ?: JSONObject.NULL)
                .put("truncated", page.truncated).put("source", "public_shared_storage")
        }
        val root = args.getValue("root"); val path = args.getValue("path"); val version = args.getValue("version")
        files.selected(root, path, version)
        val entry = json(files.entry(root, path))
        if (capability == "files.stat") {
            val digest = SharedFiles.digest(files.selected(root, path, version))
            files.selected(root, path, version)
            return entry.put("sha256", digest)
        }
        if (capability == "files.read") {
            val offset = args.getValue("offset").toLong(); val bytes = files.read(root, path, version, offset)
            entry.put("offset", offset).put("data", Base64.getEncoder().encodeToString(bytes)).put("chunk_sha256", SharedFiles.hash(bytes))
                .put("next", offset+bytes.size).put("eof", offset+bytes.size == entry.getLong("bytes"))
        }
        return entry
    }
    fun open(args: Map<String, String>): ParcelFileDescriptor {
        val root = args.getValue("root"); val path = args.getValue("path"); val version = args.getValue("version")
        val file = files.selected(root, path, version)
        val descriptor = Os.open(file.absolutePath, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW, 0)
        try {
            val stat = Os.fstat(descriptor)
            check(OsConstants.S_ISREG(stat.st_mode) && stat.st_size == file.length()) { "file_changed_relist" }
            files.selected(root, path, version)
            return ParcelFileDescriptor.dup(descriptor)
        } finally { Os.close(descriptor) }
    }
}
