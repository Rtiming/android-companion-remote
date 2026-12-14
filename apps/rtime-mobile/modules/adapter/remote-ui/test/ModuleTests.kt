// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.remote_ui

import rtime.mobile.kernel.*

fun moduleTests() {
    val deep = SnapshotBudget(true)
    for (depth in 0..64) check(deep.accept(depth, depth == 54))
    check(deep.focusSeen && deep.deepest == 64 && !deep.depthLimited)
    check(deep.accept(96, false) && !deep.accept(97, false) && deep.depthLimited)
    check(deep.accept(1, false) && !deep.countLimited)
    val wide = SnapshotBudget(true)
    repeat(399) { check(wide.accept(2, false)) }
    check(!wide.accept(2, false) && wide.countLimited && !wide.focusSeen)
    check(wide.accept(0, true) && wide.focusSeen && !wide.accept(1, false))
    val normal = SnapshotBudget(false)
    repeat(400) { check(normal.accept(1, false)) }
    check(!normal.countLimited && !normal.accept(1, false) && normal.countLimited)
    check(!RemotePolicy.invalidatesSnapshot(2048, 9, 7))
    check(RemotePolicy.invalidatesSnapshot(2048, 7, 7))
    check(RemotePolicy.invalidatesSnapshot(2048, -1, 7))
    check(RemotePolicy.invalidatesSnapshot(32, 9, 7))
    val lease = RemoteLease("session", setOf("site.rtime.test"), 100).apply { epoch = "epoch" }
    lease.check("epoch", "session", "site.rtime.test", 99)
    fun refused(block: () -> Unit) { var rejected = false; try { block() } catch (_: IllegalArgumentException) { rejected = true } catch (_: IllegalStateException) { rejected = true }; check(rejected) }
    refused { lease.check("epoch", "session", "site.rtime.other", 99) }
    refused { lease.check("epoch", "session", "site.rtime.test", 100) }
    refused { lease.check("new-epoch", "session", "site.rtime.test", 1) }
    lease.closed = true
    refused { lease.check("epoch", "session", "site.rtime.test", 1) }
    val broad = RemoteLease("session", emptySet(), 100, allApps=true).apply { epoch = "epoch" }
    broad.check("epoch", "session", "site.other.app", 1)
    refused { broad.check("epoch", "session", "site.other.app", 100) }
    check(RemoteRecovery.afterFailure(409, "epoch_changed") == Recovery.NEW_SESSION)
    check(RemoteRecovery.afterFailure(403, "remote_disabled") == Recovery.DISABLE)
    check(RemoteRecovery.afterFailure(401, "unauthorized") == Recovery.DISABLE)
    check(RemoteRecovery.afterFailure(503, "busy") == Recovery.RETRY)
    check(RemoteRecovery.afterFailure(410, "session_expired") == Recovery.NEW_SESSION)
    check(RemoteRecovery.afterFailure(408, "http_error") == Recovery.RETRY)
    check(!RemoteRecovery.shouldRecover(true,true,true,1000,46001,61001))
    check(!RemoteRecovery.shouldRecover(true,true,true,1000,46001,81001))
    check(RemoteRecovery.shouldRecover(true,true,true,1000,46001,91002))
    check(RemoteRecovery.retryDelay(1000) == 30_000L)
    check(RemoteRecovery.STANDBY_PROBE_MS == 300_000L)
    check(RemoteRecovery.SCREEN_WAKE_MS == 45_000L)
    check(RemoteRecovery.UNLOCK_POLL_MS == 20_000L)
    check(RemoteRecovery.UNLOCK_COOLDOWN_MS == 300_000L)
    check(RemoteRecovery.shouldPollUnlock(true, true, true, false))
    check(RemoteRecovery.shouldPollUnlock(true, false, true, true))
    check(RemoteRecovery.shouldPollUnlock(false, false, true, true))
    check(!RemoteRecovery.shouldPollUnlock(false, true, true, false))
    check(!RemoteRecovery.shouldPollUnlock(true, false, true, false))
    check(!RemoteRecovery.shouldPollUnlock(true, true, false, false))
    keypadTests()
    check(RemoteRecovery.probeRetryDelay(0) == 2000L)
    check(RemoteRecovery.probeRetryDelay(1) == 4000L)
    check(RemoteRecovery.shouldRetryProbe(true, 0, 17_999))
    check(!RemoteRecovery.shouldRetryProbe(true, 0, 18_000))
    check(RemoteRecovery.shouldRetryProbe(true, 1, 15_999))
    check(!RemoteRecovery.shouldRetryProbe(true, 1, 16_000))
    check(!RemoteRecovery.shouldRetryProbe(true, 2, 0))
    check(!RemoteRecovery.shouldRetryProbe(false, 0, 0))
    check(!RemoteRecovery.shouldRetryProbe(true, 0, -1))
    check(RemoteRecovery.contactFresh(1000,46000))
    check(!RemoteRecovery.contactFresh(1000,46001))
    check(!RemoteRecovery.contactFresh(0,100))
    check(!RemoteRecovery.contactFresh(1000,999))
    check(RemoteRecovery.controlContact("/v1/device/poll"))
    check(!RemoteRecovery.controlContact("/v1/device/files/chunk"))
    check(RemoteRecovery.shouldRecover(true,true,true,1000,0,46001))
    check(!RemoteRecovery.shouldRecover(false,true,true,1000,0,46001))
    check(!RemoteRecovery.shouldRecover(true,false,true,1000,0,46001))
    check(!RemoteRecovery.shouldRecover(true,true,false,1000,0,46001))
    check(RemoteRecovery.shouldRevive(true,false))
    check(!RemoteRecovery.shouldRevive(true,true))
    check(!RemoteRecovery.shouldRevive(false,false))
    RemotePolicy.arguments("ui.foreground", emptyMap())
    RemotePolicy.arguments("app.list", emptyMap())
    RemotePolicy.arguments("ui.text", mapOf("package" to "site.rtime.test", "snapshot" to "a".repeat(32), "node" to "3", "text" to "测试"))
    refused { RemotePolicy.arguments("shell", mapOf("package" to "site.rtime.test")) }
    refused { RemotePolicy.arguments("ui.snapshot", mapOf("package" to "site.rtime.test", "shell" to "id")) }
    val gesture=mapOf("package" to "site.rtime.test","snapshot" to "a".repeat(32),"x1" to "0","y1" to "0","x2" to "10000","y2" to "10000","duration" to "2000")
    RemotePolicy.arguments("ui.gesture",gesture)
    for(bad in listOf("-1","10001","NaN","0.5","1e3")) refused {RemotePolicy.arguments("ui.gesture",gesture+ ("x1" to bad))}
    refused {RemotePolicy.arguments("ui.gesture",gesture+ ("duration" to "2001"))}
    refused {RemotePolicy.arguments("ui.gesture",gesture+ ("shell" to "input tap"))}
    RemotePolicy.arguments("ui.editor_action",mapOf("package" to "site.rtime.test","snapshot" to "a".repeat(32),"node" to "1","action" to "ENTER"))
    refused {RemotePolicy.arguments("ui.global",mapOf("package" to "site.rtime.test","action" to "UNLOCK"))}
    val module = ModuleManifest(id="remote.test", version="0.1.0", distributionInternal=Distribution.FORBIDDEN, distributionStore=Distribution.FORBIDDEN, distributionAdmin=Distribution.ALLOWED)
    val registry = CapabilityRegistry(listOf(module))
    check(registry.assemble(Shell.internal()).started.isEmpty())
    check(registry.assemble(Shell.adminBridge()).started == listOf("remote.test"))
    check(registry.assemble(Shell.store(emptySet())).started.isEmpty())
    var excluded = false
    try { registry.assemble(Shell.store(setOf("remote.test"))) } catch (_: KernelError.NotDistributable) { excluded = true }
    check(excluded)
}

