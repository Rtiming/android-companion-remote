// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import rtime.mobile.module.app_update.UpdateCandidate
import rtime.mobile.module.app_update.SilentInstallPolicy
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** UID 2000 only. APK bytes arrive as a read-only regular descriptor, never a public pathname. */
object ShellUpdateInstaller {
    fun install(ownerUid: Int, fields: JSONObject, descriptor: ParcelFileDescriptor): JSONObject {
        val expected = setOf("package", "code", "version", "bytes", "sha256")
        require(fields.keys().asSequence().toSet() == expected) { "invalid_install_arguments" }
        val candidate = UpdateCandidate(fields.getString("package"), fields.getLong("code"),
            fields.getString("version"), fields.getLong("bytes"), fields.getString("sha256"))
        val argv = SilentInstallPolicy.argv(candidate, ownerUid)
        val stat = Os.fstat(descriptor.fileDescriptor)
        check(OsConstants.S_ISREG(stat.st_mode) && stat.st_size == candidate.bytes &&
            Os.fcntlInt(descriptor.fileDescriptor, OsConstants.F_GETFL, 0) and OsConstants.O_ACCMODE == OsConstants.O_RDONLY) { "invalid_install_descriptor" }
        val input = ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        input.use {
            val digest = MessageDigest.getInstance("SHA-256"); var size = 0L; val chunk = ByteArray(32_768)
            while (true) {
                val count = input.read(chunk); if (count < 0) break
                size += count; check(size <= candidate.bytes) { "apk_integrity_mismatch" }; digest.update(chunk, 0, count)
            }
            check(size == candidate.bytes && digest.digest().joinToString("") { "%02x".format(it) } == candidate.sha256) { "apk_integrity_mismatch" }
            Os.lseek(descriptor.fileDescriptor, 0, OsConstants.SEEK_SET)
            val process = ProcessBuilder(argv).redirectErrorStream(true).start()
            val workers = Executors.newFixedThreadPool(2)
            val limited = AtomicBoolean(false)
            val output = workers.submit<String> {
                process.inputStream.use { source ->
                    val bytes = ByteArrayOutputStream(); val buffer = ByteArray(4096)
                    while (true) {
                        val count = source.read(buffer); if (count < 0) break
                        if (bytes.size()+count > 8192) { limited.set(true); process.destroyForcibly(); break }
                        bytes.write(buffer, 0, count)
                    }
                    bytes.toString("UTF-8")
                }
            }
            val writing = workers.submit<Boolean> {
                process.outputStream.use { sink -> input.copyTo(sink) == candidate.bytes }
            }
            try {
                val finished = process.waitFor(60, TimeUnit.SECONDS)
                if (!finished) process.destroyForcibly()
                val body = runCatching { output.get(1, TimeUnit.SECONDS) }.getOrDefault("")
                val streamed = runCatching { writing.get(1, TimeUnit.SECONDS) }.getOrDefault(false)
                val state = SilentInstallPolicy.outcome(finished, if (finished) process.exitValue() else null, body, streamed, limited.get())
                // Only a bounded platform error code, no installer prose or local paths, crosses the bridge.
                val reason = Regex("Failure \\[(INSTALL_[A-Z0-9_]+)").find(body)?.groupValues?.get(1)?.lowercase() ?: "silent_install_failed"
                return JSONObject().put("state", state).put("backend", "shizuku").put("uid", android.os.Process.myUid())
                    .put("error", if (state == "failed") reason else "")
            } finally { process.destroyForcibly(); workers.shutdownNow() }
        }
    }
}
