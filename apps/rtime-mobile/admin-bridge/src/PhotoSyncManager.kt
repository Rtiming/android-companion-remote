// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.content.Context
import android.net.wifi.WifiManager
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import site.rtime.mobile.platform.SecureConnection
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

internal class PhotosConnection(context: Context) : SecureConnection(
    context,
    "",
    "photos-sync",
    "photos-connection",
    "photos-bootstrap.json"
)

internal object PhotoSyncManager {
    private val lock = Any()
    private val running = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)
    @Volatile private var currentState: JSONObject? = null

    private val imageExts = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "dng", "avif", "gif")
    private val videoExts = setOf("mp4", "mov", "mkv", "webm", "3gp", "m4v")

    private fun metaPrefs(context: Context) = context.getSharedPreferences("photos-meta", Context.MODE_PRIVATE)
    private fun statusFile(context: Context) = File(context.filesDir, "photo-sync-status.json")
    private fun cacheFile(context: Context) = File(context.filesDir, "photo-sync-cache.json")

    private fun saveJson(file: File, value: JSONObject) {
        val atomic = AtomicFile(file)
        val out = atomic.startWrite()
        try {
            out.write(value.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(out)
        } catch (e: Exception) {
            atomic.failWrite(out)
            throw e
        }
    }

    private fun loadJson(file: File): JSONObject = try {
        if (file.isFile) JSONObject(file.readText(Charsets.UTF_8)) else JSONObject()
    } catch (_: Exception) {
        JSONObject()
    }

    fun configure(context: Context, args: Map<String, String>): JSONObject {
        val conn = PhotosConnection(context)
        val endpoint = args.getValue("endpoint").trimEnd('/')
        val token = args.getValue("token")
        val deviceId = args.getValue("device_id")
        conn.save(endpoint, token)
        check(metaPrefs(context).edit().putString("device_id", deviceId).commit())
        return JSONObject()
            .put("configured", true)
            .put("endpoint", conn.endpoint)
            .put("device_id", deviceId)
    }

    fun status(context: Context): JSONObject {
        val conn = PhotosConnection(context)
        val deviceId = metaPrefs(context).getString("device_id", "xiaomi-15") ?: "xiaomi-15"
        val configured = conn.token().isNotBlank()
        val state = synchronized(lock) {
            currentState ?: loadJson(statusFile(context))
        }
        val out = JSONObject(state.toString())
        out.put("configured", configured)
        out.put("endpoint", conn.endpoint)
        out.put("device_id", deviceId)
        out.put("running", running.get())
        if (!out.has("state")) out.put("state", "idle")
        return out
    }

    fun cancel(context: Context): JSONObject {
        cancelRequested.set(true)
        return status(context).put("cancel_requested", true)
    }

    fun startSync(context: Context, args: Map<String, String>): JSONObject {
        val app = context.applicationContext
        val conn = PhotosConnection(app)
        val token = conn.token()
        check(token.isNotBlank()) { "photos_not_configured" }
        check(AdminBackend.enabled(app) && AdminBackend.ready()) { "admin_permission_required" }
        val endpoint = conn.endpoint
        val deviceId = metaPrefs(app).getString("device_id", "xiaomi-15") ?: "xiaomi-15"
        val folders = args.getValue("folders").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val kind = args.getValue("kind")
        val limit = args.getValue("limit").toInt()
        val since = args.getValue("since").toLong()

        synchronized(lock) {
            if (!running.compareAndSet(false, true)) {
                return status(app).put("already_running", true)
            }
            cancelRequested.set(false)
            val jobId = UUID.randomUUID().toString().replace("-", "")
            val now = System.currentTimeMillis()
            val state = JSONObject()
                .put("job_id", jobId)
                .put("state", "running")
                .put("folders", JSONArray(folders))
                .put("kind", kind)
                .put("limit", limit)
                .put("since", since)
                .put("scanned", 0)
                .put("skipped_existing", 0)
                .put("uploaded", 0)
                .put("duplicates", 0)
                .put("failed", 0)
                .put("bytes_uploaded", 0L)
                .put("albums_synced", JSONArray())
                .put("current_folder", "")
                .put("last_error", "")
                .put("started_at", now)
                .put("updated_at", now)
            currentState = state
            saveJson(statusFile(app), state)
            Thread({
                runSync(app, endpoint, token, deviceId, folders, kind, limit, since, state)
            }, "rtime-photo-sync").apply { isDaemon = true; start() }
            return status(app)
        }
    }

    private fun updateState(context: Context, state: JSONObject, block: (JSONObject) -> Unit) {
        synchronized(lock) {
            block(state)
            state.put("updated_at", System.currentTimeMillis())
            currentState = JSONObject(state.toString())
            try { saveJson(statusFile(context), state) } catch (_: Exception) { }
        }
    }

    private fun albumNameForFolder(folder: String): String = when {
        folder == "DCIM/Camera" -> "手机相机"
        folder == "DCIM/DJI Album" -> "DJI航拍"
        folder == "DCIM/DJI Export" -> "DJI导出"
        folder == "DCIM/Creative" -> "小米创作"
        folder == "DCIM/Screenshots" -> "手机截图"
        folder == "Pictures/WeiXin" -> "微信图片"
        folder == "Pictures/QQ" -> "QQ图片"
        folder == "Pictures/Lark" -> "飞书图片"
        folder.startsWith("Pictures/Gallery/owner/") -> folder.removePrefix("Pictures/Gallery/owner/").replace('/', '-')
        else -> folder.substringAfterLast('/')
    }

    private fun isoTime(millis: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(if (millis > 0L) millis else System.currentTimeMillis()))
    }

    private fun adminAllowed(context: Context) {
        check(!cancelRequested.get()) { "sync_cancelled" }
        check(AdminBackend.enabled(context) && AdminBackend.ready()) { "admin_permission_required" }
    }

    private fun listFolder(context: Context, folder: String, kind: String, since: Long): List<JSONObject> {
        val results = mutableListOf<JSONObject>()
        var offset = 0
        while (!cancelRequested.get()) {
            val req = JSONObject()
                .put("id", UUID.randomUUID().toString().replace("-", ""))
                .put("expires_at_ms", System.currentTimeMillis() + 60_000)
                .put("capability", "files.list")
                .put("args", JSONObject()
                    .put("package", "site.rtime.mobile.control")
                    .put("root", "shared")
                    .put("path", folder)
                    .put("offset", offset.toString()))
            val page = AdminBackend.execute(context, req) { adminAllowed(context) }
            val items = page.optJSONArray("items") ?: JSONArray()
            for (i in 0 until items.length()) {
                val item = items.getJSONObject(i)
                if (item.optBoolean("directory", false)) continue
                val name = item.optString("name", "")
                if (name.startsWith(".") || item.optLong("bytes", 0L) <= 0L) continue
                val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
                val ok = if (kind == "images") ext in imageExts else (ext in imageExts || ext in videoExts)
                if (!ok) continue
                val modified = item.optLong("modified", 0L)
                val captureTime = item.optLong("time", modified)
                if (since > 0L && captureTime < since && modified < since) continue
                results.add(item)
            }
            if (page.isNull("next")) break
            val next = page.optInt("next", -1)
            if (next <= offset || next > 20_000) break
            offset = next
        }
        return results
    }

    private fun openPfd(context: Context, path: String, version: String): ParcelFileDescriptor {
        val req = JSONObject()
            .put("id", UUID.randomUUID().toString().replace("-", ""))
            .put("expires_at_ms", System.currentTimeMillis() + 60_000)
            .put("capability", "files.stat")
            .put("args", JSONObject()
                .put("package", "site.rtime.mobile.control")
                .put("root", "shared")
                .put("path", path)
                .put("version", version))
        return AdminBackend.openFile(context, req) { adminAllowed(context) }
    }

    private fun computeSha1Hex(context: Context, path: String, version: String): String {
        val md = MessageDigest.getInstance("SHA-1")
        openPfd(context, path, version).use { pfd ->
            BufferedInputStream(FileInputStream(pfd.fileDescriptor), 65536).use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun httpJson(endpoint: String, token: String, method: String, path: String, body: JSONObject? = null): Pair<Int, String> {
        val conn = (URL(endpoint + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("x-api-key", token)
            setRequestProperty("Accept", "application/json")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) {
                val payload = body.toString().toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(payload.size)
                conn.outputStream.use { it.write(payload) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return code to text
        } finally {
            conn.disconnect()
        }
    }

    private fun fetchAlbums(endpoint: String, token: String): MutableMap<String, String> {
        val out = mutableMapOf<String, String>()
        val (code, text) = httpJson(endpoint, token, "GET", "/api/albums")
        if (code in 200..299 && text.isNotBlank()) {
            val arr = JSONArray(text)
            for (i in 0 until arr.length()) {
                val row = arr.getJSONObject(i)
                val name = row.optString("albumName", "")
                val id = row.optString("id", "")
                if (name.isNotEmpty() && id.isNotEmpty()) out[name] = id
            }
        }
        return out
    }

    private fun ensureAlbum(endpoint: String, token: String, albums: MutableMap<String, String>, albumName: String): String? {
        albums[albumName]?.let { return it }
        val (code, text) = httpJson(endpoint, token, "POST", "/api/albums", JSONObject().put("albumName", albumName))
        if (code in 200..299 && text.isNotBlank()) {
            val id = JSONObject(text).optString("id", "")
            if (id.isNotEmpty()) {
                albums[albumName] = id
                return id
            }
        }
        return null
    }

    private fun addAssetsToAlbum(endpoint: String, token: String, albumId: String, assetIds: List<String>) {
        if (assetIds.isEmpty()) return
        for (chunk in assetIds.distinct().chunked(50)) {
            httpJson(endpoint, token, "PUT", "/api/albums/$albumId/assets", JSONObject().put("ids", JSONArray(chunk)))
        }
    }

    private fun bulkCheck(endpoint: String, token: String, id: String, sha1Hex: String): Pair<String, String?> {
        val body = JSONObject().put("assets", JSONArray().put(JSONObject().put("id", id).put("checksum", sha1Hex)))
        val (code, text) = httpJson(endpoint, token, "POST", "/api/assets/bulk-upload-check", body)
        if (code in 200..299 && text.isNotBlank()) {
            val results = JSONObject(text).optJSONArray("results")
            if (results != null && results.length() > 0) {
                val row = results.getJSONObject(0)
                return row.optString("action", "accept") to row.optString("assetId", "").ifEmpty { null }
            }
        }
        return "accept" to null
    }

    private fun uploadAsset(
        context: Context,
        endpoint: String,
        token: String,
        deviceId: String,
        item: JSONObject,
        sha1Hex: String
    ): Pair<String, String> {
        val relPath = item.getString("path")
        val fileName = item.getString("name").replace("\"", "_")
        val fileSize = item.getLong("bytes")
        val version = item.getString("version")
        val modified = item.optLong("modified", System.currentTimeMillis())
        val captureTime = item.optLong("time", modified)
        val deviceAssetId = "$relPath|$fileSize|$modified"

        val boundary = "----RtimePhotoBoundary${UUID.randomUUID().toString().replace("-", "")}"
        val prefix = ByteArrayOutputStream().apply {
            fun field(k: String, v: String) {
                write("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n".toByteArray(Charsets.UTF_8))
            }
            field("deviceAssetId", deviceAssetId)
            field("deviceId", deviceId)
            field("fileCreatedAt", isoTime(captureTime))
            field("fileModifiedAt", isoTime(modified))
            write("--$boundary\r\nContent-Disposition: form-data; name=\"assetData\"; filename=\"$fileName\"\r\nContent-Type: application/octet-stream\r\n\r\n".toByteArray(Charsets.UTF_8))
        }.toByteArray()
        val suffix = "\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8)
        val totalLen = prefix.size.toLong() + fileSize + suffix.size.toLong()

        val conn = (URL("$endpoint/api/assets").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 300_000
            setRequestProperty("x-api-key", token)
            setRequestProperty("x-immich-checksum", sha1Hex)
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setFixedLengthStreamingMode(totalLen)
        }
        try {
            openPfd(context, relPath, version).use { pfd ->
                DataOutputStream(conn.outputStream).use { out ->
                    out.write(prefix)
                    BufferedInputStream(FileInputStream(pfd.fileDescriptor), 65536).use { input ->
                        val buf = ByteArray(65536)
                        var copied = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            copied += n
                        }
                        check(copied == fileSize) { "file_size_changed_during_upload" }
                    }
                    out.write(suffix)
                    out.flush()
                }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            check(code in 200..299) { "upload_http_$code" }
            val json = JSONObject(text)
            return json.getString("id") to json.optString("status", "created")
        } finally {
            conn.disconnect()
        }
    }

    private fun runSync(
        context: Context,
        endpoint: String,
        token: String,
        deviceId: String,
        folders: List<String>,
        kind: String,
        limit: Int,
        since: Long,
        state: JSONObject
    ) {
        val cache = loadJson(cacheFile(context))
        var cacheDirty = 0
        var processedNew = 0
        val syncedAlbums = linkedSetOf<String>()
        val wakeLock = context.getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Rtime:PhotoSync")
            .apply { setReferenceCounted(false); acquire(10 * 60 * 1000L) }
        var wakeRenewedAt = SystemClock.elapsedRealtime()
        fun keepAwake() {
            val now = SystemClock.elapsedRealtime()
            if (now - wakeRenewedAt >= 3 * 60 * 1000L || !wakeLock.isHeld) {
                wakeLock.acquire(10 * 60 * 1000L)
                wakeRenewedAt = now
            }
        }
        val wifiLock = runCatching {
            val wm = context.applicationContext.getSystemService(WifiManager::class.java)
            @Suppress("DEPRECATION")
            wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "Rtime:PhotoSyncWifi")
                .apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        try {
            val albums = fetchAlbums(endpoint, token)
            for (folder in folders) {
                if (cancelRequested.get()) break
                if (limit > 0 && processedNew >= limit) break
                updateState(context, state) { it.put("current_folder", folder) }
                val items = try {
                    listFolder(context, folder, kind, since)
                } catch (e: Exception) {
                    updateState(context, state) {
                        it.put("failed", it.optInt("failed", 0) + 1)
                        it.put("last_error", "list_${folder}: ${e.message ?: e.javaClass.simpleName}".take(160))
                    }
                    continue
                }
                val albumName = albumNameForFolder(folder)
                val pendingAlbumAssets = mutableListOf<String>()
                var albumId: String? = albums[albumName]

                for (item in items) {
                    if (cancelRequested.get()) break
                    keepAwake()
                    if (limit > 0 && processedNew >= limit) break
                    val relPath = item.getString("path")
                    val bytes = item.getLong("bytes")
                    val modified = item.optLong("modified", 0L)
                    val version = item.getString("version")
                    val cacheKey = "$relPath|$bytes|$modified"

                    updateState(context, state) { it.put("scanned", it.optInt("scanned", 0) + 1) }

                    val cachedId = cache.optString(cacheKey, "")
                    if (cachedId.isNotEmpty()) {
                        updateState(context, state) { it.put("skipped_existing", it.optInt("skipped_existing", 0) + 1) }
                        continue
                    }

                    var lastErr: Exception? = null
                    var done = false
                    for (attempt in 0..1) {
                        if (cancelRequested.get()) break
                        try {
                            val sha1Hex = computeSha1Hex(context, relPath, version)
                            val (action, existingAssetId) = bulkCheck(endpoint, token, cacheKey, sha1Hex)
                            val assetId = if (action == "reject" && !existingAssetId.isNullOrEmpty()) {
                                updateState(context, state) { it.put("duplicates", it.optInt("duplicates", 0) + 1) }
                                existingAssetId
                            } else {
                                val (id, uploadStatus) = uploadAsset(context, endpoint, token, deviceId, item, sha1Hex)
                                updateState(context, state) {
                                    if (uploadStatus == "duplicate") {
                                        it.put("duplicates", it.optInt("duplicates", 0) + 1)
                                    } else {
                                        it.put("uploaded", it.optInt("uploaded", 0) + 1)
                                        it.put("bytes_uploaded", it.optLong("bytes_uploaded", 0L) + bytes)
                                    }
                                }
                                id
                            }
                            cache.put(cacheKey, assetId)
                            cacheDirty++
                            pendingAlbumAssets.add(assetId)
                            processedNew++
                            done = true
                            break
                        } catch (e: Exception) {
                            lastErr = e
                            if (attempt == 0 && !cancelRequested.get()) {
                                try { Thread.sleep(2000) } catch (_: InterruptedException) { break }
                            }
                        }
                    }
                    if (!done && !cancelRequested.get()) {
                        updateState(context, state) {
                            it.put("failed", it.optInt("failed", 0) + 1)
                            it.put("last_error", "${relPath}: ${lastErr?.message ?: lastErr?.javaClass?.simpleName ?: "error"}".take(160))
                        }
                    }
                    if (pendingAlbumAssets.size >= 25) {
                        if (albumId == null) albumId = ensureAlbum(endpoint, token, albums, albumName)
                        if (albumId != null) {
                            addAssetsToAlbum(endpoint, token, albumId, pendingAlbumAssets)
                            syncedAlbums.add(albumName)
                        }
                        pendingAlbumAssets.clear()
                    }
                    if (cacheDirty >= 10) {
                        try { saveJson(cacheFile(context), cache) } catch (_: Exception) { }
                        cacheDirty = 0
                    }
                }
                if (pendingAlbumAssets.isNotEmpty()) {
                    if (albumId == null) albumId = ensureAlbum(endpoint, token, albums, albumName)
                    if (albumId != null) {
                        addAssetsToAlbum(endpoint, token, albumId, pendingAlbumAssets)
                        syncedAlbums.add(albumName)
                    }
                    pendingAlbumAssets.clear()
                }
                if (cacheDirty > 0) {
                    try { saveJson(cacheFile(context), cache) } catch (_: Exception) { }
                    cacheDirty = 0
                }
                updateState(context, state) { it.put("albums_synced", JSONArray(syncedAlbums.toList())) }
            }
            val finalState = if (cancelRequested.get()) "cancelled" else "completed"
            updateState(context, state) {
                it.put("state", finalState)
                it.put("current_folder", "")
                it.put("albums_synced", JSONArray(syncedAlbums.toList()))
            }
        } catch (e: Exception) {
            updateState(context, state) {
                it.put("state", "failed")
                it.put("last_error", (e.message ?: e.javaClass.simpleName).take(160))
            }
        } finally {
            if (cacheDirty > 0) {
                try { saveJson(cacheFile(context), cache) } catch (_: Exception) { }
            }
            runCatching { if (wifiLock?.isHeld == true) wifiLock.release() }
            runCatching { if (wakeLock.isHeld) wakeLock.release() }
            running.set(false)
        }
    }
}
