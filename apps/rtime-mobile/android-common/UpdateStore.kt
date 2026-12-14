// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.update

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import org.json.JSONObject
import rtime.mobile.module.app_update.UpdateCandidate
import rtime.mobile.module.app_update.UpdatePolicy
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal fun UpdateCandidate.json() = JSONObject().put("package", packageName).put("code", code)
    .put("version", version).put("bytes", bytes).put("sha256", sha256)
internal fun candidate(value: JSONObject) = UpdateCandidate(value.getString("package"), value.getLong("code"),
    value.getString("version"), value.getLong("bytes"), value.getString("sha256"))

/** All callers share the same small private journal. It owns no transfer or remote settings. */
class UpdateStore(context: Context) {
    private val context = context.applicationContext
    private val prefs = context.getSharedPreferences("app-updates-v1", Context.MODE_PRIVATE)
    companion object { private val lock = Any() }
    fun installed(target: String): Long = try {
        val info = context.packageManager.getPackageInfo(target, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    } catch (_: PackageManager.NameNotFoundException) { 0 }
    fun trustedInstalled(target: String): Boolean = installed(target) == 0L ||
        context.packageManager.checkSignatures(context.packageName, target) == PackageManager.SIGNATURE_MATCH
    fun cached(target: String): JSONObject? = synchronized(lock) { prefs.getString("candidate:$target", null)?.let(::JSONObject) }
    fun record(): JSONObject? = synchronized(lock) { prefs.getString("active", null)?.let(::JSONObject) }
    fun remember(value: UpdateCandidate) = synchronized(lock) {
        check(prefs.edit().putString("candidate:${value.packageName}", value.json().put("checked_at", System.currentTimeMillis()).toString()).commit()) { "update_state_unavailable" }
    }
    fun change(id: String, state: String, error: String = "", session: Int? = null): JSONObject = synchronized(lock) {
        val value = checkNotNull(record()); check(value.getString("id") == id) { "update_task_changed" }
        value.put("state", state).put("error", error.take(100)).put("changed_at", System.currentTimeMillis())
        if (session != null) value.put("session", session)
        save(value); value
    }
    private fun save(value: JSONObject) {
        val edit = prefs.edit().putString("active", value.toString())
        if (value.getString("state") !in UpdatePolicy.pending) edit.putString("receipt:${value.getString("package")}", value.toString())
        check(edit.commit()) { "update_state_unavailable" }
    }
    fun begin(target: String, hash: String, id: String, mode: String = "interactive"): JSONObject = synchronized(lock) {
        require(id.matches(Regex("[a-f0-9]{32}"))) { "invalid_update_id" }
        require(mode in setOf("interactive", "silent")) { "invalid_update_mode" }
        reconcile()
        record()?.let { old ->
            if (old.getString("id") == id) {
                check(old.getString("package") == target && old.getString("sha256") == hash && old.optString("mode", "interactive") == mode) { "update_id_conflict" }
                return@synchronized old
            }
            check(old.getString("state") !in UpdatePolicy.pending && old.getString("state") != "unknown") { "update_already_pending" }
        }
        val found = checkNotNull(cached(target)) { "check_updates_first" }
        check(System.currentTimeMillis() - found.getLong("checked_at") in 0..86_400_000L) { "update_check_expired" }
        val selected = candidate(found)
        check(selected.sha256 == hash && selected.code > installed(target)) { "update_candidate_changed_or_not_newer" }
        check(trustedInstalled(target)) { "installed_signer_mismatch" }
        val value = selected.json().put("schema", 1).put("id", id).put("approved_at", System.currentTimeMillis())
            .put("changed_at", System.currentTimeMillis()).put("session", -1).put("state", "permission_required").put("error", "")
            .put("mode", mode).put("backend", if (mode == "silent") "shizuku" else "package_installer")
        save(value); value
    }
    fun reconcile() = synchronized(lock) {
        val value = record() ?: return@synchronized
        if (value.getString("state") !in UpdatePolicy.pending && value.getString("state") != "unknown") return@synchronized
        val target = value.getString("package"); val code = installed(target); val expected = value.getLong("code")
        when {
            code == expected && trustedInstalled(target) -> change(value.getString("id"), "installed")
            code > expected && trustedInstalled(target) -> change(value.getString("id"), "superseded")
            value.getString("state") in setOf("permission_required", "ready") && System.currentTimeMillis() - value.getLong("approved_at") !in 0..1_800_000L -> change(value.getString("id"), "expired")
            value.getString("state") == "downloading" && !UpdateService.active && System.currentTimeMillis() - value.getLong("changed_at") > 5000 -> change(value.getString("id"), "interrupted", "download_interrupted")
            value.getString("state") in setOf("installing", "waiting_user", "unknown") &&
                value.optString("mode") != "silent" &&
                context.packageManager.packageInstaller.getSessionInfo(value.getInt("session")) == null &&
                System.currentTimeMillis() - value.getLong("changed_at") > 120_000 -> change(value.getString("id"), "failed", "install_session_ended_without_update")
        }
    }
    fun status(target: String): JSONObject = synchronized(lock) {
        require(target in UpdatePolicy.packages)
        reconcile()
        val current = record()?.takeIf { it.getString("package") == target }
            ?: prefs.getString("receipt:$target", null)?.let(::JSONObject)
        JSONObject().put("package", target).put("installed_code", installed(target))
            .put("trusted", trustedInstalled(target)).put("candidate", cached(target) ?: JSONObject.NULL)
            .put("attempt", current ?: JSONObject.NULL).put("install_permission", context.packageManager.canRequestPackageInstalls())
            .put("silent_supported", SilentUpdate.backend != null).put("silent_ready", SilentUpdate.ready(context))
    }
}

object UpdateSource {
    fun connection(url: String): HttpsURLConnection {
        check(url.startsWith(UpdatePolicy.BASE)) { "update_source_not_allowed" }
        return (URL(url).openConnection() as HttpsURLConnection).apply {
            instanceFollowRedirects = false; connectTimeout = 10_000; readTimeout = 15_000
            useCaches = false; setRequestProperty("Cache-Control", "no-cache")
        }
    }
    fun check(context: Context, target: String): JSONObject {
        require(target in UpdatePolicy.packages)
        val wire = connection(UpdatePolicy.BASE + "manifest.json")
        val text = try {
            check(wire.responseCode == 200) { "update_server_unavailable" }
            wire.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream(); val chunk = ByteArray(4096)
                while (true) { val count = input.read(chunk); if (count < 0) break; check(output.size() + count <= 65_536) { "update_manifest_too_large" }; output.write(chunk, 0, count) }
                output.toString("UTF-8")
            }
        } finally { wire.disconnect() }
        val manifest = JSONObject(text)
        require(manifest.getInt("schema") == 1 && manifest.getString("channel") == "internal" && manifest.getString("source").matches(Regex("[a-f0-9]{40}"))) { "invalid_update_manifest" }
        val entries = manifest.getJSONArray("packages"); require(entries.length() in 1..2) { "invalid_update_packages" }
        val all = (0 until entries.length()).map { candidate(entries.getJSONObject(it)) }
        require(all.map { it.packageName }.distinct().size == all.size) { "duplicate_update_package" }
        val selected = checkNotNull(all.singleOrNull { it.packageName == target }) { "update_not_published" }
        val store = UpdateStore(context); store.remember(selected)
        return store.status(target).put("available", selected.code > store.installed(target))
    }
    fun open(context: Context) = context.startActivity(Intent(context, UpdateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
