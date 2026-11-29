package com.hentaipark.hentai_park

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

private fun op(action:String,vararg fields:Pair<String,Any>)=JSONObject().put("action",action).apply {
    fields.forEach {(key,value)->put(key,value)}
}.toString()

@Composable
internal fun TavernConversation(store:ProgressStore,prefs:ReaderPreferences,id:String,initial:TavernChat?,enter:(TavernChat)->Unit,leave:()->Unit) {
    var chat by remember {mutableStateOf(initial)}
    var retry by remember {mutableIntStateOf(0)}
    var failed by remember {mutableStateOf(false)}
    LaunchedEffect(retry) {
        if(chat==null) try {
            failed=false
            chat=withContext(Dispatchers.IO){store.openTavernChat(id,prefs.incognito)}
        } catch(_:StorageException){failed=true}
    }
    BackHandler {leave()}
    val handle=chat
    if(handle==null){if(failed)Failure("加载失败",prefs::tr){retry++} else CircularProgressIndicator();return}
    ChatPane(store,prefs,handle,enter,leave)
}

@Composable
private fun ChatPane(store:ProgressStore,prefs:ReaderPreferences,chat:TavernChat,enter:(TavernChat)->Unit,leave:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var doc by remember {mutableStateOf(JSONObject(chat.document()))}
    var input by remember {mutableStateOf(doc.optString("inputDraft"))}
    val writer=remember {DraftWriter(input){value,old->chat.change(op("input","text" to value,"expected" to old))}}
    var job by remember {mutableStateOf<Job?>(null)}
    var draft by remember {mutableStateOf("")}
    var plan by remember {mutableStateOf<JSONObject?>(null)}
    var menu by remember {mutableStateOf(false)}
    var dialog by remember {mutableStateOf("")}
    var fault by remember {mutableStateOf("")}
    val list=rememberLazyListState()
    val messages=doc.getJSONArray("messages")
    val busy=job!=null
    suspend fun change(operation:String) {
        doc=withContext(Dispatchers.IO){JSONObject(chat.change(operation))}
    }
    DisposableEffect(chat) {onDispose {
        val running=job
        running?.cancel()
        writer.close { if(running==null) chat.close() else running.invokeOnCompletion {chat.close()} }
    }}
    fun back() {scope.launch {
        job?.cancelAndJoin()
        if(writer.flush()) leave()
    }}
    fun generate(mode:String) {
        if(job!=null)return
        job=scope.launch {
            var begun=false
            var status="complete"
            val follow=!list.canScrollForward || mode=="reply"
            try {
                if(!writer.flush()) return@launch
                val cfg=TavernService.config(context)
                if(cfg.optString("baseUrl").isBlank()||cfg.optString("model").isBlank()){
                    fault="请先在酒馆设置中配置 AI 服务";return@launch
                }
                fault="";draft=""
                change(op("begin","mode" to mode,"text" to input));begun=true
                input=doc.optString("inputDraft");writer.reset(input)
                val locale=prefs.copy.locale()
                val info=withContext(Dispatchers.IO){
                    val terms=context.assets.open("worldbook_terms/"+locale+".json").bufferedReader().use {JSONObject(it.readText()).getJSONObject("terms").toString()}
                    JSONObject(chat.prompt(cfg.toString(),terms,mode))
                }
                plan=info
                var last=0L
                if(follow && messages.length()>0) list.scrollToItem(messages.length()-1)
                TavernService.generate(context,prefs,info.getJSONArray("messages")){part->
                    draft+=part
                    val now=SystemClock.elapsedRealtime()
                    if(now-last>=2000) {change(op("checkpoint","text" to draft));last=now}
                }
            } catch(e:CancellationException){status="cancelled";throw e}
              catch(_:Exception){status="error";fault="生成失败，请检查模型连接后重试"}
            finally {
                withContext(NonCancellable){
                    if(begun)try {change(op("finish","text" to draft,"status" to status));draft=""}
                    catch(_:StorageException){fault="回复暂存于当前页面，保存失败，请重试"}
                    job=null
                }
            }
        }
    }
    BackHandler {back()}
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal=16.dp)) {
        Row(horizontalArrangement=Arrangement.spacedBy(4.dp)) {
            TextButton(onClick=::back){Text(prefs.tr("返回"))}
            TextButton(onClick={dialog="delete"},enabled=!busy){Text(prefs.tr("删除"))}
            Box {
                TextButton(onClick={menu=true},enabled=!busy){Text(prefs.tr("更多"))}
                DropdownMenu(menu,{menu=false}){
                    for((id,label) in listOf("details" to "会话笔记","books" to "关联世界书","cast" to "选择发言角色","prompt" to "本轮提示词")){
                        DropdownMenuItem(text={Text(prefs.tr(label))},onClick={menu=false;dialog=id},enabled=id!="prompt"||plan!=null)
                    }
                }
            }
        }
        Text(doc.getString("title"),style=MaterialTheme.typography.headlineSmall)
        if(doc.has("parentId")) Text(prefs.tr("分支会话"))
        Text(prefs.tr(if(prefs.incognito)"无痕模式下此会话不会保存。" else "消息和角色设定会发送到你配置的 AI 服务。"))
        LazyColumn(Modifier.weight(1f),state=list){
            items(messages.length()){i->
                val m=messages.getJSONObject(i)
                Text(m.optString("name"),style=MaterialTheme.typography.labelMedium,modifier=Modifier.padding(top=8.dp))
                Text(m.optString("content"))
                Row {
                    TextButton(enabled=!busy,onClick={scope.launch {
                        try {if(writer.flush()) enter(withContext(Dispatchers.IO){chat.branch(i.toUInt())})}
                        catch(_:StorageException){fault="保存失败，请重试"}
                    }}){Text(prefs.tr("分支会话"))}
                    if((doc.optJSONObject("alternatives")?.optJSONArray(i.toString())?.length()?:0)>0)
                        TextButton(enabled=!busy,onClick={scope.launch {
                            try {change(op("alternative","index" to i))}catch(_:StorageException){fault="保存失败，请重试"}
                        }}){Text(prefs.tr("切换候选回复"))}
                }
            }
        }
        if(draft.isNotEmpty()) Text(draft,Modifier.heightIn(max=156.dp).verticalScroll(rememberScrollState()))
        if(writer.failed) TextButton(onClick={scope.launch{writer.flush()}}){Text(prefs.tr("保存失败，请重试"))}
        if(fault.isNotEmpty()) Text(prefs.tr(fault))
        OutlinedTextField(input,{input=it;writer.change(it)},Modifier.fillMaxWidth(),enabled=!busy,label={Text(prefs.tr("输入消息"))})
        Row {
            if(busy) TextButton(onClick={job?.cancel()}){Text(prefs.tr("取消"))}
            else {
                TextButton(enabled=input.isNotBlank(),onClick={generate("reply")}){Text(prefs.tr("发送"))}
                if(messages.optJSONObject(messages.length()-1)?.optString("role")=="assistant"){
                    TextButton(onClick={generate("regenerate")}){Text(prefs.tr("重新生成"))}
                    TextButton(onClick={generate("continuation")}){Text(prefs.tr("续写"))}
                }
            }
        }
    }
    if(dialog=="delete") AlertDialog(onDismissRequest={dialog=""},title={Text(prefs.tr("删除会话？"))},text={Text(prefs.tr("会话中的消息将被删除。"))},
        dismissButton={TextButton(onClick={dialog=""}){Text(prefs.tr("取消"))}},
        confirmButton={TextButton(onClick={scope.launch {
            try {if(writer.flush()){withContext(Dispatchers.IO){store.deleteTavernSession(doc.getString("id"))};leave()}}
            catch(_:StorageException){dialog="";fault="删除失败，请重试"}
        }}){Text(prefs.tr("删除"))}})
    if(dialog=="details") {
        var notes by remember {mutableStateOf(doc.optString("notes"))}
        var memory by remember {mutableStateOf(doc.optString("memory"))}
        AlertDialog(onDismissRequest={dialog=""},title={Text(prefs.tr("会话笔记"))},text={Column {
            OutlinedTextField(notes,{notes=it},label={Text(prefs.tr("会话笔记"))})
            OutlinedTextField(memory,{memory=it},label={Text(prefs.tr("会话记忆"))})
        }},confirmButton={TextButton(onClick={scope.launch {
            try {change(op("details","notes" to notes,"memory" to memory));dialog=""}
            catch(_:StorageException){fault="保存失败，请重试"}
        }}){Text(prefs.tr("保存"))}})
    }
    if(dialog=="books" || dialog=="cast") {
        val casting=dialog=="cast"
        var rows by remember(dialog){mutableStateOf<List<TavernEntry>?>(null)}
        LaunchedEffect(dialog){try {rows=withContext(Dispatchers.IO){store.tavernCatalog()}}catch(_:StorageException){fault="加载失败";dialog=""}}
        val linked=doc.getJSONArray("books")
        val choices=rows.orEmpty().filter {it.kind==if(casting)"character" else "lorebook"}
        AlertDialog(onDismissRequest={dialog=""},title={Text(prefs.tr(if(casting)"选择发言角色" else "关联世界书"))},text={LazyColumn{
            items(choices.size){i->
                val item=choices[i];val id=item.id
                val selected=if(casting) id==doc.optString("speaker").ifEmpty{doc.getString("resourceUid")} else (0 until linked.length()).any{linked.optString(it)==id}
                ListItem(headlineContent={Text(item.title)},leadingContent={Checkbox(selected,{on->scope.launch{
                    try {if(casting){change(op("speaker","uid" to id.takeUnless{it==doc.getString("resourceUid")}.orEmpty()));dialog=""}
                         else change(op("link","uid" to id,"enabled" to on))}
                    catch(_:StorageException){fault="保存失败，请重试"}
                }})})
            }
        }},confirmButton={TextButton(onClick={dialog=""}){Text(prefs.tr("返回"))}})
    }
    if(dialog=="prompt" && plan!=null) {
        val trace=plan!!.getJSONArray("explanations")
        AlertDialog(onDismissRequest={dialog=""},title={Text(prefs.tr("本轮提示词"))},text={LazyColumn{
            items(trace.length()){i->
                val e=trace.getJSONObject(i)
                LoreMatchRow(e,prefs)
            }
            val prompt=plan!!.getJSONArray("messages")
            items(prompt.length()){i->Text(prompt.getJSONObject(i).optString("content"))}
        }},confirmButton={TextButton(onClick={dialog=""}){Text(prefs.tr("返回"))}})
    }
}

@Composable
internal fun LoreMatchRow(e: JSONObject, prefs: ReaderPreferences) {
    val label=mapOf("keyword" to "关键词","constant" to "常驻","budget" to "超出词条预算","miss" to "关键词未命中",
        "probability" to "概率未通过","disabled" to "已停用","unsupported" to "规则未支持","secondary" to "次关键词条件未满足","empty" to "正文为空")[e.optString("reason")]
    ListItem(headlineContent={Text(e.optString("entry"))},supportingContent={Text(listOfNotNull(label?.let(prefs::tr),e.optString("key").takeIf{it.isNotEmpty()},e.optString("round")).joinToString(" · "))})
}
