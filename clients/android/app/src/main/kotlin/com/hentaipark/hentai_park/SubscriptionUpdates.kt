package com.hentaipark.hentai_park

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.ProgressStore

@Composable
internal fun UpdateInterval(prefs:ReaderPreferences,label:String,current:Int,choices:List<Int>,change:(Int)->Unit) {
    var menu by remember { mutableStateOf(false) }
    fun format(hours:Int)=if(hours==0)prefs.tr("关闭") else prefs.copy.text("每 {hours} 小时",mapOf("hours" to hours.toString()))
    Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically) {
        Text(prefs.tr(label), Modifier.weight(1f))
        Box {
            TextButton(onClick={menu=true}){ Text(format(current)) }
            DropdownMenu(menu,{menu=false}){
                choices.forEach { hours->DropdownMenuItem(text={Text(format(hours))},onClick={menu=false;change(hours)}) }
            }
        }
    }
}
@Composable
internal fun SubscriptionUpdates(store:ProgressStore,prefs:ReaderPreferences,eventsVisible:Boolean,showEvents:()->Unit,
                                 open:(SubscriptionRead)->Unit,back:()->Unit){
    val context=LocalContext.current.applicationContext
    val scope=rememberCoroutineScope()
    var revision by remember { mutableIntStateOf(0) }
    var targets by remember { mutableStateOf<List<JSONObject>?>(null) }
    var error by remember { mutableStateOf(false) }
    var options by rememberSaveable { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var editor by rememberSaveable { mutableStateOf<String?>(null) }
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    fun act(block:suspend ()->Unit){scope.launch {
        try{block()}catch(e:CancellationException){throw e}catch(_:Exception){error=true}
    }}
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()){granted->
        act{prefs.updateNotificationOption(false,granted);if(granted) deliverSubscriptionUpdates(context,store)}
    }
    BackHandler(onBack=back)
    LaunchedEffect(store,revision,eventsVisible){
        if(eventsVisible)return@LaunchedEffect
        try{targets=withContext(Dispatchers.IO){JSONArray(store.subscriptionTargets()).objects()}}
        catch(e:CancellationException){throw e}catch(_:Exception){error=true}
    }
    fun check(){
        if(job!=null)return
        job=scope.launch {
            try{
                error=false
                val result=JSONObject(sourceCall(context,prefs.proxy){s,r->s.checkSubscriptions(store,true,r)})
                error=result.optInt("failed")>0
                deliverSubscriptionUpdates(context,store)
            }catch(e:CancellationException){throw e}catch(_:Exception){error=true}
            finally{job=null;revision++}
        }
    }
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row(verticalAlignment=Alignment.CenterVertically){
            TextButton(onClick=back){Text(prefs.tr("返回"))}
            Text(prefs.tr(if(eventsVisible) "订阅更新" else "订阅"),Modifier.weight(1f),style=MaterialTheme.typography.headlineSmall)
        }
        if(!eventsVisible){
            ListItem(headlineContent={Text(prefs.tr("订阅更新"))},modifier=Modifier.clickable(onClick=showEvents))
            ListItem(headlineContent={Text(prefs.tr("订阅设置"))},modifier=Modifier.clickable{options=!options})
        }
        if(options && !eventsVisible){
            UpdateInterval(prefs,"自动检查订阅",prefs.subscriptionHours,listOf(0,1,3,6,12,24)){act{prefs.updateInterval(true,it)}}
            Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically){
                Text(prefs.tr("订阅系统通知"),Modifier.weight(1f))
                Switch(prefs.subscriptionNotifications,{enabled->
                    if(enabled && Build.VERSION.SDK_INT>=33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    else act{prefs.updateNotificationOption(false,enabled);if(enabled)deliverSubscriptionUpdates(context,store)}
                })
            }
            if(prefs.subscriptionNotifications) Row(Modifier.fillMaxWidth().padding(horizontal=16.dp),verticalAlignment=Alignment.CenterVertically){
                Text(prefs.tr("通知中显示内容标题"),Modifier.weight(1f))
                Switch(prefs.subscriptionPreview,{act{prefs.updateNotificationOption(true,it)}},enabled=prefs.subscriptionNotifications)
            }
        }
        if(eventsVisible || options) Row(verticalAlignment=Alignment.CenterVertically){
            if(job!=null)CircularProgressIndicator(Modifier.size(22.dp))
            TextButton(onClick={if(job==null)check() else job?.cancel()}){Text(prefs.tr(if(job==null)"检查订阅更新" else "取消"))}
        }
        if(error) Text(prefs.tr("部分订阅检查失败，请查看订阅状态"),Modifier.padding(12.dp))
        if(eventsVisible){
            SubscriptionEvents(store,prefs,revision,open)
            return@Column
        }
        val rows=targets.orEmpty()
        LazyColumn {
            item{Text(prefs.tr("无需登录即可保存订阅；媒体访问取决于原站权限。"),Modifier.padding(16.dp))}
            if(targets!=null && rows.isEmpty())item{Text(prefs.tr("还没有订阅"),Modifier.padding(16.dp))}
            item { TextButton(onClick = { editor = "" }) { Text(prefs.tr("添加订阅")) } }
            items(rows,key={it.getString("id")}){row->
                val id = row.getString("id")
                var menu by remember { mutableStateOf(false) }
                ListItem(headlineContent={Text(row.getString("label"))},supportingContent={
                    val code=row.getString("error")
                    Text(if(code.isNotBlank())prefs.copy.text("检查失败：{code}",mapOf("code" to code)) else prefs.tr(if(row.optBoolean("enabled"))"检查已开启" else "检查已暂停"))
                }, trailingContent = {
                    Box {
                        TextButton(onClick = { menu = true }) { Text(prefs.tr("管理")) }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(text = { Text(prefs.tr("编辑订阅")) }, onClick = { menu = false; editor = id })
                            val enabled = row.getBoolean("enabled")
                            val notify = row.getBoolean("notify")
                            DropdownMenuItem(text = { Text(prefs.tr(if (enabled) "暂停检查" else "恢复检查")) }, onClick = {
                                menu = false
                                act { withContext(Dispatchers.IO) { store.setSubscriptionOption(id, !enabled, null) }; revision++ }
                            })
                            DropdownMenuItem(text = { Text(prefs.tr(if (notify) "关闭此订阅通知" else "开启此订阅通知")) }, onClick = {
                                menu = false
                                act { withContext(Dispatchers.IO) { store.setSubscriptionOption(id, null, !notify) }; revision++ }
                            })
                            DropdownMenuItem(text = { Text(prefs.tr("移除订阅")) }, onClick = { menu = false; removing = id })
                        }
                    }
                })
            }
        }
        editor?.let { id ->
            val original = rows.firstOrNull { it.getString("id") == id }
            if (id.isEmpty() || original != null) key(id) {
                SubscriptionEditor(store, prefs, original, close = { editor = null }, saved = { editor = null; revision++ })
            }
        }
        rows.firstOrNull { it.getString("id") == removing }?.let { selected ->
            AlertDialog(onDismissRequest = { removing = null }, title = { Text(prefs.tr("移除订阅")) },
                text = { Text(selected.getString("label")) },
                confirmButton = { TextButton(onClick = {
                    removing = null
                    act { withContext(Dispatchers.IO) { store.removeSubscription(selected.getString("id")) }; revision++ }
                }) { Text(prefs.tr("移除")) } },
                dismissButton = { TextButton(onClick = { removing = null }) { Text(prefs.tr("取消")) } })
        }
    }
}
