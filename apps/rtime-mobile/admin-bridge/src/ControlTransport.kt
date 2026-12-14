// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class RemoteFailure(val code: Int, val reason: String) : Exception()
class RemoteCancelled : java.io.IOException()

/** Only carries typed messages; cancellation and timeouts never replay an action. */
class ControlTransport(private val settings: BridgeConnection) {
    companion object {
        // One UI poll, one file transfer and one local status query. Stuck DNS or
        // socket writes cannot grow an unbounded queue or freeze the supervisor.
        private val io=ThreadPoolExecutor(0,3,30,TimeUnit.SECONDS,SynchronousQueue<Runnable>(),
            {task -> Thread(task,"remote-network").apply {isDaemon=true}})
    }
    @Volatile private var connection: HttpURLConnection? = null
    @Volatile private var cancelled = false
    fun cancel() {
        cancelled = true
        val current=connection;connection=null
        // disconnect可能等底层I/O锁；网络/屏幕回调不能因此阻塞主线程。
        if(current!=null) Thread({runCatching {current.disconnect()}},"remote-cancel").apply {isDaemon=true;start()}
    }
    fun request(path: String, value: JSONObject, closing: Boolean = false, deadline: Long? = null): JSONObject {
        val timeoutMs = (if (closing) 5000L else 35_000L).let { limit ->
            deadline?.let { minOf(limit, it - android.os.SystemClock.elapsedRealtime()) } ?: limit
        }
        if (timeoutMs <= 0) throw java.net.SocketTimeoutException("transport_deadline")
        cancelled = false
        val future=try {io.submit(Callable {exchange(path,value,closing)})}
            catch(_:RejectedExecutionException) {throw java.io.IOException("transport_busy")}
        try {return future.get(timeoutMs,TimeUnit.MILLISECONDS)}
        catch(_:TimeoutException) {cancel();future.cancel(true);throw java.net.SocketTimeoutException("transport_deadline")}
        catch(_:InterruptedException) {cancel();future.cancel(true);Thread.currentThread().interrupt();throw RemoteCancelled()}
        catch(error:ExecutionException) {throw (error.cause as? Exception ?: java.io.IOException("transport_failed"))}
    }
    private fun exchange(path: String,value: JSONObject,closing: Boolean): JSONObject {
        if(cancelled)throw RemoteCancelled()
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= 2*1024*1024)
        val http = URL(settings.endpoint+path).openConnection() as HttpURLConnection
        connection = http
        try {
            http.requestMethod = "POST"; http.instanceFollowRedirects = false
            http.connectTimeout = if (closing) 2000 else 10_000
            http.readTimeout = if (closing) 2000 else 25_000
            http.setRequestProperty("Authorization", "Bearer "+settings.token())
            http.setRequestProperty("Content-Type", "application/json")
            http.setFixedLengthStreamingMode(bytes.size); http.doOutput = true
            http.outputStream.use { it.write(bytes) }
            val status = http.responseCode
            val buffer = ByteArrayOutputStream()
            val stream = if (status == 200) http.inputStream else http.errorStream
            stream?.use { input ->
                val chunk = ByteArray(8192)
                while (true) {
                    val n = input.read(chunk); if (n < 0) break
                    require(buffer.size()+n <= (if (status == 200) 2*1024*1024 else 4096))
                    buffer.write(chunk, 0, n)
                }
            }
            if (status != 200) {
                val reason = try { JSONObject(buffer.toString("UTF-8")).optString("error") } catch (_: Exception) { "http_error" }
                throw RemoteFailure(status, reason)
            }
            val result=JSONObject(buffer.toString("UTF-8"))
            if(!closing && !cancelled && rtime.mobile.module.remote_ui.RemoteRecovery.controlContact(path)) ControlSessionService.contactSucceeded()
            return result
        } catch (error: java.io.IOException) {
            if (cancelled) throw RemoteCancelled()
            throw error
        } finally { http.disconnect(); if (connection === http) connection = null }
    }
}
