// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.app.Application
import android.content.Context
import org.json.JSONObject
import site.rtime.mobile.update.SilentUpdate
import site.rtime.mobile.update.SilentUpdateBackend
import java.io.File

class BridgeApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        SilentUpdate.backend = object : SilentUpdateBackend {
            override fun ready(context: Context): Boolean = runCatching {
                check(RemoteSettings(context).enabled) { "remote_closed" }
                DeviceCommands.localAllowed(context)
            }.isSuccess
            override fun install(context: Context, record: JSONObject, file: File): JSONObject {
                return AdminBackend.install(context, record, file) {
                    check(ready(context)) { "silent_update_permission_required" }
                }
            }
        }
    }
}
