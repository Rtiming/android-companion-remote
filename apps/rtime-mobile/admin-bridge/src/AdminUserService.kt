// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.SystemClock
import rtime.mobile.module.remote_ui.KeypadPolicy
import org.json.JSONObject
import rtime.mobile.module.privilege_shizuku.AdminPolicy
import rtime.mobile.module.device_commands.DevicePolicy
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Shizuku传递的本机Binder；无网络入口，无任意命令字符串。 */
class AdminUserService(private val context: Context) : Binder() {
    private val ownerUid = context.applicationInfo.uid
    private val seen = mutableMapOf<String, Long>()
    private val unlockLock = Any()
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == IBinder.INTERFACE_TRANSACTION) { reply?.writeString(AdminBackend.DESCRIPTOR); return true }
        if (code == 16777115) {
            check(getCallingUid() == 2000 || getCallingUid() == ownerUid) { "caller_not_allowed" }
            kotlin.system.exitProcess(0)
        }
        if (code !in IBinder.FIRST_CALL_TRANSACTION..AdminBackend.UNLOCK_TRANSACTION || reply == null) return super.onTransact(code, data, reply, flags)
        data.enforceInterface(AdminBackend.DESCRIPTOR)
        check(getCallingUid() == ownerUid && Process.myUid() == 2000) { "caller_not_allowed" }
        if (code == AdminBackend.UNLOCK_TRANSACTION) return unlock(data, reply)
        val raw = checkNotNull(data.readString()); require(raw.length <= 98_304) { "argument_limit" }
        val request = JSONObject(raw)
        val id = request.getString("id"); require(id.matches(Regex("[a-f0-9]{32}")))
        check(System.currentTimeMillis() <= request.getLong("expires_at_ms")) { "command_expired" }
        val capability = request.getString("capability")
        val fields = request.getJSONObject("args")
        if (code == IBinder.FIRST_CALL_TRANSACTION+2) {
            require(capability == "update.install_verified") { "invalid_install_command" }
            check(request.getLong("expires_at_ms") - System.currentTimeMillis() in 0..90_000) { "command_expired" }
            remember(id, request.getLong("expires_at_ms"))
            android.os.ParcelFileDescriptor.CREATOR.createFromParcel(data).use { descriptor ->
                val result = ShellUpdateInstaller.install(ownerUid, fields, descriptor)
                reply.writeNoException(); reply.writeString(result.toString())
            }
            return true
        }
        val args = fields.keys().asSequence().associateWith { key -> val value = fields.get(key); require(value is String); value }
        if (capability in DevicePolicy.capabilities) DevicePolicy.arguments(capability, args) else AdminPolicy.arguments(capability, args)
        remember(id, request.getLong("expires_at_ms"))
        if (code == IBinder.FIRST_CALL_TRANSACTION+1) {
            require(capability == "files.stat")
            DeviceFileExecutor.open(args).use { reply.writeNoException(); it.writeToParcel(reply, 0) }
            return true
        }
        if (capability == "device.app_crashes") {
            val result = ApplicationDiagnostics.crashes(context, args.getValue("package")) { run(it) }
            reply.writeNoException(); reply.writeString(result.toString()); return true
        }
        if (capability in DevicePolicy.capabilities && capability != "device.logs") {
            val result = DeviceFileExecutor.execute(capability, args)
            reply.writeNoException(); reply.writeString(result.toString()); return true
        }
        if (capability == "device.logs") {
            val results = org.json.JSONArray()
            for (pkg in listOf("site.rtime.mobile", "site.rtime.mobile.control")) {
                val pid = run(listOf("/system/bin/pidof", pkg)).optString("stdout").trim()
                if (pid.matches(Regex("[0-9]{1,8}"))) results.put(run(listOf("/system/bin/logcat", "-d", "-t", "120", "--pid=$pid", "*:W")).put("package", pkg))
            }
            reply.writeNoException(); reply.writeString(JSONObject().put("apps", results).toString()); return true
        }
        val launcher = if (capability == "admin.app_launch") {
            val target = args.getValue("package")
            val component = checkNotNull(context.packageManager.getLaunchIntentForPackage(target)?.component) { "launcher_unavailable" }
            val activity = context.packageManager.getActivityInfo(component, 0)
            check(component.packageName == target && activity.exported && activity.enabled && activity.applicationInfo.enabled) { "launcher_unavailable" }
            component.flattenToString()
        } else null
        val argv = AdminPolicy.argv(capability, args, launcher)
        val result = run(argv).put("uid", Process.myUid()).put("backend", "shizuku")
        reply.writeNoException(); reply.writeString(result.toString()); return true
    }
    private fun unlock(data: Parcel, reply: Parcel): Boolean = synchronized(unlockLock) {
        require(data.readString() == AdminBackend.UNLOCK_CAPABILITY) { "invalid_unlock_command" }
        val id = data.readString()
        val deadline = data.readLong()
        val pin = data.readString()
        val authorization = data.readStrongBinder()
        require(id != null && id.matches(Regex("[a-f0-9]{32}")) && authorization != null && data.dataAvail() == 0) { "invalid_unlock_command" }
        require(pin != null && KeypadPolicy.validPin(pin)) { "invalid_pin" }
        val remaining = deadline - SystemClock.elapsedRealtime()
        val result = if (remaining !in 1..60_000) UnlockOutcome("expired", "shizuku") else {
            remember(id, System.currentTimeMillis() + remaining)
            val queryState = {
                val request = Parcel.obtain(); val response = Parcel.obtain()
                try {
                    if (authorization.transact(AdminBackend.UNLOCK_AUTHORIZED, request, response, 0)) {
                        response.readInt()
                    } else 0
                } catch (_: Exception) { 0 }
                finally { request.recycle(); response.recycle() }
            }
            ShellKeyguardUnlock(deadline, queryState, ::run, ::runContains).execute(pin)
        }
        reply.writeNoException()
        reply.writeString(result.status)
        reply.writeString(result.error)
        true
    }

    private fun remember(id: String, expires: Long) = synchronized(seen) {
        seen.entries.removeAll { it.value < System.currentTimeMillis() }
        check(seen.size < 4096 && id !in seen) { "already_attempted_or_limit" }
        seen[id] = expires
    }
    private fun run(argv: List<String>, timeoutMs: Long = 8000): JSONObject {
        val process = ProcessBuilder(argv).redirectErrorStream(true).start()
        process.outputStream.close()
        val limited = AtomicBoolean(false)
        val reader = Executors.newSingleThreadExecutor()
        val output = reader.submit<String> {
            process.inputStream.use { input ->
                val bytes = ByteArrayOutputStream(); val chunk = ByteArray(4096)
                while (true) {
                    val count = input.read(chunk); if (count < 0) break
                    if (bytes.size()+count > 65_536) { limited.set(true); process.destroyForcibly(); break }
                    bytes.write(chunk, 0, count)
                }
                bytes.toString("UTF-8")
            }
        }
        try {
            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) process.destroyForcibly()
            val body = try { output.get(1, TimeUnit.SECONDS) } catch (_: Exception) { "" }
            return JSONObject().put("stdout", body).put("timed_out", !finished).put("output_limited", limited.get())
                .put("exit_code", if (finished) process.exitValue() else JSONObject.NULL)
        } finally { process.destroyForcibly(); reader.shutdownNow() }
    }

    /** 流式扫描 dumpsys 避免 64KiB 截断丢失位于后段的 bouncer 状态，命中即提前终止子进程。 */
    private fun runContains(argv: List<String>, match: (String) -> Boolean, timeoutMs: Long): Boolean {
        val process = ProcessBuilder(argv).redirectErrorStream(true).start()
        process.outputStream.close()
        val matched = AtomicBoolean(false)
        val reader = Executors.newSingleThreadExecutor()
        val task = reader.submit<Boolean> {
            process.inputStream.bufferedReader(Charsets.UTF_8).use { stream ->
                var scanned = 0
                while (scanned < 4 * 1024 * 1024) {
                    val line = stream.readLine() ?: break
                    scanned += line.length + 1
                    if (match(line)) {
                        matched.set(true)
                        process.destroyForcibly()
                        return@submit true
                    }
                }
                false
            }
        }
        try {
            return try {
                task.get(timeoutMs, TimeUnit.MILLISECONDS) || matched.get()
            } catch (_: Exception) {
                matched.get()
            }
        } finally { process.destroyForcibly(); reader.shutdownNow() }
    }
}
