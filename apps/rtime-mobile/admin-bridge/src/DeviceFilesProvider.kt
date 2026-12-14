// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import org.json.JSONObject
import site.rtime.mobile.platform.CompanionContract
import java.util.UUID

/** The recording app gets a read-only descriptor, never shell credentials or private paths. */
class DeviceFilesProvider : ContentProvider() {
    override fun onCreate() = true
    private fun checked() = checkNotNull(context).also { CompanionContract.caller(it); DeviceCommands.localAllowed(it) }
    private fun args(uri: Uri): JSONObject {
        require(uri.authority == CompanionContract.filesUri.authority && uri.path == "/read") { "invalid_file_uri" }
        return JSONObject().put("package", CompanionContract.REMOTE).put("root", uri.getQueryParameter("root"))
            .put("path", uri.getQueryParameter("path")).put("version", uri.getQueryParameter("version"))
    }
    private fun request(capability: String, args: JSONObject) = JSONObject().put("id", UUID.randomUUID().toString().replace("-", ""))
        .put("expires_at_ms", System.currentTimeMillis()+30_000).put("capability", capability).put("args", args)
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val context = checked(); require(mode == "r") { "read_only" }
        return AdminBackend.openFile(context, request("files.stat", args(uri))) { DeviceCommands.localAllowed(context) }
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): MatrixCursor {
        val context = checked(); val result = AdminBackend.execute(context, request("files.stat", args(uri))) { DeviceCommands.localAllowed(context) }
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        require(columns.all { it in setOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE) })
        return MatrixCursor(columns).apply { addRow(columns.map { if (it == OpenableColumns.DISPLAY_NAME) result.getString("name") else result.getLong("bytes") }.toTypedArray()) }
    }
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val context = checked(); require(method == "recording.library")
        val command = JSONObject(checkNotNull(extras?.getString("request")))
        return Bundle().apply { putString("result", DeviceCommands.execute(context, command) { DeviceCommands.localAllowed(context) }.toString()) }
    }
    override fun getType(uri: Uri): String { checked(); return "application/octet-stream" }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = error("read_only")
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = error("read_only")
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = error("read_only")
}
