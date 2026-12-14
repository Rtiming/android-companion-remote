// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.app_update

data class UpdateCandidate(val packageName: String, val code: Long, val version: String, val bytes: Long, val sha256: String) {
    init {
        require(packageName in UpdatePolicy.packages) { "update_package_not_allowed" }
        require(code in 1..Int.MAX_VALUE.toLong() && version.matches(Regex("[A-Za-z0-9.+_-]{1,64}"))) { "invalid_update_version" }
        require(bytes in 1..UpdatePolicy.MAX_APK && sha256.matches(Regex("[a-f0-9]{64}"))) { "invalid_update_artifact" }
    }
    val url get() = UpdatePolicy.BASE + "apk/" + sha256 + ".apk"
}

object UpdatePolicy {
    // Read by tools/release.py; the fixed source and package allowlist have one owner.
    // Forks MUST point this at their own HTTPS release directory before building a release.
    const val BASE = "https://updates.example.invalid/companion/"
    const val MAX_APK = 64L * 1024 * 1024
    val packages = setOf("site.rtime.mobile", "site.rtime.mobile.control")
    // KEEP IN SYNC: deploy/bin/rtime-mobile-control CAPABILITIES; relay tests check this set.
    val capabilities = setOf("app.update_check", "app.update_status", "app.update", "app.update_silent", "app.update_resume", "app.update_cancel")
    val screenOffCapabilities = setOf("app.update_check", "app.update_status", "app.update_silent", "app.update_resume", "app.update_cancel")
    val pending = setOf("permission_required", "ready", "downloading", "installing", "waiting_user")
    fun arguments(capability: String, args: Map<String, String>) {
        require(capability in capabilities) { "unsupported_update_command" }
        val keys = when (capability) { "app.update", "app.update_silent" -> setOf("package", "sha256"); "app.update_resume", "app.update_cancel" -> setOf("package", "id"); else -> setOf("package") }
        require(args.keys == keys) { "invalid_arguments" }
        require(args["package"] in packages) { "update_package_not_allowed" }
        if (capability in setOf("app.update", "app.update_silent")) require(args["sha256"]?.matches(Regex("[a-f0-9]{64}")) == true) { "invalid_update_digest" }
        args["id"]?.let { require(it.matches(Regex("[a-f0-9]{32}"))) { "invalid_update_id" } }
    }
    fun verify(candidate: UpdateCandidate, actualPackage: String, actualCode: Long, actualVersion: String,
        actualBytes: Long, actualHash: String, signerMatches: Boolean, installedCode: Long) {
        require(actualPackage == candidate.packageName && actualCode == candidate.code && actualVersion == candidate.version) { "apk_identity_mismatch" }
        require(actualBytes == candidate.bytes && actualHash == candidate.sha256) { "apk_integrity_mismatch" }
        require(signerMatches) { "apk_signer_mismatch" }
        require(candidate.code > installedCode) { "update_not_newer" }
    }
}
