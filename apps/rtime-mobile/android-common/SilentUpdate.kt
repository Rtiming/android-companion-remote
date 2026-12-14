// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.update

import android.content.Context
import org.json.JSONObject
import java.io.File

/** The owner-only composition root supplies this. No privilege SDK enters the shared shell. */
interface SilentUpdateBackend {
    fun ready(context: Context): Boolean
    fun install(context: Context, record: JSONObject, file: File): JSONObject
}

object SilentUpdate {
    @Volatile var backend: SilentUpdateBackend? = null
    fun ready(context: Context) = runCatching { backend?.ready(context) == true }.getOrDefault(false)
    fun commit(context: Context, record: JSONObject, file: File, attempting: () -> Unit) {
        val executor = checkNotNull(backend) { "silent_update_not_supported" }
        check(executor.ready(context)) { "silent_update_permission_required" }
        val store = UpdateStore(context); val id = record.getString("id")
        // Persist before crossing into the shell process, including for self-replacement.
        store.change(id, "installing")
        attempting()
        val result = executor.install(context, record, file)
        store.reconcile()
        if (store.record()?.optString("state") in setOf("installed", "superseded")) return
        when (result.optString("state")) {
            "failed" -> store.change(id, "failed", result.optString("error", "silent_install_failed"))
            else -> store.change(id, "unknown", "install_result_pending")
        }
    }
}
