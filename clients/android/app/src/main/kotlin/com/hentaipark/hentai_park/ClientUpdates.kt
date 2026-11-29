package com.hentaipark.hentai_park

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import org.json.JSONObject
import uniffi.park_ffi.*

@Composable
internal fun ClientUpdates(prefs:ReaderPreferences,manual:Int,homeVisible:Boolean,manualVisible:Boolean,onReview:(List<PluginChange>)->Unit) {
    val context=LocalContext.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var resumed by remember {mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))}
    DisposableEffect(lifecycle) {
        val observer=LifecycleEventObserver{_,_->resumed=lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)}
        lifecycle.addObserver(observer)
        onDispose{lifecycle.removeObserver(observer)}
    }
    val current=remember{context.packageManager.getPackageInfo(context.packageName,0).versionName.orEmpty()}
    val scope=rememberCoroutineScope()
    var release by remember{mutableStateOf<AppRelease?>(null)}
    var pending by remember{mutableStateOf(emptyList<PluginChange>())}
    var notice by remember{mutableStateOf<String?>(null)}
    var loading by remember{mutableStateOf(false)}
    var settings by remember{mutableStateOf(false)}
    var manualCheck by remember{mutableIntStateOf(0)}
    var sessionManual by remember{mutableStateOf(false)}
    fun clearPending(){pending.forEach{it.close()};pending=emptyList()}
    DisposableEffect(Unit){onDispose {clearPending()}}
    DisposableEffect(release){val owned=release;onDispose{owned?.close()}}
    LaunchedEffect(manual){if(manual>0){settings=true;notice=null}}
    LaunchedEffect(manualCheck){
        val explicit=manualCheck>0
        sessionManual=explicit
        loading=true;notice=null
        try {
            if(explicit || prefs.autoAppUpdates){
                try {
                    val found=sourceCall(context,prefs.proxy){s,r->s.checkAppRelease(current,r)}
                    if(found!=null){
                        val info=JSONObject(found.description(false,emptyList()))
                        if(explicit || prefs.autoAppUpdates && prefs.ignoredAppVersion!=info.getString("version")) {
                            release=found
                        } else found.close()
                    } else if(explicit) notice="软件已是最新版本"
                }catch(e:CancellationException){throw e}
                catch(_:Exception){if(explicit)notice="无法检查软件更新，请检查网络后重试"}
            }
            if(!explicit && prefs.autoSourceUpdates){
                val result=sourceCall(context,prefs.proxy){s,r->s.checkPluginUpdates(r)}
                result.use{
                    clearPending()
                    val handles=it.items()
                    pending=handles.filter{h->
                        val entry=JSONObject(h.description()).optJSONObject("entry")
                        val keep=prefs.autoSourceUpdates && (entry==null || prefs.ignoredPluginVersions.optString(entry.getString("key"))!=entry.getString("version"))
                        if(!keep)h.close()
                        keep
                    }
                }
            }
        }catch(e:CancellationException){throw e}
        catch(_:Exception){if(explicit)notice="无法检查软件更新，请检查网络后重试"}
        finally {loading=false}
    }
    if(release!=null && ((sessionManual && manualVisible)||(!sessionManual && homeVisible && prefs.autoAppUpdates))){
        ReleaseDialog(release!!,current,prefs,resumed){release=null}
    }else if(resumed && settings && manualVisible){
        AlertDialog(onDismissRequest={settings=false},title={Text(prefs.tr("软件更新"))},text={
            Column {
                for((app,label) in listOf(true to "启动时检查软件更新",false to "启动时检查插件更新")){
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        Text(prefs.tr(label),Modifier.weight(1f))
                        Switch(checked=if(app)prefs.autoAppUpdates else prefs.autoSourceUpdates,onCheckedChange={value->
                            scope.launch{try{prefs.updateChecks(app,value);if(!app && !value)clearPending()}
                                catch(e:CancellationException){throw e}catch(_:Exception){notice="保存失败，请重试"}}
                        })
                    }
                }
                if(loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                notice?.let{Text(prefs.tr(it))}
            }
        },confirmButton={TextButton(enabled=manualCheck==0 || !loading,onClick={manualCheck++}){Text(prefs.tr("检查软件更新"))}},
            dismissButton={TextButton(onClick={settings=false}){Text(prefs.tr("返回"))}})
    }else if(resumed && pending.isNotEmpty() && release==null && homeVisible && prefs.autoSourceUpdates){
        AlertDialog(onDismissRequest={clearPending()},title={Text(prefs.copy.text("发现 {count} 个插件更新",mapOf("count" to pending.size.toString())))},
            text={Text(prefs.tr("确认后下载并安装以下官方插件，保留登录状态与设置。"))},
            confirmButton={TextButton(onClick={val transfer=pending;pending=emptyList();onReview(transfer)}){Text(prefs.tr("预览"))}},
            dismissButton={TextButton(onClick={clearPending()}){Text(prefs.tr("稍后"))}})
    }
}

