// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import org.json.JSONObject

class FileTransferService : Service() {
    companion object {@Volatile var running=false;private set}
    @Volatile private var stopping=false
    @Volatile private var generation=0L
    private var worker: Thread?=null
    private var transport: ControlTransport?=null
    private var lastStartId=0
    override fun onBind(intent: Intent?): IBinder?=null
    override fun onCreate() {
        super.onCreate()
        running=true
        getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel("files","文件传输",NotificationManager.IMPORTANCE_LOW))
        val open=PendingIntent.getActivity(this,60,Intent(this,FileActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
        val stop=PendingIntent.getService(this,61,Intent(this,FileTransferService::class.java).setAction("pause"),PendingIntent.FLAG_IMMUTABLE)
        startForeground(60,Notification.Builder(this,"files").setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Rtime 文件传输").setContentText("正在收发所选文件；打开查看进度").setContentIntent(open).setOngoing(true)
            .addAction(Notification.Action.Builder(null,"暂停",stop).build()).build())
    }
    @Synchronized override fun onStartCommand(intent: Intent?, flags: Int,startId: Int): Int {
        lastStartId=startId
        if(intent?.action=="pause") {pause();return START_NOT_STICKY}
        generation++
        stopping=false
        if(worker?.isAlive!=true) {
            val wire=ControlTransport(BridgeConnection(this));transport=wire
            worker=Thread({
                try {
                    while(true) {
                        val observed=generation
                        FileMailbox(this).runPending(RecoveringFileWire(object:FileWire {
                            override fun request(action: String,body: JSONObject): JSONObject {
                                // File operations are idempotent under this exact ID,
                                // offset and hash. UI actions never use this retry path.
                                return wire.request("/v1/device/files/$action",body)
                            }
                        },{stopping}))
                        val finished=synchronized(this) {
                            if(stopping || observed==generation){worker=null;stopSelfResult(lastStartId);true}else false
                        }
                        if(finished)break
                    }
                } finally { synchronized(this) {if(worker===Thread.currentThread()){worker=null;stopSelfResult(lastStartId)}} }
            },"owner-file-transfer").apply {start()}
        }
        return START_NOT_STICKY
    }
    private fun pause() {
        stopping=true
        val store=FileMailbox(this);val rows=store.list()
        for(i in 0 until rows.length())store.pause(rows.getJSONObject(i).getString("id"))
        transport?.cancel();if(worker==null)stopSelf()
    }
    override fun onTimeout(startId: Int,fgsType: Int) {pause();stopSelf()}
    override fun onDestroy() {running=false;stopping=true;transport?.cancel();super.onDestroy()}
}
