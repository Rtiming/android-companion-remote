// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.platform

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import org.json.JSONObject

/** Explicit same-signer IPC between our two apps; never reflects arbitrary provider methods. */
object CompanionContract {
    const val RECORDING = "site.rtime.mobile"
    const val REMOTE = "site.rtime.mobile.control"
    const val PERMISSION = "site.rtime.mobile.control.COMPANION"
    val recordingUri: Uri get() = Uri.parse("content://site.rtime.mobile.commands")
    val filesUri: Uri get() = Uri.parse("content://site.rtime.mobile.control.files")
    fun caller(context: Context) {
        val uid = Binder.getCallingUid()
        val packages = context.packageManager.getPackagesForUid(uid).orEmpty()
        check(packages.any { it == RECORDING || it == REMOTE } && context.packageManager.checkSignatures(context.applicationInfo.uid, uid) == PackageManager.SIGNATURE_MATCH) { "companion_not_trusted" }
    }
    fun call(context: Context, uri: Uri, method: String, request: JSONObject): JSONObject {
        val target = if (uri.authority == recordingUri.authority) RECORDING else if (uri.authority == filesUri.authority) REMOTE else error("provider_not_allowed")
        check(context.packageManager.checkSignatures(context.packageName, target) == PackageManager.SIGNATURE_MATCH) { "companion_update_required" }
        val extras = Bundle().apply { putString("request", request.toString()) }
        val answer = context.contentResolver.call(uri, method, null, extras)
        return JSONObject(checkNotNull(answer?.getString("result")) { "companion_update_required" })
    }
}
