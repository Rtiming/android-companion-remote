// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.app_update

fun moduleTests() {
    val a = UpdateCandidate("site.rtime.mobile", 5, "0.3.0-internal", 200, "a".repeat(64))
    fun rejected(block: () -> Unit) { check(runCatching(block).isFailure) }
    check(a.url == UpdatePolicy.BASE + "apk/" + "a".repeat(64) + ".apk")
    UpdatePolicy.verify(a, a.packageName, 5, a.version, 200, a.sha256, true, 4)
    rejected { UpdatePolicy.verify(a, "other.app", 5, a.version, 200, a.sha256, true, 4) }
    rejected { UpdatePolicy.verify(a, a.packageName, 5, a.version, 200, a.sha256, false, 4) }
    rejected { UpdatePolicy.verify(a, a.packageName, 5, a.version, 199, a.sha256, true, 4) }
    rejected { UpdatePolicy.verify(a, a.packageName, 5, a.version, 200, "b".repeat(64), true, 4) }
    for (old in listOf(5L, 6L)) rejected { UpdatePolicy.verify(a, a.packageName, 5, a.version, 200, a.sha256, true, old) }
    rejected { UpdateCandidate("com.android.settings", 5, "x", 1, a.sha256) }
    rejected { UpdateCandidate(a.packageName, 5, "x", UpdatePolicy.MAX_APK + 1, a.sha256) }
    rejected { UpdatePolicy.arguments("app.update", mapOf("package" to a.packageName, "url" to "https://other.invalid/evil.apk")) }
    UpdatePolicy.arguments("app.update", mapOf("package" to a.packageName, "sha256" to a.sha256))
    UpdatePolicy.arguments("app.update_status", mapOf("package" to a.packageName))
    UpdatePolicy.arguments("app.update_resume", mapOf("package" to a.packageName, "id" to "a".repeat(32)))
    rejected { UpdatePolicy.arguments("app.update_cancel", mapOf("package" to a.packageName, "id" to "../task")) }
    rejected { UpdatePolicy.arguments("app.update_resume", mapOf("package" to "com.android.settings", "id" to "a".repeat(32))) }
    UpdatePolicy.arguments("app.update_silent", mapOf("package" to a.packageName, "sha256" to a.sha256))
    rejected { UpdatePolicy.arguments("app.update_silent", mapOf("package" to a.packageName, "sha256" to a.sha256, "command" to "anything")) }
    check(SilentInstallPolicy.argv(a, 10123) == listOf("/system/bin/cmd", "package", "install", "-r", "--user", "0", "--restrict-permissions", "--pkg", a.packageName, "-S", "200", "--", "-"))
    rejected { SilentInstallPolicy.argv(a, 110123) }
    check(SilentInstallPolicy.outcome(true, 0, "Success\n", true, false) == "success")
    check(SilentInstallPolicy.outcome(false, null, "Success", true, false) == "unknown")
    check(SilentInstallPolicy.outcome(true, 0, "Success", false, false) == "unknown")
    check(SilentInstallPolicy.outcome(true, 0, "Success", true, true) == "unknown")
    check(SilentInstallPolicy.outcome(true, 1, "Failure [INSTALL_FAILED_USER_RESTRICTED]", false, false) == "failed")
    check(SilentInstallPolicy.outcome(true, 1, "transport ended", true, false) == "unknown")

}
