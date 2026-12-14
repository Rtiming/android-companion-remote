// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.privilege_shizuku

fun moduleTests() {
    fun refused(block: () -> Unit) { var denied=false; try { block() } catch (_: IllegalArgumentException) { denied=true }; check(denied) }
    check(AdminPolicy.argv("admin.status", emptyMap()) == listOf("/system/bin/id"))
    check(AdminPolicy.argv("admin.app_launch", mapOf("package" to "site.test.app"), "site.test.app/.MainActivity").takeLast(2) == listOf("-n", "site.test.app/.MainActivity"))
    refused { AdminPolicy.argv("admin.app_launch", mapOf("package" to "site.test.app")) }
    refused { AdminPolicy.argv("admin.app_launch", mapOf("package" to "site.test.app"), "site.other.app/.MainActivity") }
    refused { AdminPolicy.argv("admin.app_launch", mapOf("package" to "site.test.app"), "site.test.app/.MainActivity;id") }
    check(AdminPolicy.argv("admin.key", mapOf("package" to "site.test.app", "key" to "BACK")) == listOf("/system/bin/input", "keyevent", "KEYCODE_BACK"))
    refused { AdminPolicy.argv("admin.app_launch", mapOf("package" to "site.test.app;id")) }
    refused { AdminPolicy.argv("admin.status", mapOf("shell" to "id")) }
    refused { AdminPolicy.argv("admin.key", mapOf("package" to "site.test.app", "key" to "POWER")) }
    refused { AdminPolicy.argv("admin.app_stop", mapOf("package" to "site.rtime.mobile.control")) }
    refused { AdminPolicy.argv("admin.shell", mapOf("command" to "id")) }
}
