package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod
import uniffi.park_ffi.CopyCatalog

internal fun JSONArray?.strings()=if(this==null) emptyList() else List(length()){optString(it)}
private fun JSONObject.cloneJson()=JSONObject(toString())
private fun present(value:Any?)=value!=null && value!=JSONObject.NULL && value!="" && !(value is JSONArray && value.length()==0)
private fun permitted(declaration:JSONObject,key:String,choice:String)=
    declaration.opt(key)==true || choice in declaration.optJSONArray(key).strings()

@Composable
internal fun DiscoveryFilters(source:String,feed:String,keyword:String,options:List<JSONObject>,common:JSONObject,
                              initial:String,copy:CopyCatalog,prefs:ReaderPreferences,close:()->Unit,apply:(String)->Unit) {
    val context=LocalContext.current
    val siteReader = rememberSiteReader(prefs)
    val prior=remember(initial){JSONObject(initial)}
    var values by remember {mutableStateOf(prior.optJSONObject("options") ?: JSONObject())}
    var limits by remember {mutableStateOf(prior.optJSONObject("common") ?: JSONObject())}
    var invalid by remember {mutableStateOf(emptySet<String>())}
    var reset by remember{mutableIntStateOf(0)}
    fun valid(key:String,ok:Boolean){invalid=if(ok)invalid-key else invalid+key}
    fun put(key:String,value:Any?){
        val next=values.cloneJson()
        if(present(value))next.put(key,value) else next.remove(key)
        val changed=mutableSetOf(key)
        do {
            val before=changed.size
            for(opt in options){
                val child=opt.getString("key")
                if(child !in changed && opt.optJSONArray("dependsOn").strings().any{it in changed}){
                    changed+=child;next.remove(child);valid(child,true)
                }
            }
        }while(changed.size>before)
        values=next
    }
    fun bound(key:String,field:String,value:Any?){
        val next=limits.cloneJson()
        if(field=="order" && value!=null)next.keys().forEach{next.optJSONObject(it)?.remove("order")}
        val dimension=next.optJSONObject(key) ?: JSONObject()
        if(value!=null)dimension.put(field,value) else dimension.remove(field)
        next.put(key,dimension)
        for(k in next.keys().asSequence().toList())if(next.getJSONObject(k).length()==0)next.remove(k)
        limits=next
    }
    AlertDialog(onDismissRequest=close,title={Text(prefs.tr("筛选"))},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
            key(reset) {
                options.forEach{option->key(option.getString("key")){
                    val k=option.getString("key");val label=copy.text(option.optString("label",k),emptyMap())
                    val parents=option.optJSONArray("dependsOn").strings()
                    val effective={name:String->values.opt(name) ?: options.find{it.optString("key")==name}?.opt("default")}
                    val dependencies=JSONObject()
                    parents.forEach{p->effective(p)?.let{dependencies.put(p,it)}}
                    val enabled=parents.all{present(dependencies.opt(it))}
                    val active=effective(k)
                    when(option.optString("type","select")){
                        "number","text","password"->{
                            var text by remember(dependencies.toString()){mutableStateOf(active?.toString().orEmpty())}
                            val number=option.optString("type")=="number"
                            OutlinedTextField(text,{input->
                                text=input
                                val n=input.toDoubleOrNull()
                                val ok=!number || input.isBlank() || n!=null && n.isFinite() && n>=option.optDouble("min",Double.NEGATIVE_INFINITY) && n<=option.optDouble("max",Double.POSITIVE_INFINITY)
                                valid(k,ok)
                                if(ok)put(k,if(number) input.toLongOrNull() ?: n else input)
                            },singleLine=true,enabled=enabled,isError=k in invalid,label={Text(label)},modifier=Modifier.fillMaxWidth(),
                                visualTransformation=if(option.optString("type")=="password") androidx.compose.ui.text.input.PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                                keyboardOptions=KeyboardOptions(keyboardType=if(number) KeyboardType.Decimal else KeyboardType.Text))
                        }
                        "switch"->Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween){
                            Text(label);Switch(checked=active==true,onCheckedChange={put(k,it)},enabled=enabled)
                        }
                        else->{
                            var menu by remember{mutableStateOf(false)}
                            var search by remember{mutableStateOf("")}
                            var choices by remember(dependencies.toString()){mutableStateOf(option.optJSONArray("values").objects())}
                            var failure by remember{mutableStateOf(false)}
                            var reload by remember{mutableIntStateOf(0)}
                            LaunchedEffect(menu,enabled,dependencies.toString(),reload){
                                if(!menu || !enabled || !option.optBoolean("dynamic"))return@LaunchedEffect
                                failure=false
                                val req=JSONObject().put("scope",if(keyword.isEmpty())"feed" else "search").put("filter",k).put("values",dependencies)
                                if(keyword.isEmpty())req.put("feed",feed) else req.put("keyword",keyword)
                                try {choices=JSONArray(siteReader.read(context,prefs.proxy){s,r->s.browse(source,BrowseMethod.FILTER_OPTIONS,JSONArray().put(req).toString(),r)}).objects()}
                                catch(e:CancellationException){throw e}
                                catch(_:Exception){failure=true}
                            }
                            val multi=option.optString("type")=="multi"
                            val selected=if(active is JSONArray) active.strings() else listOfNotNull(active?.toString())
                            val selectedLabels=choices.filter{it.optString("value") in selected}.map{copy.text(it.optString("label",it.optString("value")),emptyMap())}
                            OutlinedButton(onClick={menu=!menu},enabled=enabled){Text(listOf(label,selectedLabels.joinToString()).filter{it.isNotBlank()}.joinToString(" · "))}
                            if(menu){
                                if(failure)Failure("站点加载失败，请重试",prefs::tr){reload++}
                                if(choices.size>8)OutlinedTextField(search,{search=it},label={Text(prefs.tr("搜索"))},singleLine=true)
                                for(choice in choices){
                                    val value=choice.get("value")
                                    val name=copy.text(choice.optString("label",value.toString()),emptyMap())
                                    if(search.isNotEmpty() && !name.contains(search,true))continue
                                    val checked=value.toString() in selected
                                    FilterChip(checked,{
                                        if(multi){
                                            val old=active as? JSONArray ?: JSONArray()
                                            val chosen=JSONArray()
                                            for(i in 0 until old.length())if(old.optString(i)!=value.toString())chosen.put(old.get(i))
                                            if(!checked)chosen.put(value)
                                            put(k,chosen)
                                        }else{put(k,value);menu=false}
                                    },{Text(name)})
                                }
                            }
                        }
                    }
                }}
                val titles=mapOf("pages" to "页数","likes" to "点赞数","duration" to "时长","score" to "分数","favorites" to "收藏数")
                titles.forEach{(k,title)->common.optJSONObject(k)?.let{spec->
                    Text(prefs.tr(title),style=MaterialTheme.typography.titleMedium)
                    val rules=limits.optJSONObject(k) ?: JSONObject()
                    for(field in listOf("min","max"))if(permitted(spec,"range",field)){
                        var input by remember{mutableStateOf(rules.optString(field))}
                        val key="$k.$field"
                        OutlinedTextField(input,{raw->
                            input=raw
                            val num=raw.toLongOrNull()
                            valid(key,raw.isBlank() || num!=null && (num>=0 || k=="score"))
                            if(raw.isBlank() || num!=null)bound(k,field,num)
                        },singleLine=true,isError=key in invalid,label={Text(prefs.tr(if(field=="min")"最小值" else "最大值"))},
                            keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Number))
                    }
                    Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){for(order in listOf("asc","desc"))if(permitted(spec,"sort",order)){
                        val chosen=rules.optString("order")==order
                        FilterChip(chosen,{bound(k,"order",if(chosen)null else order)},{Text(prefs.tr(if(order=="asc")"升序" else "降序"))})
                    }}
                }}
            }
            TextButton(onClick={values=JSONObject();limits=JSONObject();invalid=emptySet();reset++}){Text(prefs.tr("重置"))}
        }
    },confirmButton={
        val ordered=limits.keys().asSequence().all{k->val v=limits.getJSONObject(k);v.optLong("min",Long.MIN_VALUE)<=v.optLong("max",Long.MAX_VALUE)}
        TextButton(enabled=invalid.isEmpty() && ordered,onClick={apply(JSONObject().put("options",values).put("common",limits).toString())}){Text(prefs.tr("应用"))}
    },dismissButton={TextButton(onClick=close){Text(prefs.tr("取消"))}})
}