private fun keypadTests() {
    check(KeypadPolicy.validPin("0800") && KeypadPolicy.validPin("8".repeat(16)))
    for (invalid in listOf("123", "1234\n", "１２３４", "8".repeat(17))) check(!KeypadPolicy.validPin(invalid))
    fun key(index: Int, id: String = "", text: String = "", desc: String = "") =
        KeypadPolicy.Key(index, id, text, desc, listOf(index * 10, 0, index * 10 + 10, 10))
    val digits = (0..9).map { key(it, text = it.toString()) }
    val enter = key(15, desc = "确定")
    val required = setOf('0', '8')
    val pad = KeypadPolicy.resolve(digits + enter, required, namedContainer = false)
    check(pad?.digits?.size == 10 && pad.digits['8'] == 8 && pad.enter == 15)
    check(KeypadPolicy.resolve(digits.dropLast(1), required, false) == null)
    check(KeypadPolicy.resolve(digits.filter { it.index != 8 }, required, true) == null)
    check(KeypadPolicy.resolve(digits + key(15, text = "8"), required, false) == null)
    val preferred = key(16, id = "com.android.systemui:id/digit_8")
    check(KeypadPolicy.resolve(digits + preferred, required, false)?.digits?.get('8') == 16)
    check(KeypadPolicy.resolve(digits + preferred + key(17, id = "key8"), required, true) == null)
    val alias = preferred.copy(index = 17)
    check(KeypadPolicy.resolve(digits + preferred + alias, required, true)?.digits?.get('8') == 16)
    val partial = listOf(key(0, id = "key0"), key(8, desc = "8"), key(10, id = "key_enter"))
    check(KeypadPolicy.resolve(partial, required, true)?.enter == 10)
    check(KeypadPolicy.resolve(partial, required, false) == null)
    // 兼容 HyperOS 外层 NumPadKey 与内层 TextView 嵌套边界，以及英文系统 OK 确认键。
    val outer8 = KeypadPolicy.Key(20, "", "", "8", listOf(80, 0, 90, 10))
    val inner8 = KeypadPolicy.Key(21, "", "8", "", listOf(82, 2, 88, 8))
    val okEn = key(22, desc = "OK")
    val nestedPad = KeypadPolicy.resolve(digits.filter { it.index != 8 } + outer8 + inner8 + okEn, required, false)
    check(nestedPad?.digits?.get('8') == 20 && nestedPad.enter == 22)
}
