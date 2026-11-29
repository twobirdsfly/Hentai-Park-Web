package com.hentaipark.hentai_park

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONObject
import uniffi.park_ffi.CopyCatalog
import uniffi.park_ffi.SiteAccount

@Composable
internal fun SourceOptions(source:String,prefs:ReaderPreferences,onSignedIn:(()->Unit)?=null,promptManaged:Boolean=false,leave:()->Unit){
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var manifest by remember {mutableStateOf<JSONObject?>(null)}
    var options by remember {mutableStateOf(JSONObject())}
    var state by remember {mutableStateOf<SiteAccount?>(null)}
    var retry by remember {mutableIntStateOf(0)}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf<String?>(null)}
    var edit by remember {mutableStateOf<JSONObject?>(null)}
    var signing by remember {mutableStateOf(false)}
    var confirmManaged by rememberSaveable { mutableStateOf(false) }
    var pendingPrompt by rememberSaveable { mutableStateOf(promptManaged) }
    suspend fun refreshAccount(){
        options=JSONObject(sourceCall(context,prefs.proxy){s,r->s.sourceOptions(source,r)})
        if(manifest?.optJSONObject("capabilities")?.optBoolean("status")==true)
            state=sourceCall(context,prefs.proxy){s,r->s.siteAccount(source,r)}
    }
    fun perform(action:suspend ()->Unit){
        if(busy)return
        busy=true;error=null
        scope.launch {
            try {action()}
            catch(e:CancellationException){throw e}
            catch(e:Exception){error=sourceMessage(e)}
            finally{busy=false}
        }
    }
    fun save(key:String,value:Any){
        edit=null
        perform{
            val encoded=if(value is String)JSONObject.quote(value) else value.toString()
            val result=sourceCall(context,prefs.proxy){s,r->s.setSourceOption(source,key,encoded,r)}
            options=JSONObject(result)
        }
    }
    fun changeManaged(enabled:Boolean){
        confirmManaged=false
        perform {
            try { sourceCall(context,prefs.proxy){s,r->s.setManagedAccount(source,enabled,r)} }
            finally { refreshAccount() }
        }
    }
    LaunchedEffect(retry){
        busy=true;error=null
        try{
            val spec=JSONObject(sourceCall(context,prefs.proxy){s,r->s.sourceManifest(source,r)})
            manifest=spec
            refreshAccount()
        }catch(e:CancellationException){throw e}
        catch(e:Exception){error=sourceMessage(e)}
        finally{busy=false}
    }
    LaunchedEffect(pendingPrompt,busy,manifest) {
        if(pendingPrompt && !busy && manifest!=null && error==null){
            pendingPrompt=false
            if(manifest?.optJSONObject("account")?.optBoolean("managedAccount")==true) {
                if(options.optJSONObject("values")?.optBoolean("managedAccount")==true) changeManaged(true)
                else confirmManaged=true
            }
        }
    }
    val copy=remember(manifest){CopyCatalog(prefs.copy.locale(),manifest?.optJSONObject("i18n")?.toString())}
    DisposableEffect(copy){onDispose{copy.close()}}
    fun label(s:String)=copy.text(s,emptyMap())
    BackHandler(onBack=leave)
    Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement=Arrangement.spacedBy(8.dp)){
        TextButton(onClick=leave){Text(prefs.tr("返回"))}
        Text(manifest?.optString("name") ?: source,style=MaterialTheme.typography.headlineSmall)
        if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let{Failure(it,prefs::tr){if(!busy)retry++}}
        manifest?.optJSONObject("account")?.let{account->
            Text(prefs.tr("站点账号"),style=MaterialTheme.typography.titleMedium)
            val fields=account.optJSONArray("fields").objects()
            val signed=state?.loggedIn==true
            if(signed){
                Text(state?.name?.takeIf{it.isNotBlank()} ?: prefs.tr("已登录"))
                OutlinedButton(enabled=!busy,onClick={perform{
                    sourceCall(context,prefs.proxy){s,r->s.signOut(source,r)}
                    state=null
                    refreshAccount()
                }}){Text(prefs.tr("退出"))}
            }else if(fields.isNotEmpty()){
                OutlinedButton(enabled=!busy,onClick={signing=true}){Text(prefs.tr("登录"))}
            }
        }
        val specs=manifest?.optJSONArray("settings").objects()
        val values=options.optJSONObject("values") ?: JSONObject()
        if(specs.isNotEmpty())Text(prefs.tr("站点设置"),style=MaterialTheme.typography.titleMedium)
        for(spec in specs){
            val key=spec.getString("key")
            val title=label(spec.optString("label",key))
            val value=values.opt(key) ?: spec.opt("default")
            val managed=key=="managedAccount" && manifest?.optJSONObject("account")?.optBoolean("managedAccount")==true
            val type=spec.optString("type","text")
            if(type=="switch"){
                ListItem(headlineContent={Text(title)},trailingContent={Switch(checked=value==true,enabled=!busy,onCheckedChange={
                    if(!managed) save(key,it) else if(it) confirmManaged=true else changeManaged(false)
                })})
            }else{
                val current=when{
                    type=="password" || spec.optBoolean("secret")->if(key in options.optJSONArray("configured").strings()) "••••••" else prefs.tr("未设置")
                    type=="select"->spec.optJSONArray("values").objects().find{it.opt("value")==value}?.optString("label")?.let(::label).orEmpty()
                    else->value?.takeUnless{it==JSONObject.NULL}?.toString().orEmpty()
                }
                OutlinedButton(enabled=!busy,onClick={edit=spec}){Text(listOf(title,current).filter{it.isNotBlank()}.joinToString(" · "))}
            }
        }
    }
    edit?.let{spec->
        val key=spec.getString("key")
        val secret=spec.optString("type")=="password" || spec.optBoolean("secret")
        var draft by remember(key){mutableStateOf(if(secret) "" else options.optJSONObject("values")?.optString(key,spec.optString("default")).orEmpty())}
        val choices=spec.optString("type")=="select"
        AlertDialog(onDismissRequest={edit=null},title={Text(label(spec.optString("label",key)))},text={
            if(choices)Column(Modifier.verticalScroll(rememberScrollState())){
                for(choice in spec.optJSONArray("values").objects())
                    TextButton(onClick={save(key,choice.get("value"))}){Text(label(choice.optString("label",choice.optString("value"))))}
            }else OptionField(draft,{draft=it},label(spec.optString("label",key)),secret)
        },confirmButton={if(!choices)TextButton(onClick={save(key,draft)}){Text(prefs.tr("保存"))}},
            dismissButton={TextButton(onClick={edit=null}){Text(prefs.tr("取消"))}})
    }
    if(signing){
        val account=manifest!!.getJSONObject("account")
        val fields=account.optJSONArray("fields").objects()
        val input=remember{mutableStateMapOf<String,String>()}
        AlertDialog(onDismissRequest={signing=false},title={Text(label(account.optString("title").ifBlank{"登录"}))},text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)){
                account.optString("hint").takeIf{it.isNotBlank()}?.let{Text(label(it))}
                for(field in fields){
                    val key=field.getString("key")
                    OptionField(input[key].orEmpty(),{input[key]=it},label(field.optString("label",key)),
                        field.optBoolean("secret") || account.optString("type") in listOf("cookies","session"))
                }
            }
        },confirmButton={TextButton(enabled=input.values.any{it.isNotBlank()} &&
            fields.all{it.optBoolean("optional") || !input[it.getString("key")].isNullOrBlank()},onClick={
            val submitted=input.toMap();input.clear();signing=false
            perform{
                state=sourceCall(context,prefs.proxy){s,r->s.signIn(source,submitted,r)}
                if(state?.loggedIn==true)onSignedIn?.invoke()
            }
        }){Text(prefs.tr("登录"))}},dismissButton={TextButton(onClick={signing=false}){Text(prefs.tr("取消"))}})
    }
    if(confirmManaged)AlertDialog(onDismissRequest={confirmManaged=false},title={Text(prefs.tr("启用专用自动维护账号？"))},
        text={Text(prefs.tr("启用后将自动向哔咔注册一个专用账号。账号和密码只保存在本机，登录过期后自动重新登录；失败重试会复用同一账号。已有手动账号不会被替换。"))},
        confirmButton={TextButton(onClick={changeManaged(true)}){Text(prefs.tr("确认并注册"))}},
        dismissButton={TextButton(onClick={confirmManaged=false}){Text(prefs.tr("取消"))}})
}

@Composable
internal fun SourceReadFailure(source:String,reason:String,prefs:ReaderPreferences,retry:()->Unit){
    if(reason!="这个站点需要登录后才能浏览"){
        Failure(reason,prefs::tr,retry);return
    }
    var login by remember {mutableStateOf(false)}
    Text(prefs.tr(reason))
    TextButton(onClick={login=true}){Text(prefs.tr("去登录"))}
    if(login)androidx.compose.ui.window.Dialog(onDismissRequest={login=false}){
        Surface(shape=MaterialTheme.shapes.large){
            SourceOptions(source,prefs,onSignedIn={login=false;retry()}){login=false}
        }
    }
}

@Composable
private fun OptionField(value:String,change:(String)->Unit,label:String,secret:Boolean){
    OutlinedTextField(value,change,Modifier.fillMaxWidth(),singleLine=true,label={Text(label)},
        visualTransformation=if(secret)PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions=KeyboardOptions(autoCorrectEnabled=false,keyboardType=if(secret)KeyboardType.Password else KeyboardType.Text))
}
