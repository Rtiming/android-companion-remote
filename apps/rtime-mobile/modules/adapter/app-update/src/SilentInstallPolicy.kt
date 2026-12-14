// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.app_update

/** Fixed platform command, never a remotely supplied path, flag, or command string. */
object SilentInstallPolicy {
    fun argv(candidate: UpdateCandidate, ownerUid: Int): List<String> {
        require(ownerUid in 10_000..99_999) { "silent_update_primary_user_only" }
        // End option parsing before the stdin marker (Android 16 rejects a bare trailing '-').
        return listOf("/system/bin/cmd", "package", "install", "-r", "--user", "0",
            "--restrict-permissions", "--pkg", candidate.packageName, "-S", candidate.bytes.toString(), "--", "-")
    }
    fun outcome(finished: Boolean, exit: Int?, output: String, streamComplete: Boolean, limited: Boolean): String = when {
        !finished || limited -> "unknown"
        streamComplete && exit == 0 && output.trim() == "Success" -> "success"
        exit != null && exit != 0 && Regex("Failure \\[.*]", RegexOption.DOT_MATCHES_ALL).matches(output.trim()) -> "failed"
        else -> "unknown"
    }
}
