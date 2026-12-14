// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.device_commands

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64

data class SharedEntry(val root: String, val path: String, val name: String, val bytes: Long, val modified: Long, val version: String, val directory: Boolean)
data class SharedPage(val items: List<SharedEntry>, val next: Int?, val truncated: Boolean)

/** Public storage only. A resource version freezes selection, not just a display row. */
class SharedFiles(private val roots: Map<String, File>) {
    companion object {
        val audio = setOf("aac", "flac", "m4a", "mp3", "mp4", "ogg", "opus", "wav", "webm")
        fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        fun digest(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input -> val buffer = ByteArray(262144); while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
    fun resolve(root: String, relative: String, directory: Boolean = false): File {
        DevicePolicy.path(relative, directory, root == "shared")
        val base = requireNotNull(roots[root]) { "root_not_allowed" }
        check(base.isDirectory && !Files.isSymbolicLink(base.toPath())) { "root_unavailable" }
        var current = base
        if (relative.isNotEmpty()) for (part in relative.split('/')) {
            current = File(current, part)
            check(!Files.isSymbolicLink(current.toPath())) { "symlink_not_allowed" }
        }
        check(current.canonicalPath == base.canonicalPath || current.canonicalPath.startsWith(base.canonicalPath + File.separator)) { "path_outside_root" }
        check(if (directory) current.isDirectory else current.isFile) { "file_unavailable" }
        return current
    }
    fun entry(root: String, relative: String): SharedEntry {
        val file = resolve(root, relative, File(roots.getValue(root), relative).isDirectory)
        val modified = file.lastModified(); val size = if (file.isDirectory) 0L else file.length()
        return SharedEntry(root, relative, file.name, size, modified, hash("$root\u0000$relative\u0000$size\u0000$modified".toByteArray()), file.isDirectory)
    }
    fun selected(root: String, relative: String, version: String): File {
        val file = resolve(root, relative)
        check(entry(root, relative).version == version) { "file_changed_relist" }
        check(file.length() in 1..2L*1024*1024*1024) { "file_size_limit" }
        return file
    }
    fun list(root: String, relative: String, offset: Int, recordings: Boolean, kind: String = "all", since: Long = 0, until: Long = Long.MAX_VALUE): SharedPage {
        require(offset in 0..DevicePolicy.LIST_LIMIT)
        val base = resolve(root, relative, true)
        val found = mutableListOf<SharedEntry>(); var visited = 0; var truncated = false
        fun scan(directory: File, depth: Int) {
            val children = directory.listFiles() ?: error("directory_unreadable")
            for (file in children.sortedBy { it.name }) {
                if (++visited > DevicePolicy.LIST_LIMIT) { truncated = true; return }
                if ((root != "shared" && file.name.startsWith('.')) || Files.isSymbolicLink(file.toPath())) continue
                val path = file.relativeTo(roots.getValue(root)).invariantSeparatorsPath
                if (recordings && file.isDirectory) { if (depth < 4) scan(file, depth+1) else truncated = true }
                else if (!recordings || file.isFile && file.length() > 0 && file.extension.lowercase() in audio) {
                    val extension = file.extension.lowercase()
                    val accepted = when (kind) {
                        "images" -> extension in setOf("jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "dng", "avif")
                        "audio" -> extension in audio
                        "video" -> extension in setOf("mp4", "mov", "mkv", "webm", "3gp", "m4v")
                        else -> true
                    }
                    val time = mediaTime(file.name, file.lastModified()).millis
                    if (accepted && (kind == "all" || file.isFile) && time >= since && time < until) found.add(entry(root, path))
                }
            }
        }
        scan(base, 0)
        val sorted = found.sortedWith(compareByDescending<SharedEntry> { it.modified }.thenBy { it.path })
        val page = sorted.drop(offset).take(100)
        return SharedPage(page, (offset+page.size).takeIf { it < sorted.size }, truncated)
    }
    fun read(root: String, path: String, version: String, offset: Long): ByteArray {
        val file = selected(root, path, version); require(offset in 0..file.length()) { "invalid_offset" }
        val bytes = ByteArray(minOf(DevicePolicy.READ_CHUNK.toLong(), file.length()-offset).toInt())
        RandomAccessFile(file, "r").use { it.seek(offset); it.readFully(bytes) }
        selected(root, path, version)
        return bytes
    }
    /** Explicit staging from our inbox into our own recording subdirectory. Never overwrites. */
    @Synchronized fun recordingCopy(path: String, version: String): Pair<SharedEntry, String> {
        val source = selected("inbox", path, version)
        check(source.length() <= DevicePolicy.MAX_WRITE && source.extension.lowercase() in audio) { "audio_size_or_type" }
        val root = resolve("recordings", "", true)
        var directory = root
        for (part in listOf("app_rec", "Rtime")) {
            directory = File(directory, part)
            check(!Files.isSymbolicLink(directory.toPath()) && (directory.isDirectory || directory.mkdir())) { "recording_directory_unavailable" }
        }
        resolve("recordings", "app_rec/Rtime", true)
        check(directory.listFiles().orEmpty().count { it.name.startsWith(".stage-") } < 4) { "staging_limit" }
        val temporary = Files.createTempFile(directory.toPath(), ".stage-", ".part").toFile()
        try {
            FileOutputStream(temporary).use { output -> source.inputStream().use { input ->
                val buffer = ByteArray(DevicePolicy.CHUNK); var bytes = 0L
                while (true) { val count = input.read(buffer); if (count < 0) break
                    bytes += count; check(bytes <= DevicePolicy.MAX_WRITE) { "file_size_limit" }; output.write(buffer, 0, count) }
                output.fd.sync()
            } }
            selected("inbox", path, version)
            val hash = digest(temporary)
            check(temporary.length() == source.length() && hash == digest(source)) { "file_changed_relist" }
            selected("inbox", path, version)
            val relative = "app_rec/Rtime/rtime-copy-$hash.${source.extension.lowercase()}"
            val target = File(root, relative)
            check(!Files.isSymbolicLink(target.toPath())) { "symlink_not_allowed" }
            if (target.exists()) check(target.isFile && target.length() == temporary.length() && digest(target) == hash) { "destination_conflict" }
            else Files.move(temporary.toPath(), target.toPath())
            check(digest(target) == hash) { "file_publish_incomplete" }
            return entry("recordings", relative) to hash
        } finally { temporary.delete() }
    }
    @Synchronized fun write(args: Map<String, String>): Map<String, Any> {
        DevicePolicy.arguments("files.write", args)
        val base = roots.getValue("inbox")
        check(base.isDirectory || base.mkdirs()) { "inbox_unavailable" }
        resolve("inbox", "", true)
        val staging = File(base, ".incoming")
        check(!Files.isSymbolicLink(staging.toPath()) && (staging.isDirectory || staging.mkdir())) { "staging_unavailable" }
        val id = args.getValue("transfer"); val name = args.getValue("path"); val size = args.getValue("bytes").toLong()
        val expected = args.getValue("sha256"); val offset = args.getValue("offset").toLong()
        val bytes = Base64.getDecoder().decode(args.getValue("data")); require(bytes.size <= DevicePolicy.CHUNK && offset+bytes.size <= size) { "invalid_chunk" }
        val meta = File(staging, "$id.meta"); val part = File(staging, "$id.part")
        check(!Files.isSymbolicLink(meta.toPath()) && !Files.isSymbolicLink(part.toPath())) { "symlink_not_allowed" }
        val contract = "$name\n$size\n$expected"
        val target = File(base, name)
        if (!meta.exists()) {
            check(!target.exists()) { "destination_exists" }
            val journals = staging.listFiles().orEmpty().filter { it.extension == "meta" }
            val completed = journals.filter { journal -> runCatching {
                val fields = journal.readLines(); val published = File(base, fields[0])
                fields.size == 3 && published.isFile && published.length() == fields[1].toLong()
            }.getOrDefault(false) }
            check(journals.size-completed.size < 4) { "transfer_limit" }
            completed.sortedBy { it.lastModified() }.dropLast(63).forEach { it.delete() }
            check(offset == 0L && bytes.isNotEmpty()) { "transfer_not_started" }
            Files.write(meta.toPath(), contract.toByteArray(), java.nio.file.StandardOpenOption.CREATE_NEW)
        } else check(meta.readText() == contract) { "transfer_conflict" }
        if (target.exists()) {
            check(!Files.isSymbolicLink(target.toPath()) && target.isFile && target.length() == size && digest(target) == expected) { "destination_conflict" }
            return mapOf("transfer" to id, "offset" to size, "complete" to true, "sha256" to expected)
        }
        val position = if (part.exists()) part.length() else 0L
        if (bytes.isNotEmpty()) {
            require(offset <= position) { "offset_gap" }
            if (offset < position) {
                check(offset+bytes.size <= position) { "partial_chunk_conflict" }
                RandomAccessFile(part, "r").use { it.seek(offset); val old = ByteArray(bytes.size); it.readFully(old); check(old.contentEquals(bytes)) { "chunk_conflict" } }
            } else FileOutputStream(part, true).use { it.write(bytes); it.fd.sync() }
        }
        val now = if (part.exists()) part.length() else 0L
        if (now == size) {
            check(digest(part) == expected) { "file_digest_mismatch" }
            // CREATE_NEW protects existing owner files. Only report publication after fsync/hash.
            Files.newOutputStream(target.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW).use { out -> part.inputStream().use { it.copyTo(out) } }
            RandomAccessFile(target, "rw").use { it.fd.sync() }
            check(target.length() == size && digest(target) == expected) { "file_publish_incomplete" }
            part.delete()
        }
        return mapOf("transfer" to id, "offset" to now, "complete" to (now == size), "sha256" to if (now == size) expected else "")
    }
}
