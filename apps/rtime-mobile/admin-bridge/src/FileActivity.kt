// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

/** All selected URIs remain private; shares and system-picker results use the same queue. */
class FileActivity: Activity() {
    private val handler=Handler(Looper.getMainLooper())
    private var key=""
    private var incoming=JSONArray()
    private var loading=false
    private var foreground=false
    private var pendingStart=false
    private val removedRemote=mutableSetOf<String>()
    private val tick=object:Runnable {override fun run(){render();handler.postDelayed(this,1000)}}
    override fun onCreate(state: Bundle?) {
        super.onCreate(state);if(state==null)consume(intent);render()
    }
    override fun onNewIntent(intent: Intent) {super.onNewIntent(intent);setIntent(intent);consume(intent)}
    private fun toast(message: String) {Toast.makeText(this,message,Toast.LENGTH_LONG).show()}
    private fun background(block:()->Unit) {
        if(loading)return;loading=true
        Thread({try {block()}catch(error:Exception){handler.post {toast(when {
            error is SecurityException -> "文件授权已失效，请重新选择文件。"
            error is RemoteFailure && error.code in setOf(401,403) -> "连接授权失效，请检查远控连接配置。"
            else -> mapOf("file_selection_count" to "一次请选择1至8个文件。","file_over_512_mib" to "单个文件最多512MiB。",
                "file_space_or_queue_limit" to "空间不足或待传任务已满；请先清理暂存副本。","local_queue_full" to "手机暂存任务已满，请清理已完成的副本。",
                "invalid_file_name" to "文件名包含不支持的字符，请改名后选择。")[error.message] ?: "操作未完成，请检查文件授权、空间或连接后继续"
        })}}
            finally {handler.post {loading=false;key="";render()}}},"file-selection").start()
    }
    private fun consume(value: Intent) {
        if(value.action !in setOf(Intent.ACTION_SEND,Intent.ACTION_SEND_MULTIPLE))return
        val uris=if(value.action==Intent.ACTION_SEND_MULTIPLE)value.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
            else listOfNotNull(value.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        if(uris.isNotEmpty())enqueue(uris,value.flags,false)
        value.action=null
    }
    private fun enqueue(uris: List<Uri>,flags: Int,start: Boolean=true) = background {
        require(uris.size in 1..8) {"file_selection_count"}
        val store=FileMailbox(this)
        for(uri in uris) {
            require(uri.scheme=="content")
            if(flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION!=0)runCatching {contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION)}
            store.enqueue(uri)
        }
        if(start)handler.post {startTransfers()}
    }
    private fun startTransfers() {
        if(!foreground || isFinishing || isDestroyed){pendingStart=true;return}
        if(BridgeConnection(this).token().isBlank()){toast("请先在远控设置中配置连接");return}
        runCatching {startForegroundService(Intent(this,FileTransferService::class.java))}
            .onFailure {toast("文件已排队，请保持此页打开后继续传输")}
    }
    private fun pick() {startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
        .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),90)}
    override fun onActivityResult(request: Int,result: Int,data: Intent?) {
        super.onActivityResult(request,result,data)
        if(request!=90 || result!=RESULT_OK || data==null)return
        val uris=ArrayList<Uri>();data.data?.let {uris.add(it)}
        data.clipData?.let {clip -> for(i in 0 until clip.itemCount)if(!uris.contains(clip.getItemAt(i).uri))uris.add(clip.getItemAt(i).uri)}
        enqueue(uris,data.flags)
    }
    private fun refreshInbox()=background {
        val reply=ControlTransport(BridgeConnection(this)).request("/v1/device/files/list",JSONObject())
        val rows=reply.getJSONArray("files")
        handler.post {incoming=rows}
    }
    private fun deleteRemote(row: JSONObject) {
        AlertDialog.Builder(this).setTitle("删除接收端副本")
            .setMessage(row.getString("name")+"\n\n只删除这份接收端暂存，保留手机、电脑上的原件；正在传输的同一任务会先暂停。")
            .setNegativeButton("取消",null).setPositiveButton("删除这份副本") {_,_->background {
                FileMailbox(this).requestDelete(row)
                handler.post {startTransfers()}
            }}.show()
    }
    private fun render() {
        val rows=FileMailbox(this).list();val signature=rows.toString()+incoming.toString()+loading+FileTransferService.running
        if(key==signature)return;key=signature
        val layout=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(24,24,24,24)}
        fun text(value:String){layout.addView(TextView(this).apply {text=value;textSize=17f;setPadding(0,12,0,12)})}
        fun button(value:String,click:()->Unit){layout.addView(Button(this).apply {text=value;setOnClickListener {click()}})}
        text("文件收发")
        text("选文件或从其他应用分享到Rtime远控。单个文件最大512MiB，暂存7天；源文件保留。")
        button(if(loading)"正在处理…" else "选取文件并上传"){pick()}
        button("继续传输任务"){
            val mailbox=FileMailbox(this);val tasks=mailbox.list()
            for(i in 0 until tasks.length())mailbox.retry(tasks.getJSONObject(i).getString("id"))
            startTransfers()
        }
        button("刷新收件箱与接收端暂存"){refreshInbox()}
        text("手机传输任务")
        for(i in 0 until rows.length()) {
            val row=rows.getJSONObject(i);val id=row.getString("id");val state=row.getString("state")
            val label=mapOf("importing" to if(FileTransferService.running)"正在准备" else "等待准备",
                "queued" to if(FileTransferService.running)"正在上传" else "等待继续上传",
                "receiving" to if(FileTransferService.running)"正在接收" else "等待继续接收","uploaded" to "已回传并校验",
                "saved" to "已保存到下载目录","paused" to "已暂停","error" to "等待继续",
                "cancelled" to if(row.optBoolean("cancel_pending"))"已取消；接收端清理待确认" else "接收端副本已删除")[state]?:state
            if(row.optBoolean("remote_deleted"))removedRemote.add(id)
            text(row.getString("name")+"\n"+label+" · "+row.optLong("offset")+" / "+row.getLong("bytes")+" 字节")
            if(row.has("sha256"))text("SHA-256："+row.getString("sha256"))
            if(row.has("error"))text(mapOf("connection_authorization" to "连接授权失效，请检查远控连接配置。",
                "transfer_conflict" to "原任务与接收端不一致，已停止，请保留任务检查。",
                "file_permission" to "所选文件的读取授权已失效，请重新选择。",
                "network_or_storage" to "连接或存储未完成，请检查后继续原任务。")[row.optString("error")] ?: "传输未完成，请检查文件状态、空间和连接后继续。")
            if(state in setOf("paused","error"))button("继续："+row.getString("name")){FileMailbox(this).retry(id);startTransfers()}
            else if(state=="cancelled" && row.optBoolean("cancel_pending"))button("继续清理接收端："+row.getString("name")){startTransfers()}
            else if(state !in setOf("saved","uploaded","cancelled"))button("暂停："+row.getString("name")){FileMailbox(this).pause(id)}
            if(state in setOf("paused","error","saved","uploaded","cancelled"))button("清除本机暂存副本："+row.getString("name")){FileMailbox(this).forget(id)}
            if(state=="saved")button("打开已保存文件："+row.getString("name")){
                runCatching {val uri=Uri.parse(row.getString("destination"));startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri,contentResolver.getType(uri) ?: "application/octet-stream").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))}
                    .onFailure {toast("没有可打开此文件的应用，文件仍在下载目录")}
            }
        }
        if(incoming.length()>0)text("接收端暂存 · 可释放未完成任务名额")
        for(i in 0 until incoming.length()) {
            val row=incoming.getJSONObject(i)
            if(row.getString("id") in removedRemote)continue
            val ready=row.getString("state")=="ready"
            text(row.getString("name")+"\n"+(if(ready)"已完整接收" else "尚未完整接收")+" · "+row.getLong("offset")+" / "+row.getLong("bytes")+" 字节")
            if(ready && row.getString("direction")=="to_phone")button("保存到下载目录："+row.getString("name")){background {val store=FileMailbox(this);val id=store.receive(row);store.retry(id);handler.post {startTransfers()}}}
            button("删除接收端副本："+row.getString("name")){deleteRemote(row)}
        }
        button("返回远控"){startActivity(Intent(this,BridgeActivity::class.java));finish()}
        val scroll=ScrollView(this).apply {
            addView(layout)
            setOnApplyWindowInsetsListener {view,insets ->
                val bars=insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                view.setPadding(bars.left,bars.top,bars.right,bars.bottom);insets
            }
        }
        setContentView(scroll);scroll.requestApplyInsets()
        window.decorView.post {
            val light=android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(light,light)
        }
    }
    override fun onResume(){super.onResume();foreground=true;handler.post(tick);if(pendingStart){pendingStart=false;startTransfers()}}
    override fun onPause(){foreground=false;handler.removeCallbacks(tick);super.onPause()}
}
