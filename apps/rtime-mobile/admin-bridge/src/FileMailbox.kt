// SPDX-License-Identifier: AGPL-3.0-only
package site.rtime.mobile.control

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import rtime.mobile.module.file_transfer.FilePolicy
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID

/** Replaceable transport is a normal port; instrumentation fixtures never enter this APK. */
interface FileWire { @Throws(java.io.IOException::class) fun request(action: String, body: JSONObject): JSONObject }
class RecoveringFileWire(private val delegate: FileWire,private val stopped: ()->Boolean):FileWire {
    override fun request(action: String,body: JSONObject):JSONObject {
        require(action in setOf("open","status","chunk","complete","read","list","delete")) {"file_route_not_retryable"}
        for(attempt in 0..2) {
            if(stopped())throw InterruptedException()
            try {return delegate.request(action,body)}
            catch(error:java.io.IOException) {if(attempt==2)throw error}
            catch(error:RemoteFailure) {if(attempt==2 || (error.code!=429 && error.code<500))throw error}
            Thread.sleep(1000L shl attempt)
        }
        error("unreachable")
    }
}
class FileMailbox(private val context: Context) {
    companion object { private val lock=Any();private val processing=Any() }
    private val root=File(context.filesDir,"file-mailbox").apply {mkdirs()}
    private fun path(id: String,suffix: String)=File(root,FilePolicy.identity(id)+suffix)
    private fun read(id: String)=JSONObject(path(id,".json").readText())
    private fun save(row: JSONObject) = synchronized(lock) {
        val file=path(row.getString("id"),".json")
        val atomic=android.util.AtomicFile(file)
        val out=atomic.startWrite()
        try {out.write(row.toString().toByteArray());atomic.finishWrite(out)}
        catch(e:Exception) {atomic.failWrite(out);throw e}
    }
    fun list(): JSONArray = synchronized(lock) {
        val now=System.currentTimeMillis()
        val rows=root.listFiles().orEmpty().filter {it.name.endsWith(".json")}.map {JSONObject(it.readText())}
        JSONArray(rows.filter {
            val fresh=now-it.getLong("created")<=FilePolicy.retention
            if(!fresh){path(it.getString("id"),".part").delete();path(it.getString("id"),".json").delete()}
            fresh
        }.sortedByDescending {it.getLong("created")})
    }
    private fun reserve(row: JSONObject) = synchronized(lock) {
        val now=System.currentTimeMillis()
        root.listFiles().orEmpty().filter {it.name.endsWith(".json")}.forEach {
            val old=JSONObject(it.readText())
            if(now-old.getLong("created")>FilePolicy.retention) {path(old.getString("id"),".part").delete();it.delete()}
        }
        val rows=list();check(rows.length()<64) {"local_queue_full"}
        var total=0L;var pending=0
        for(i in 0 until rows.length()) {
            val r=rows.getJSONObject(i);val cancelled=r.getString("state")=="cancelled"
            total+=if(cancelled)path(r.getString("id"),".part").length() else r.getLong("bytes")
            if(r.getString("state") !in setOf("uploaded","saved","cancelled"))pending++
        }
        val needed=row.optLong("declared",row.getLong("bytes")).coerceAtLeast(0)
        check(pending<8 && total+row.getLong("bytes")<=FilePolicy.budget && root.usableSpace>needed+32*1024*1024) {"file_space_or_queue_limit"}
        save(row)
    }
    fun enqueue(uri: Uri): String {
        require(uri.scheme=="content") {"choose_a_content_document"}
        var name="文件";var size=-1L
        context.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE),null,null,null)?.use {cursor ->
            if(cursor.moveToFirst()) {
                val n=cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);if(n>=0 && !cursor.isNull(n))name=cursor.getString(n)
                val s=cursor.getColumnIndex(OpenableColumns.SIZE);if(s>=0 && !cursor.isNull(s))size=cursor.getLong(s)
            }
        }
        FilePolicy.name(name);check(size<=FilePolicy.limit) {"file_over_512_mib"}
        val id=UUID.randomUUID().toString().replace("-","")
        reserve(JSONObject().put("id",id).put("name",name).put("bytes",if(size<0)FilePolicy.limit else size)
            .put("declared",size).put("source",uri.toString()).put("direction","from_phone").put("created",System.currentTimeMillis())
            .put("endpoint",BridgeConnection(context).endpoint)
            .put("state","importing").put("offset",0))
        return id
    }
    fun receive(remote: JSONObject): String {
        check(remote.getString("direction")=="to_phone" && remote.getString("state")=="ready")
        val id=FilePolicy.identity(remote.getString("id"));FilePolicy.name(remote.getString("name"))
        check(remote.getLong("bytes") in 0..FilePolicy.limit && Regex("[a-f0-9]{64}").matches(remote.getString("sha256")))
        synchronized(lock) {
            if(path(id,".json").exists()) {
                val old=read(id);check(old.getString("sha256")==remote.getString("sha256") && old.getString("direction")=="to_phone")
                return id
            }
            val row=JSONObject()
            for(key in listOf("id","name","bytes","sha256","direction"))row.put(key,remote.get(key))
            row.put("endpoint",BridgeConnection(context).endpoint).put("created",System.currentTimeMillis()).put("offset",0).put("state","receiving")
            reserve(row)
        }
        return id
    }
    fun pause(id: String) = synchronized(lock) { val row=read(id);if(row.getString("state") !in setOf("saved","uploaded","cancelled"))save(row.put("state","paused")) }
    fun requestDelete(remote: JSONObject) = synchronized(lock) {
        val id=FilePolicy.identity(remote.getString("id"));FilePolicy.name(remote.getString("name"))
        val row=if(path(id,".json").exists())read(id) else JSONObject().put("id",id).put("name",remote.getString("name"))
            .put("bytes",0).put("direction",remote.getString("direction")).put("offset",0).put("created",System.currentTimeMillis())
            .put("endpoint",BridgeConnection(context).endpoint)
        row.put("state","cancelled").put("cancel_pending",true).put("remote_deleted",false)
        if(path(id,".json").exists())save(row) else reserve(row)
    }
    fun retry(id: String) = synchronized(lock) {
        val row=read(id)
        if(row.getString("state") !in setOf("saved","uploaded","cancelled")) {
            val state=if(row.getString("direction")=="to_phone") "receiving" else if(row.has("sha256")) "queued" else "importing"
            save(row.put("state",state).removeError())
        }
    }
    private fun JSONObject.removeError(): JSONObject {remove("error");return this}
    fun forget(id: String) = synchronized(lock) {
        val row=read(id)
        check(row.getString("state") in setOf("saved","uploaded","paused","error","cancelled")) {"pause_before_removing"}
        path(id,".part").delete()
        if(row.optBoolean("cancel_pending")){row.remove("source");save(row)}else path(id,".json").delete()
        Unit
    }
    private fun active(id: String): Boolean = synchronized(lock) {path(id,".json").exists() && read(id).getString("state") !in setOf("paused","error","saved","uploaded","cancelled")}
    private fun update(id: String, block: (JSONObject)->Unit) = synchronized(lock) {
        if(path(id,".json").exists()) {val row=read(id);block(row);save(row)}
    }
    private fun digest(file: File): String = file.inputStream().use {input -> digestStream(input)}
    private fun digestStream(input: java.io.InputStream): String {
        val sha=MessageDigest.getInstance("SHA-256");val buffer=ByteArray(1024*1024)
        while(true) {val n=input.read(buffer);if(n<0)break;sha.update(buffer,0,n)}
        return sha.digest().joinToString("") {"%02x".format(it)}
    }
    /** Each retry queries the same ID and durable offset; no append based on guesses. */
    fun runPending(wire: FileWire) {
      synchronized(processing) {
        val queue=list()
        val entries=(0 until queue.length()).map {queue.getJSONObject(it)}.sortedByDescending {it.optBoolean("cancel_pending")}
        for(row in entries) {
            val id=row.getString("id")
            if(!active(id) && !row.optBoolean("cancel_pending"))continue
            try {
                check(row.getString("endpoint")==BridgeConnection(context).endpoint) {"transfer_endpoint_changed"}
                if(row.optBoolean("cancel_pending")) {
                    val receipt=wire.request("delete",JSONObject().put("id",id))
                    check(receipt.getBoolean("deleted") && receipt.getString("id")==id)
                    update(id) {it.put("cancel_pending",false).put("remote_deleted",true);it.remove("error")}
                    continue
                }
                if(row.getString("direction")=="from_phone") upload(id,wire) else download(id,wire)
            } catch(_: InterruptedException) {return}
            catch(error:Exception) {
                val kind=when(error) {
                    is RemoteFailure->if(error.code in setOf(401,403))"connection_authorization" else if(error.code==409)"transfer_conflict" else "remote_unavailable"
                    is java.io.IOException->"network_or_storage";is SecurityException->"file_permission";else->"protocol_or_file_changed"
                }
                android.util.Log.w("RtimeFiles","transfer_failure:"+error.javaClass.simpleName)
                update(id) {if(it.getString("state")=="cancelled")it.put("error",kind) else if(it.getString("state")!="paused")it.put("state","error").put("error",kind)}
            }
        }
      }
    }
    private fun upload(id: String,wire: FileWire) {
        var row=read(id);val file=path(id,".part")
        if(!row.has("sha256")) {
            val source=Uri.parse(row.getString("source"));var count=0L
            checkNotNull(context.contentResolver.openInputStream(source)).use {input ->
                FileOutputStream(file).use {out ->
                    val buffer=ByteArray(FilePolicy.chunk)
                    while(true) {
                        if(!active(id))return
                        val n=input.read(buffer);if(n<0)break
                        count+=n;check(count<=FilePolicy.limit && (row.getLong("declared")<0 || count<=row.getLong("declared")) && root.usableSpace>32*1024*1024) {"file_space_limit"}
                        out.write(buffer,0,n)
                    }
                    out.fd.sync()
                }
            }
            check(row.getLong("declared")==-1L || row.getLong("declared")==count) {"source_size_changed"}
            val sha=digest(file)
            update(id) {it.put("bytes",count).put("sha256",sha).put("state",if(it.getString("state")=="paused")"paused" else "queued");it.remove("source")}
            row=read(id)
        }
        if(!active(id))return
        val opened=wire.request("open",JSONObject().put("id",id).put("name",row.getString("name")).put("bytes",row.getLong("bytes")).put("sha256",row.getString("sha256")))
        var offset=opened.getLong("offset");check(offset in 0..file.length())
        RandomAccessFile(file,"r").use {input ->
            while(offset<file.length()) {
                if(!active(id))return
                input.seek(offset);val data=ByteArray(minOf(FilePolicy.chunk.toLong(),file.length()-offset).toInt());input.readFully(data)
                val sha=MessageDigest.getInstance("SHA-256").digest(data).joinToString("") {"%02x".format(it)}
                val answer=wire.request("chunk",JSONObject().put("id",id).put("offset",offset).put("data",Base64.encodeToString(data,Base64.NO_WRAP)).put("sha256",sha))
                check(answer.getLong("offset")==offset+data.size);offset=answer.getLong("offset")
                update(id) {it.put("offset",offset)}
            }
        }
        if(!active(id))return
        val receipt=wire.request("complete",JSONObject().put("id",id))
        check(receipt.getString("state")=="ready" && receipt.getString("sha256")==row.getString("sha256") && receipt.getLong("bytes")==file.length())
        update(id) {it.put("state","uploaded").put("offset",file.length())}
    }
    private fun download(id: String,wire: FileWire) {
        var row=read(id);val file=path(id,".part");var offset=row.getLong("offset")
        val remote=wire.request("status",JSONObject().put("id",id))
        check(remote.getString("state")=="ready" && remote.getString("sha256")==row.getString("sha256") && remote.getLong("bytes")==row.getLong("bytes"))
        RandomAccessFile(file,"rw").use {out ->
            check(out.length()>=offset);out.setLength(offset)
            while(offset<row.getLong("bytes")) {
                if(!active(id))return
                val chunk=wire.request("read",JSONObject().put("id",id).put("offset",offset))
                val data=Base64.decode(chunk.getString("data"),Base64.NO_WRAP)
                val sha=MessageDigest.getInstance("SHA-256").digest(data).joinToString("") {"%02x".format(it)}
                check(chunk.getString("id")==id && chunk.getLong("offset")==offset && data.isNotEmpty() && data.size<=FilePolicy.chunk &&
                    chunk.getLong("next")==offset+data.size && sha==chunk.getString("sha256") && offset+data.size<=row.getLong("bytes"))
                out.seek(offset);out.write(data);out.fd.sync();offset+=data.size
                update(id) {it.put("offset",offset)}
            }
        }
        check(digest(file)==row.getString("sha256")) {"file_hash_mismatch"}
        if(!active(id))return
        val resolver=context.contentResolver
        var destination=row.optString("destination")
        if(destination.isBlank()) {
            val uri=checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,ContentValues().apply {
                val extension=row.getString("name").substringAfterLast('.',"").lowercase(java.util.Locale.ROOT)
                put(MediaStore.MediaColumns.DISPLAY_NAME,row.getString("name"))
                put(MediaStore.MediaColumns.MIME_TYPE,android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH,"Download/Rtime");put(MediaStore.MediaColumns.IS_PENDING,1)
            }))
            destination=uri.toString();update(id) {it.put("destination",destination)}
        }
        val uri=Uri.parse(destination)
        // A publication reply can be lost. Never overwrite an already published
        // download on retry; verify and recover that exact URI instead.
        var published=false
        resolver.query(uri,arrayOf(MediaStore.MediaColumns.IS_PENDING),null,null,null)?.use {
            if(it.moveToFirst())published=it.getInt(0)==0
        }
        if(published) {
            check(checkNotNull(resolver.openInputStream(uri)).use {digestStream(it)}==row.getString("sha256"))
            update(id) {it.put("state","saved").put("offset",file.length())};return
        }
        checkNotNull(resolver.openOutputStream(uri,"wt")).use {out ->file.inputStream().use {it.copyTo(out,FilePolicy.chunk)}}
        check(checkNotNull(resolver.openInputStream(uri)).use {digestStream(it)}==row.getString("sha256"))
        check(resolver.update(uri,ContentValues().apply {put(MediaStore.MediaColumns.IS_PENDING,0)},null,null)==1)
        update(id) {it.put("state","saved").put("offset",file.length())}
    }
}
