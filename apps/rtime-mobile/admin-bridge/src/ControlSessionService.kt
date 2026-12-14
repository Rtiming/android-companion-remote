// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.app.AlarmManager
import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject
import rtime.mobile.kernel.ActionState
import rtime.mobile.module.remote_ui.Recovery
import rtime.mobile.module.remote_ui.RemoteLease
import rtime.mobile.module.remote_ui.RemotePolicy
import rtime.mobile.module.remote_ui.RemoteRecovery
import rtime.mobile.module.privilege_shizuku.AdminPolicy

/** Visible persistent availability; each connection uses a fresh bounded lease. */
class ControlSessionService : Service() {
    companion object {
        @Volatile var lease: RemoteLease? = null; private set
        @Volatile var message = "等待连接状态"; private set
        @Volatile private var lastContactAt=0L
        fun contactSucceeded() {lastContactAt=SystemClock.elapsedRealtime()}
        fun connectionMessage(enabled: Boolean): String = when {
            !enabled -> "远控已关闭"
            service == null && message.startsWith("后台启动受限") -> message
            service == null -> "全天远控已开启，等待连接服务"
            message.startsWith("全天远控已连接") && !RemoteRecovery.contactFresh(lastContactAt,SystemClock.elapsedRealtime()) -> "连接已失效，等待恢复；上次连接不能代表当前可用"
            else -> message
        }
        @Volatile private var service: ControlSessionService? = null
        fun diagnostics(context: Context): JSONObject {
            val current = service
            val contact = lastContactAt
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val network = connectivity.activeNetwork?.let { connectivity.getNetworkCapabilities(it) }
            return JSONObject().put("supervising", current?.supervising == true)
                .put("last_contact_age_seconds", if (contact > 0) (SystemClock.elapsedRealtime() - contact) / 1000 else JSONObject.NULL)
                .put("last_error", current?.health?.lastError ?: "none")
                .put("last_network_exception", current?.health?.lastNetworkException ?: "none")
                .put("network_failures", current?.health?.failures ?: 0)
                .put("allow_screen_wake", RemoteSettings(context).allowScreenWake)
                .put("allow_remote_unlock", RemoteSettings(context).allowRemoteUnlock)
                .put("unlock_cooldown_active", KeyguardUnlock.cooldownActive())
                .put("unlock_engines", JSONObject()
                    .put("shizuku", AdminBackend.enabled(context) && AdminBackend.ready())
                    .put("accessibility", ControlAccessibility.instance != null))
                .put("vpn_active", network?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true)
        }
        fun resume(context: Context) {
            val settings = RemoteSettings(context)
            if (!settings.enabled || !settings.notificationsReady()) return
            val current = service
            if (current != null && current.supervising) { current.signal(); return }
            // 实例在不代表连接循环在跑：系统复活进程时可能只重建实例、不投递onStartCommand。
            try { context.startForegroundService(Intent(context, ControlSessionService::class.java).setAction("resume")) }
            catch (_: Exception) {
                if (current != null) current.ensureSupervisor() else message = "后台启动受限，请打开远控恢复待命"
            }
        }
        fun refresh(context: Context) {
            lease?.closed = true; service?.transport?.cancel(); service?.signal()
            resume(context)
        }
        fun closeNow(context: Context) {
            RemoteSettings(context).disable()
            lease?.closed = true
            Handler(Looper.getMainLooper()).post { ControlAccessibility.instance?.clearSnapshot() }
            service?.transport?.cancel(); service?.signal()
            context.stopService(Intent(context, ControlSessionService::class.java))
            message = "全天远控已关闭"
        }
        fun screenPolicyChanged() {
            val current = service ?: return
            if (!RemoteSettings(current).allowScreenWake) current.releaseScreenWake()
            current.scheduleProbe()
            current.signal()
        }
        fun accessibilityChanged(context: Context) { service?.signal(); resume(context) }
    }
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var running = true
    @Volatile private var transport: ControlTransport? = null
    @Volatile private var supervising = false
    @Volatile private var ownedLease: RemoteLease? = null
    @Volatile private var executingCommand = false
    private val healthForce = AtomicBoolean(false)
    private var wake: PowerManager.WakeLock? = null
    private val pause = Object()
    private var wakePending = false
    private val watchdog=object:Runnable {
        private var lastRecoveryAt = 0L
        override fun run() {
            if(!running)return
            val current=lease
            val now = SystemClock.elapsedRealtime()
            val enabled = RemoteSettings(this@ControlSessionService).enabled
            if (RemoteRecovery.shouldRevive(enabled, supervising)) ensureSupervisor()
            if(RemoteRecovery.shouldRecover(enabled,
                current!=null && !current.closed,headlessReady(),lastContactAt,lastRecoveryAt,now)) {
                lastRecoveryAt = now
                report("连接超时，正在恢复；需要时可在首页恢复连接")
                transport?.cancel();signal()
            }
            main.postDelayed(this,15_000)
        }
    }
    private class Probe(val lock: PowerManager.WakeLock, val started: Long)
    @Volatile private var probeLock: Probe? = null
    private var screenWakeLock: PowerManager.WakeLock? = null

