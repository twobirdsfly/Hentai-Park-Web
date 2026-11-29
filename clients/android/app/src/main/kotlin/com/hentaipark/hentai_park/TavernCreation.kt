package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.reviewTavernProposal

@Composable
internal fun TavernSettings(prefs:ReaderPreferences,leave:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var base by remember {mutableStateOf("")}
    var model by remember {mutableStateOf("")}
    var key by remember {mutableStateOf("")}
    var clear by remember {mutableStateOf(false)}
    var ready by remember {mutableStateOf(false)}
    var failed by remember {mutableStateOf(false)}
    var busy by remember {mutableStateOf(false)}
    var retry by remember {mutableIntStateOf(0)}
    LaunchedEffect(retry) {
        try {val config=TavernService.config(context);base=config.optString("baseUrl");model=config.optString("model");ready=true;failed=false}
        catch (_:Exception) {failed=true}
    }
    BackHandler {leave()}
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement=Arrangement.spacedBy(12.dp)) {
        TextButton(onClick=leave) {Text(prefs.tr("返回"))}
        Text(prefs.tr("AI 服务设置"),style=MaterialTheme.typography.headlineSmall)
        Text(prefs.tr("酒馆需要自行配置兼容 OpenAI 的 AI 服务；对话内容会发送到所选服务。"))
        if(failed && !ready){TextButton(onClick={retry++}){Text(prefs.tr("加载失败"))};return@Column}
        if(!ready){CircularProgressIndicator();return@Column}
        OutlinedTextField(base,{base=it},label={Text(prefs.tr("接口地址"))},singleLine=true)
        OutlinedTextField(model,{model=it},label={Text(prefs.tr("模型名称"))},singleLine=true)
        OutlinedTextField(key,{key=it},label={Text("API Key")},supportingText={Text(prefs.tr("留空保留已保存的密钥；更换服务地址时需重新填写。"))},
            visualTransformation=PasswordVisualTransformation(),singleLine=true)
        Row {Checkbox(clear,{clear=it});Text(prefs.tr("清除已保存的密钥"))}
        if(failed) Text(prefs.tr("保存失败，请重试"))
        Button(enabled=!busy,onClick={scope.launch {
            busy=true
            try {TavernService.save(context,base,model,key,clear);key="";leave()}
            catch (_:Exception) {failed=true} finally {busy=false}
        }}){Text(prefs.tr("保存"))}
    }
}

@Composable
internal fun TavernProposal(prefs:ReaderPreferences,kind:String,base:String,apply:(String)->Unit,leave:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var instructions by remember {mutableStateOf("")}
    var preview by remember {mutableStateOf("")}
    var omitted by remember {mutableStateOf(setOf<String>())}
    var reviewed by remember {mutableStateOf<JSONObject?>(null)}
    var job by remember {mutableStateOf<Job?>(null)}
    var error by remember {mutableStateOf("")}
    fun review(text:String,skip:Set<String>)=JSONObject(reviewTavernProposal(kind,base,text,skip.toList()))
    BackHandler {leave()}
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement=Arrangement.spacedBy(10.dp)) {
        TextButton(onClick=leave){Text(prefs.tr("返回"))}
        Text(prefs.tr("AI 创作酒馆资源"),style=MaterialTheme.typography.headlineSmall)
        Text(prefs.tr("酒馆需要自行配置兼容 OpenAI 的 AI 服务；对话内容会发送到所选服务。"))
        OutlinedTextField(instructions,{instructions=it},label={Text(prefs.tr("描述你想创作的内容"))})
        if(job!=null) TextButton(onClick={job?.cancel()}) {Text(prefs.tr("取消"))}
        else Button(enabled=instructions.isNotBlank(),onClick={ job=scope.launch {
            error="";preview="";reviewed=null;omitted=emptySet()
            try {
                val messages=JSONArray().put(JSONObject().put("role","system").put("content",
                    "Propose changes to this "+kind+" as JSON. Keep unspecified fields intact. Lore entries have keys and content."))
                    .put(JSONObject().put("role","user").put("content",JSONObject().put("request",instructions).put("resource",JSONObject(base)).toString()))
                TavernService.generate(context,prefs,messages){preview+=it}
                reviewed=review(preview,emptySet())
            } catch(e:CancellationException) {throw e}
              catch(_:Exception){error="生成失败，请检查模型连接后重试"}
            finally {job=null}
        }}){Text(prefs.tr("生成草稿"))}
        if(error.isNotEmpty()) Text(prefs.tr(error))
        if(preview.isNotEmpty() && reviewed==null) Text(preview)
        val result=reviewed
        if(result!=null){
            val rows=result.getJSONArray("changes")
            repeat(rows.length()){i->
                val row=rows.getJSONObject(i);val id=row.getString("id")
                val label=mapOf("field:name" to "名称","field:description" to "描述","field:personality" to "性格","field:first_mes" to "开场白")[id]
                ListItem(headlineContent={Text(label?.let(prefs::tr)?:row.getString("label"))},supportingContent={Text(row.optString("value"),maxLines=4)},
                    leadingContent={Checkbox(id !in omitted,{enabled->
                        val skip=if(enabled) omitted-id else omitted+id
                        reviewed=review(preview,skip);omitted=skip
                    })})
            }
            Button(onClick={apply(result.getString("card"))}) {Text(prefs.tr("应用"))}
        }
    }
}