@Composable
private fun ReleaseDialog(release:AppRelease,current:String,prefs:ReaderPreferences,visible:Boolean,dismiss:()->Unit){
    val context=LocalContext.current
    val installer=remember{AppInstaller(context as Activity)}
    val abis=remember{Build.SUPPORTED_ABIS.toList()}
    val info=remember(release){JSONObject(release.description(prefs.copy.locale().startsWith("zh"),abis))}
    val version=info.getString("version")
    val scope=rememberCoroutineScope()
    var prepared by remember(release){mutableStateOf<String?>(null)}
    var job by remember{mutableStateOf<Job?>(null)}
    var message by remember{mutableStateOf<String?>(null)}
    var fraction by remember{mutableFloatStateOf(0f)}
    fun install(path:String){
        try {if(installer.install(path,version.substringBefore('+')))dismiss() else message="需要安装权限"}
        catch(_:Exception){message="安装包校验失败，请重新下载";prepared=null}
    }
    fun close(){job?.cancel();dismiss()}
    if(!visible)return
    AlertDialog(onDismissRequest={close()},title={Text(prefs.tr("发现软件新版本"))},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
            Text(prefs.copy.text("当前版本：{current}，最新版本：{latest}",mapOf("current" to current,"latest" to version)))
            if(info.getBoolean("downgrade"))Text(prefs.tr("官方最新版本的版本号低于当前已安装版本。继续将回退版本号，请确认后再安装。"))
            info.optString("notes").takeIf{it.isNotBlank()}?.let{Text(it)}
            Text(prefs.tr(if(info.isNull("size"))"没有适合此设备的安装包，请前往官方发布页下载" else "确认后在应用内下载安装包，再由系统提示你确认安装。"))
            if(job!=null){Text(prefs.tr("正在下载并校验安装包…"));LinearProgressIndicator(progress={fraction},modifier=Modifier.fillMaxWidth())}
            message?.let{Text(prefs.tr(it))}
            if(message=="需要安装权限"){
                Text(prefs.tr("请在系统设置中允许安装此应用提供的更新，返回后点击“继续安装”。"))
                TextButton(onClick={try{installer.openPermission()}catch(_:Exception){message="无法打开安装权限设置，请重试"}}){Text(prefs.tr("打开安装权限设置"))}
            }
        }
    },dismissButton={TextButton(onClick={close()}){Text(prefs.tr(if(job==null)"稍后" else "取消"))}},
        confirmButton={Button(enabled=job==null,onClick={
            if(info.isNull("size")){
                try{context.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(info.getString("url"))));dismiss()}
                catch(_:Exception){message="无法打开下载页面，请稍后重试"}
            }else if(prepared!=null)install(prepared!!)
            else job=scope.launch{
                try {
                    val path=sourceCall(context,prefs.proxy){_,r->release.prepareApk(abis,object:UpdateProgress{
                        override fun received(bytes:ULong,total:ULong){scope.launch{fraction=bytes.toFloat()/total.toFloat()}}
                    },r)}
                    prepared=path;install(path)
                }catch(e:CancellationException){throw e}
                catch(_:SourceFailure.Unsupported){message="安装包校验失败，请重新下载"}
                catch(_:Exception){message="无法下载或安装更新，请重试或前往官方发布页"}
                finally {job=null}
            }
        }){Text(prefs.tr(if(info.isNull("size"))"官方发布页" else if(prepared==null)"下载并安装" else "继续安装"))}})
}
