package com.hentaipark.hentai_park

import android.content.Context
import android.util.AtomicFile
import com.it_nomads.fluttersecurestorage.FlutterSecureStorage
import com.it_nomads.fluttersecurestorage.FlutterSecureStorageConfig
import com.it_nomads.fluttersecurestorage.SecurePreferencesCallback
import java.io.File
import java.io.FileNotFoundException
import java.net.URI
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.Request
import uniffi.park_ffi.TavernOutput

internal object TavernService {
    private val configLock=Mutex()
    private fun file(context:Context)=AtomicFile(File(context.filesDir,"park/tavern_api.json"))
    private fun read(context:Context):JSONObject = try {
        file(context).openRead().bufferedReader().use { JSONObject(it.readText()) }
    } catch (_:FileNotFoundException) { JSONObject() }
    suspend fun config(context:Context)=withContext(Dispatchers.IO) { configLock.withLock { read(context) } }
    private suspend fun vault(context:Context):FlutterSecureStorage = suspendCancellableCoroutine { continuation->
        val backend=FlutterSecureStorage(context.applicationContext)
        backend.initialize(FlutterSecureStorageConfig(mapOf("resetOnError" to false)),object: SecurePreferencesCallback<Void> {
            override fun onSuccess(result:Void?) { continuation.resume(backend) }
            override fun onError(error:Exception) { continuation.resumeWithException(error) }
        })
    }
    private fun validate(base:String,model:String) {
        val uri=URI(base)
        require(base.length<=2048 && !uri.host.isNullOrBlank() && uri.userInfo==null && uri.query==null && uri.fragment==null)
        require(uri.scheme=="https" || uri.scheme=="http" && uri.host in listOf("localhost","127.0.0.1","[::1]"))
        require(model.isNotBlank() && model.length<=200)
    }
    suspend fun save(context:Context,endpoint:String,model:String,key:String,clear:Boolean)=withContext(Dispatchers.IO) {
        val base=endpoint.trim().trimEnd('/')
        validate(base,model)
        require(key.length<=4096 && key.none {it.code<32 || it.code==127})
        configLock.withLock {
            val next=read(context)
            val old=next.optString("secretRef")
            var ref=old.takeIf { !clear && next.optString("baseUrl")==base }.orEmpty()
            require(!base.startsWith("http:") || (ref.isEmpty() && key.isBlank()))
            val backend=if(key.isNotBlank() || old.isNotEmpty() && old!=ref) vault(context) else null
            if(key.isNotBlank()) {
                ref="tavern_api_"+UUID.randomUUID()
                backend!!.write(backend.addPrefixToKey(ref),key.trim())
            }
            next.put("baseUrl",base).put("model",model.trim()).put("secretRef",ref)
            val dest=file(context)
            try {
                val out=dest.startWrite()
                try {out.write(next.toString().toByteArray());dest.finishWrite(out)}
                catch(error:Exception) {dest.failWrite(out);throw error}
            } catch(error:Exception) {
                if(ref.isNotEmpty() && ref!=old) backend?.delete(backend.addPrefixToKey(ref))
                throw error
            }
            if(old.isNotEmpty() && old!=ref) backend?.delete(backend.addPrefixToKey(old))
        }
    }
    suspend fun generate(context:Context,prefs:ReaderPreferences,messages:JSONArray,receive:suspend (String)->Unit)=coroutineScope {
        val (config,key)=withContext(Dispatchers.IO) {configLock.withLock {
            val c=read(context)
            val endpoint=c.optString("baseUrl")
            validate(endpoint,c.optString("model"))
            val ref=c.optString("secretRef")
            require(ref.isEmpty() || ref.startsWith("tavern_api_") && endpoint.startsWith("https://"))
            c to if(ref.isEmpty()) "" else vault(context).let {it.read(it.addPrefixToKey(ref)) ?: error("missing_key")}
        }}
        val request=Request()
        val watcher=launch(start=CoroutineStart.UNDISPATCHED) {try {awaitCancellation()} finally { request.cancel() }}
        val deltas=Channel<String>(Channel.UNLIMITED)
        val consumer=launch {for(text in deltas) receive(text)}
        try {
            withContext(Dispatchers.IO) {
                AndroidSources.get(context,prefs.proxy).generateTavern(config.getString("baseUrl"),config.getString("model"),key,
                    messages.toString(),config.optDouble("temperature",0.7),config.optInt("maxTokens",4096).toUInt(),request,
                    object:TavernOutput {override fun delta(text:String) {deltas.trySend(text)} })
            }
        } finally {
            deltas.close()
            withContext(NonCancellable) {watcher.cancelAndJoin();consumer.join();request.close()}
        }
    }
}