    private fun scheduleProbe(cancel: Boolean = false) {
        val alarm = getSystemService(AlarmManager::class.java)
        val intent = Intent(this, ControlSessionService::class.java).setAction("screen-wake-probe")
        val pending = PendingIntent.getForegroundService(this, 2, intent, PendingIntent.FLAG_IMMUTABLE)
        val settings = RemoteSettings(this)
        if (cancel || !settings.enabled || getSystemService(PowerManager::class.java).isInteractive) {
            alarm.cancel(pending)
        } else {
            // 非精确定时，交由系统合并；CPU睡眠期间普通线程定时器不会运行。
            alarm.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + RemoteRecovery.STANDBY_PROBE_MS, pending)
        }
    }
    @Synchronized private fun beginProbe() {
        finishProbe(probeLock)
        val lock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Rtime:ScreenWakePoll")
        val started = SystemClock.elapsedRealtime()
        lock.acquire(35_000L)
        probeLock = Probe(lock, started)
    }
    @Synchronized private fun finishProbe(probe: Probe?) {
        if (probe != null && probe === probeLock) {
            if (probe.lock.isHeld) probe.lock.release()
            probeLock = null
        }
    }

    @Suppress("DEPRECATION")
    @Synchronized private fun acquireScreenWake(): PowerManager.WakeLock? {
        val settings = RemoteSettings(this)
        if (!running || service !== this || !settings.enabled || !settings.allowScreenWake) return null
        releaseScreenWake()
        // ON_AFTER_RELEASE 让解锁释放保亮锁后重置系统亮屏超时，避免唤醒解锁后2-3秒立刻息屏断连。
        return getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "Rtime:OwnerScreenWake")
            .also { it.acquire(RemoteRecovery.SCREEN_WAKE_MS); screenWakeLock = it }
    }
    @Synchronized private fun releaseScreenWake(expected: PowerManager.WakeLock? = null) {
        val lock = screenWakeLock ?: return
        if (expected != null && expected !== lock) return
        if (lock.isHeld) lock.release()
        screenWakeLock = null
    }

    private lateinit var health: ControlHealth
    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_PRESENT || intent.action == Intent.ACTION_SCREEN_OFF) {
                releaseScreenWake()
            }
            if (intent.action == Intent.ACTION_USER_PRESENT) KeyguardUnlock.clearCooldown()
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                ControlAccessibility.instance?.clearSnapshot()
            }
            // 息屏/亮屏/解锁均保持无界面后台租约不断开，仅立刻触发一次健康上报刷新状态。
            healthForce.set(true)
            if (!executingCommand) transport?.cancel()
            scheduleProbe()
            signal()
        }
    }
    private val network = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { if (!executingCommand) transport?.cancel(); signal() }
        override fun onLost(network: Network) { if (!executingCommand) transport?.cancel(); signal() }
    }
    private fun signal() { synchronized(pause) { wakePending = true; pause.notifyAll() } }
    private fun awaitWake(milliseconds: Long) {
        synchronized(pause) { if (running && !wakePending) pause.wait(milliseconds); wakePending = false }
    }
    private fun notice(value: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, BridgeActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ControlSessionService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "remote-control").setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("Rtime 全天远控").setContentText(value).setContentIntent(open).setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "关闭全天远控", stop).build()
    }
    private fun report(value: String) {
        if (service !== this || message == value) return
        message = value
        getSystemService(NotificationManager::class.java).notify(2, notice(value))
    }
    override fun onCreate() {
        super.onCreate()
        health = ControlHealth(this, ::acquireScreenWake, ::releaseScreenWake)
        service = this
        main.postDelayed(watchdog,15_000)
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("remote-control", "全天远控", NotificationManager.IMPORTANCE_LOW))
        val filter = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_USER_PRESENT) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screen, filter, RECEIVER_NOT_EXPORTED) else registerReceiver(screen, filter)
        getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network)
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop") { closeNow(this); return START_NOT_STICKY }
        val settings = RemoteSettings(this)
        if (!settings.enabled || !settings.notificationsReady()) { stopSelf(); return START_NOT_STICKY }
        startForeground(2, notice("全天待命，解锁后可远控"))
        if (intent?.action == "screen-wake-probe" && !getSystemService(PowerManager::class.java).isInteractive) {
            beginProbe()
            healthForce.set(true)
            if (!executingCommand) transport?.cancel()
            signal()
        }
        scheduleProbe()
        ensureSupervisor()
        return START_STICKY
    }
    /** 连接循环缺失时补起；onStartCommand、resume和watchdog共用，保证每个实例最多一个循环。 */
    @Synchronized private fun ensureSupervisor() {
        if (!running || supervising || !RemoteSettings(this).enabled) return
        supervising = true
        report("正在连接自己的控制端")
        try { worker.execute { supervise() } }
        catch (_: java.util.concurrent.RejectedExecutionException) { supervising = false }
    }
    private fun ready() = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked && ControlAccessibility.instance != null
    private fun headlessReady() = running && RemoteSettings(this).let { it.enabled && it.notificationsReady() }

    private fun sendStandbyHealth(settings: RemoteSettings): Boolean {
        val probe = probeLock
        val deadline = probe?.let { it.started + RemoteRecovery.PROBE_BUDGET_MS }
        fun active() = running && settings.enabled && service === this
        fun probeActive() = probe != null && probe === probeLock && probe.lock.isHeld && settings.allowScreenWake
        var attempt = 0
        try {
            while (active()) {
                if (deadline != null && (!probeActive() || SystemClock.elapsedRealtime() >= deadline)) return false
                val wire = ControlTransport(BridgeConnection(this)); transport = wire
                try {
                    return health.send(wire, settings, force = true, deadline = deadline)
                } catch (error: IOException) {
                    if (!active()) return false
                    val elapsed = probe?.let { SystemClock.elapsedRealtime() - it.started } ?: 0L
                    if (!RemoteRecovery.shouldRetryProbe(probeActive(), attempt, elapsed)) {
                        if (error is RemoteCancelled && probeActive()) health.failed("network", error)
                        throw error
                    }
                    health.failed("network", error)
                    SystemClock.sleep(RemoteRecovery.probeRetryDelay(attempt++))
                }
            }
        } finally {
            finishProbe(probe)
        }
        return false
    }

    private var unlockAck: JSONObject? = null

    private fun sendUnlockAck(wire: ControlTransport) {
        val ack = unlockAck ?: return
        try {
            wire.request("/v1/device/unlock-result", ack, deadline = SystemClock.elapsedRealtime() + 4000)
            unlockAck = null
        } catch (failure: RemoteFailure) {
            if (failure.code in setOf(403, 404, 409, 410)) unlockAck = null else throw failure
        } catch (_: IOException) {
            // Retry only the receipt. The relay cannot dispatch the PIN again.
        }
    }

    private fun pollUnlockOnce(settings: RemoteSettings, pending: Boolean): Boolean {
        // 亮屏或解锁广播（ACTION_SCREEN_ON / ACTION_USER_PRESENT）会延迟到达主线程，
        // 期间不得取消正在进行的 /v1/device/unlock-poll 或 /v1/device/unlock-result，否则会吞掉已下发的 PIN。
        executingCommand = true
        try {
            val power = getSystemService(PowerManager::class.java)
            val consent = settings.consent
            fun allowed() = running && service === this && settings.consent == consent && settings.unlockAllowed()
            if (pending && allowed() && !power.isInteractive) {
                acquireScreenWake()
                val wake = KeyguardScreen(this, SystemClock.elapsedRealtime() + 2500, ::allowed)
                wake.waitFor(2500, power::isInteractive)
            }
            val wire = ControlTransport(BridgeConnection(this)); transport = wire
            val identity = JSONObject().put("instance", health.instance).put("consent", consent)
            val offer = try {
                wire.request("/v1/device/unlock-poll", identity,
                    deadline = SystemClock.elapsedRealtime() + RemoteRecovery.UNLOCK_POLL_MS)
            } catch (failure: RemoteFailure) {
                // APK upgrades can precede the relay upgrade.
                if (failure.code == 403 && failure.reason == "route_not_allowed") return false
                throw failure
            }
            if (offer.optBoolean("idle")) return true
            val pin = offer.remove("pin") as? String ?: ""
            val id = offer.optString("id")
            val epoch = offer.optString("epoch")
            require(id.matches(Regex("[a-f0-9]{32}")) && epoch.matches(Regex("[a-f0-9]{32}")))
            val seconds = offer.optInt("remaining_seconds")
            val result = if (seconds in 1..60) {
                // 收到真实解锁指令后刷新一次有界亮屏锁，避免在原保亮窗口尾段熄屏中断输入。
                if (allowed()) acquireScreenWake()
                KeyguardUnlock(this).execute(id, pin, SystemClock.elapsedRealtime() + seconds * 1000L, ::allowed)
            } else UnlockOutcome("expired", "none")
            if (result.status == "unlocked" || result.status == "already_unlocked") releaseScreenWake()
            unlockAck = identity.put("epoch", epoch).put("id", id)
                .put("status", result.status).put("method", result.method)
            result.error?.let { unlockAck?.put("error", it) }
            sendUnlockAck(wire)
            return true
        } finally {
            executingCommand = false
        }
    }

    private fun supervise() {
        val settings = RemoteSettings(this)
        var failures = 0
        try {
            while (running && settings.enabled) {
                if (!settings.notificationsReady()) { settings.disable(); report("通知权限已关闭，请重新开启全天远控"); break }
                try {
                    val pending = sendStandbyHealth(settings)
                    if (!running || !settings.enabled || service !== this) break
                    transport?.let(::sendUnlockAck)
                    val power = getSystemService(PowerManager::class.java)
                    val locked = getSystemService(KeyguardManager::class.java).isKeyguardLocked
                    val poll = RemoteRecovery.shouldPollUnlock(settings.unlockAllowed(), power.isInteractive, locked, pending)
                    val polled = poll && pollUnlockOnce(settings, pending)
                    if (headlessReady()) runLease(settings)
                    else {
                        report("全天待命，等待远控启用")
                        if (!polled) awaitWake(60_000)
                    }
                    failures = 0
                }
                catch (_: RemoteCancelled) { /* Unlock/network/stop already signalled; recheck owner state. */ }
                catch (error: RemoteFailure) {
                    if (!running || service !== this) break
                    when (RemoteRecovery.afterFailure(error.code, error.reason)) {
                        Recovery.DISABLE -> { health.failed("authorization"); settings.disable(); report(if (error.reason == "remote_disabled") "控制端已关闭远控，需要在手机重新开启" else "连接授权无效，请检查配置后重新开启") }
                        Recovery.NEW_SESSION -> { health.failed("session"); report("正在恢复远控连接"); awaitWake(1000) }
                        Recovery.RETRY -> { health.failed("network", error); report("网络中断，恢复后自动连接"); awaitWake(RemoteRecovery.retryDelay(failures++)) }
                    }
                } catch (error: IOException) {
                    if (!running || service !== this) break
                    health.failed("network", error); report("网络中断，恢复后自动连接"); awaitWake(RemoteRecovery.retryDelay(failures++))
                } catch (error: Exception) {
                    if (!running || service !== this) break
                    android.util.Log.w("RtimeRemote", "session_failure:"+error.javaClass.simpleName)
                    health.failed(if (error is org.json.JSONException) "protocol" else "internal")
                    report("连接暂时异常，正在自动恢复"); awaitWake(RemoteRecovery.retryDelay(failures++))
                }
            }
        } finally {
            ownedLease?.closed = true
            if (!settings.enabled) try { health.send(ControlTransport(BridgeConnection(this)), settings, force=true, closing=true) } catch (_: Exception) { }
            supervising = false
            main.post { if (service === this) stopSelf() }
        }
    }
    private fun runLease(settings: RemoteSettings) {
        if (!running || service !== this) return
        val activation = settings.consent
        check(activation.matches(Regex("[a-f0-9]{32}")))
        val current = RemoteLease(UUID.randomUUID().toString().replace("-", ""), settings.packages,
            SystemClock.elapsedRealtime()+30*60*1000L, settings.allApps)
        ownedLease = current; lease = current
        val wire = ControlTransport(BridgeConnection(this)); transport = wire
        val seen = getSharedPreferences("execution", MODE_PRIVATE)
        try {
            check(seen.edit().clear().putString("session", current.session).commit())
            val welcome = wire.request("/v1/device/open", JSONObject().put("session", current.session)
                .put("packages", JSONArray(current.packages.toList())).put("seconds", 1800)
                .put("consent", activation).put("all_apps", current.allApps).put("headless", true))
            current.epoch = welcome.getString("epoch")
            health.sessions++
            check(current.epoch.matches(Regex("[a-f0-9]{32}")))
            var pending: JSONObject? = null
            var failures = 0
            while (running && settings.enabled && settings.notificationsReady() && activation == settings.consent && !current.closed &&
                SystemClock.elapsedRealtime() < current.untilElapsed-10_000) {
                try {
                    sendUnlockAck(wire)
                    val forceNow = healthForce.getAndSet(false) || probeLock != null
                    if (health.send(wire, settings, force = forceNow)) {
                        pollUnlockOnce(settings, pending = true)
                        transport = wire
                        healthForce.set(true)
                        if (current.closed) break
                    }
                    finishProbe(probeLock)
                    report(if (ready()) ("全天远控已连接" + if (current.allApps) " · 全部应用" else " · 自选应用") else "息屏后台待命 · 可执行无界面指令")
                    val result = pending
                    if (result != null) { wire.request("/v1/device/result", result); pending = null; releaseWake() }
                    val command = wire.request("/v1/device/poll", binding(current))
                    failures = 0
                    if (command.optBoolean("idle", false)) {
                        if (command.optBoolean("health_needed", false)) healthForce.set(true)
                        continue
                    }
                    val id = command.getString("id")
                    require(id.matches(Regex("[a-f0-9]{32}")))
                    val ids = seen.getStringSet("ids", emptySet())!!.toMutableSet()
                    if (id in ids) {
                        pending = binding(current).put("id", id).put("status", "unknown").put("result", JSONObject().put("error", "already_attempted")); continue
                    }
                    if (ids.size >= 1024) break
                    ids.add(id); check(seen.edit().putStringSet("ids", ids).commit())
                    acquireWake()
                    executingCommand = true
                    val (state, output) = try { execute(current, command) } finally { executingCommand = false }
                    pending = binding(current).put("id", id).put("status", state).put("result", output)
                    if (command.optString("capability") == "ui.global" &&
                        command.optJSONObject("args")?.optString("action") == "LOCK_SCREEN") {
                        // 熄屏会取消普通轮询。用独立的短连接先交回本次锁屏结果，再关闭租约。
                        if (running && settings.enabled && activation == settings.consent) {
                            try { ControlTransport(BridgeConnection(this)).request("/v1/device/result", pending, closing = true) }
                            catch (_: IOException) { /* The relay will show unknown if the receipt was lost. */ }
                            catch (_: RemoteFailure) { /* The lease may have been revoked. */ }
                        }
                        pending = null
                        releaseWake()
                    }
                } catch (_: RemoteCancelled) { /* State changes are not failed network attempts. */ }
                catch (error: RemoteFailure) {
                    if (RemoteRecovery.afterFailure(error.code, error.reason) != Recovery.RETRY) throw error
                    health.failed("network", error); report("网络中断，恢复后自动连接"); awaitWake(RemoteRecovery.retryDelay(failures++))
                } catch (error: IOException) {
                    health.failed("network", error); report("网络中断，恢复后自动连接"); awaitWake(RemoteRecovery.retryDelay(failures++))
                }
            }
        } catch (error: RemoteFailure) {
            if (running && activation == settings.consent) throw error
        } finally {
            current.closed = true; releaseWake()
            if (current.epoch.isNotEmpty()) try { wire.request("/v1/device/close", binding(current), closing=true) } catch (_: Exception) { }
            if (lease === current) lease = null
            if (transport === wire) transport = null
            main.post { ControlAccessibility.instance?.clearSnapshot() }
        }
    }
    private fun execute(current: RemoteLease, command: JSONObject): Pair<String, JSONObject> {
        if (command.getString("capability") in rtime.mobile.module.device_commands.DevicePolicy.capabilities) {
            val allowScreenOff = command.getString("capability") in rtime.mobile.module.device_commands.DevicePolicy.screenOffCapabilities
            var started = false
            return try {
                "executed" to DeviceCommands.execute(this, command) {
                    check(running && (if (allowScreenOff) headlessReady() else ready()) && RemoteSettings(this).enabled) { "device_locked_or_remote_closed" }
                    current.check(command.getString("epoch"), command.getString("session"), command.getJSONObject("args").getString("package"), SystemClock.elapsedRealtime())
                    check(System.currentTimeMillis() <= command.getLong("expires_at_ms")) { "command_expired" }
                    started = true
                }
            } catch (error: Exception) {
                val safe = error.message?.takeIf { it.matches(Regex("[a-z0-9_]{1,100}")) } ?: "device_command_unavailable"
                (if (started && command.getString("capability") !in rtime.mobile.module.device_commands.DevicePolicy.queries) "unknown" else "refused") to JSONObject().put("error", safe)
            }
        }
        if (command.getString("capability") in rtime.mobile.module.app_update.UpdatePolicy.capabilities) return executeUpdate(current, command)
        if (command.getString("capability") in AdminPolicy.capabilities) return executeAdmin(current, command)
        if (!ready()) return "refused" to JSONObject().put("error", "device_locked_or_remote_closed")
        val latch = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val outcome = AtomicReference<Pair<String, JSONObject>?>(null)
        val action = if (command.getString("capability") in setOf("ui.foreground", "ui.windows", "app.list", "ui.snapshot", "ui.screenshot")) null else RemotePolicy.action(command.getString("id"))
        main.post {
            if (completed.get() || !running || current.closed || lease !== current) { latch.countDown(); return@post }
            val backend = ControlAccessibility.instance
            if (backend == null) {
                if (completed.compareAndSet(false, true)) { outcome.set("refused" to JSONObject().put("error", "permission_required")); latch.countDown() }
            } else backend.execute(command) { status, value ->
                if (completed.compareAndSet(false, true)) { outcome.set(status to value); latch.countDown() }
            }
        }
        if (!latch.await(12, TimeUnit.SECONDS)) completed.compareAndSet(false, true)
        val result = outcome.get() ?: ("unknown" to JSONObject().put("error", "execution_timeout"))
        if (result.first == "executed") {
            action?.transitionTo(ActionState.APPLIED)
            if(result.second.optBoolean("effect_verified",false)) {
                action?.transitionTo(ActionState.VERIFIED);action?.transitionTo(ActionState.RECEIPTED)
            }
        } else action?.transitionTo(ActionState.FAILED)
        return result
    }
    private fun executeUpdate(current: RemoteLease, command: JSONObject): Pair<String, JSONObject> {
        return try {
            val capability = command.getString("capability")
            val fields = command.getJSONObject("args")
            val args = fields.keys().asSequence().associateWith { key -> val value = fields.get(key); require(value is String); value }
            rtime.mobile.module.app_update.UpdatePolicy.arguments(capability, args)
            val allowScreenOff = capability in rtime.mobile.module.app_update.UpdatePolicy.screenOffCapabilities
            fun permitted() {
                check(running && (if (allowScreenOff) headlessReady() else ready()) && RemoteSettings(this).enabled) { "device_locked_or_remote_closed" }
                current.check(command.getString("epoch"), command.getString("session"), args["package"], SystemClock.elapsedRealtime())
                check(System.currentTimeMillis() <= command.getLong("expires_at_ms")) { "command_expired" }
            }
            permitted()
            val store = site.rtime.mobile.update.UpdateStore(this)
            val target = args.getValue("package")
            val result = when (capability) {
                "app.update_status" -> store.status(target)
                "app.update_check" -> site.rtime.mobile.update.UpdateSource.check(this, target)
                "app.update_resume" -> {
                    if (!ready()) check(store.record()?.optString("mode", "interactive") == "silent") { "device_locked_or_remote_closed" }
                    site.rtime.mobile.update.UpdateActions.resume(this, target, args.getValue("id"))
                }
                "app.update_cancel" -> site.rtime.mobile.update.UpdateActions.cancel(this, target, args.getValue("id"))
                else -> {
                    permitted()
                    val silent = capability == "app.update_silent"
                    check(!silent || site.rtime.mobile.update.SilentUpdate.backend != null) { "silent_update_not_supported" }
                    val attempt = store.begin(target, args.getValue("sha256"), command.getString("id"), if (silent) "silent" else "interactive")
                    site.rtime.mobile.update.UpdateActions.resume(this, target, attempt.getString("id"))
                    main.post {
                        try {
                            permitted()
                            if (!silent && store.record()?.optString("state") == "permission_required")
                                site.rtime.mobile.update.UpdateSource.open(checkNotNull(ControlAccessibility.instance))
                        }
                        catch (_: Exception) { /* The durable task remains visible; no automatic launch retry. */ }
                    }
                    store.status(target).put("accepted", true).put("installed", false)
                }
            }
            "executed" to result
        } catch (error: Exception) {
            "refused" to JSONObject().put("error", error.message?.takeIf { it.matches(Regex("[a-z0-9_]{1,100}")) } ?: "update_unavailable")
        }
    }
    private fun executeAdmin(current: RemoteLease, command: JSONObject): Pair<String, JSONObject> {
        var started = false
        return try {
            val capability = command.getString("capability")
            val fields = command.getJSONObject("args")
            val args = fields.keys().asSequence().associateWith { key -> val value = fields.get(key); require(value is String); value }
            AdminPolicy.arguments(capability, args)
            val allowScreenOff = capability in AdminPolicy.screenOffCapabilities
            fun permitted() {
                check(running && (if (allowScreenOff) headlessReady() else ready()) && RemoteSettings(this).enabled) { "device_locked_or_remote_closed" }
                current.check(command.getString("epoch"), command.getString("session"), args["package"], SystemClock.elapsedRealtime())
                check(System.currentTimeMillis() <= command.getLong("expires_at_ms")) { "command_expired" }
                if (capability == "admin.app_stop") {
                    val info = packageManager.getApplicationInfo(args.getValue("package"), 0)
                    check(info.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0) { "protected_package" }
                }
                if (capability == "admin.key") {
                    val checked = CountDownLatch(1); val matching = AtomicBoolean(false)
                    main.post {
                        val root = ControlAccessibility.instance?.rootInActiveWindow
                        matching.set(root?.packageName?.toString() == args["package"]); root?.recycle(); checked.countDown()
                    }
                    check(checked.await(1, TimeUnit.SECONDS) && matching.get()) { "foreground_changed" }
                }
            }
            permitted()
            val result = AdminBackend.execute(this, command) { permitted(); started = true }
            if (capability == "admin.packages") {
                val allowed = result.optString("stdout").lineSequence().filter { it.startsWith("package:") && current.allows(it.removePrefix("package:")) }.toList()
                result.put("stdout", allowed.joinToString("\n"))
            }
            when {
                result.optBoolean("timed_out") || result.optBoolean("output_limited") -> "unknown" to result
                result.optInt("exit_code", -1) != 0 -> "refused" to result
                else -> "executed" to result
            }
        } catch (error: Exception) {
            (if (started) "unknown" else "refused") to JSONObject().put("error", if (started) "admin_result_unknown" else error.message?.take(80) ?: "admin_unavailable")
        }
    }
    @Synchronized private fun acquireWake() {
        releaseWake()
        if (running) wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Rtime:RemoteCommand").apply { acquire(45_000) }
    }
    @Synchronized private fun releaseWake() { if (wake?.isHeld == true) wake?.release(); wake = null }
    private fun binding(current: RemoteLease) = JSONObject().put("epoch", current.epoch).put("session", current.session)
    override fun onDestroy() {
        main.removeCallbacks(watchdog)
        running = false; ownedLease?.closed = true; transport?.cancel(); signal()
        AdminBackend.close(this)
        if (lease === ownedLease) lease = null
        if (service === this) service = null
        scheduleProbe(cancel=true); finishProbe(probeLock); releaseScreenWake()
        unregisterReceiver(screen)
        getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(network)
        releaseWake(); worker.shutdown(); super.onDestroy()
    }
    override fun onBind(intent: Intent?): IBinder? = null
}
