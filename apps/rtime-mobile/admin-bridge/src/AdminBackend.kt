// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.PowerManager
import android.provider.Settings
import org.json.JSONObject
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** 本机授权不等于启用；本次开机确认后才可由已开启的远控调用。 */
object AdminBackend {
    const val DESCRIPTOR = "site.rtime.mobile.control.AdminCommands.v1"
    const val UNLOCK_TRANSACTION = IBinder.FIRST_CALL_TRANSACTION + 3
    const val UNLOCK_CAPABILITY = "unlock.keyguard"
    const val UNLOCK_AUTHORIZED = IBinder.FIRST_CALL_TRANSACTION
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var binder: IBinder? = null
    @Volatile private var pending: CountDownLatch? = null
    private fun serviceArgs(context: Context) = Shizuku.UserServiceArgs(ComponentName(context, AdminUserService::class.java))
        .daemon(false).processNameSuffix("commands").tag("rtime-typed-commands").version(6)
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            binder = service
            service.linkToDeath({ binder = null }, 0)
            pending?.countDown()
        }
        override fun onServiceDisconnected(name: ComponentName) { binder = null; pending?.countDown() }
    }
    private fun boot(context: Context) = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    fun enabled(context: Context): Boolean {
        val count = boot(context)
        return count >= 0 && context.getSharedPreferences("admin-consent", Context.MODE_PRIVATE).getInt("boot", -2) == count
    }
    fun enable(context: Context) {
        check(ready()) { "permission_required" }
        check(boot(context) >= 0) { "boot_state_unavailable" }
        check(context.getSharedPreferences("admin-consent", Context.MODE_PRIVATE).edit().putInt("boot", boot(context)).commit())
    }
    fun disable(context: Context) {
        context.getSharedPreferences("admin-consent", Context.MODE_PRIVATE).edit().clear().commit()
        close(context)
    }
    fun ready(): Boolean = try { Shizuku.pingBinder() && Shizuku.getVersion() >= 13 &&
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED && Shizuku.getUid() == 2000 } catch (_: Exception) { false }
    fun status(context: Context): String = when {
        !Shizuku.pingBinder() -> "命令控制：Shizuku未运行"
        !ready() -> "命令控制：等待Shizuku授权"
        !enabled(context) -> "命令控制：未开启（本次开机有效）"
        else -> "命令控制：已就绪 · ADB shell权限"
    }
    fun request(context: Context) {
        check(Shizuku.pingBinder()) { "请先启动Shizuku" }
        if (ready()) enable(context) else Shizuku.requestPermission(40)
    }
    fun close(context: Context) {
        binder = null; pending?.countDown()
        try { Shizuku.unbindUserService(serviceArgs(context), connection, true) } catch (_: Exception) { }
    }
    fun execute(context: Context, request: JSONObject, stillAllowed: () -> Unit): JSONObject {
        return transact(context, request, stillAllowed, false) as JSONObject
    }
    fun openFile(context: Context, request: JSONObject, stillAllowed: () -> Unit): android.os.ParcelFileDescriptor {
        return transact(context, request, stillAllowed, true) as android.os.ParcelFileDescriptor
    }
    fun install(context: Context, record: JSONObject, file: java.io.File, stillAllowed: () -> Unit): JSONObject {
        val fields = JSONObject()
        for (key in listOf("package", "code", "version", "bytes", "sha256")) fields.put(key, record.get(key))
        val request = JSONObject().put("id", record.getString("id")).put("expires_at_ms", System.currentTimeMillis()+90_000)
            .put("capability", "update.install_verified").put("args", fields)
        return android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY).use {
            transact(context, request, stillAllowed, false, it) as JSONObject
        }
    }
    internal fun unlock(context: Context, id: String, pin: String, deadline: Long, allowed: () -> Boolean): UnlockOutcome {
        require(rtime.mobile.module.remote_ui.KeypadPolicy.validPin(pin)) { "invalid_pin" }
        val remote = try { connected(context) { check(allowed()) { "remote_disabled" } } }
        catch (_: Exception) { throw UnlockBackendUnavailable() }
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        // 由真实 App 进程经回调向 UID 2000 提供授权与亮屏/锁屏状态，避免在 Shizuku UserService 合成 Context 中调系统服务抛异常。
        val authorization = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code != UNLOCK_AUTHORIZED || reply == null || getCallingUid() != 2000) return false
                var state = 0
                if (allowed() && enabled(context)) state = state or 1
                if (power.isInteractive) state = state or 2
                if (keyguard.isKeyguardLocked) state = state or 4
                reply.writeInt(state)
                return true
            }
        }
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeString(UNLOCK_CAPABILITY)
            data.writeString(id)
            data.writeLong(deadline)
            data.writeString(pin)
            data.writeStrongBinder(authorization)
            check(remote.transact(UNLOCK_TRANSACTION, data, reply, 0)) { "admin_protocol_unavailable" }
            reply.readException()
            return UnlockOutcome(checkNotNull(reply.readString()), "shizuku", reply.readString())
        } finally { data.recycle(); reply.recycle() }
    }

    private fun connected(context: Context, stillAllowed: () -> Unit): IBinder {
        check(enabled(context) && ready()) { "admin_permission_required" }
        if (binder?.pingBinder() != true) {
            val waiting = CountDownLatch(1); pending = waiting
            main.post { try { Shizuku.bindUserService(serviceArgs(context), connection) } catch (_: Exception) { waiting.countDown() } }
            check(waiting.await(3, TimeUnit.SECONDS)) { "admin_start_pending" }
        }
        stillAllowed()
        check(enabled(context) && ready()) { "admin_permission_required" }
        return checkNotNull(binder?.takeIf { it.pingBinder() }) { "admin_unavailable" }
    }
    private fun transact(context: Context, request: JSONObject, stillAllowed: () -> Unit, file: Boolean, install: android.os.ParcelFileDescriptor? = null): Any {
        val remote = connected(context, stillAllowed)
        val data = Parcel.obtain(); val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR); data.writeString(request.toString())
            install?.writeToParcel(data, 0)
            check(remote.transact(IBinder.FIRST_CALL_TRANSACTION + if (install != null) 2 else if (file) 1 else 0, data, reply, 0)) { "admin_protocol_unavailable" }
            reply.readException()
            if (file) return android.os.ParcelFileDescriptor.CREATOR.createFromParcel(reply)
            return JSONObject(checkNotNull(reply.readString()))
        } finally { data.recycle(); reply.recycle() }
    }
}
