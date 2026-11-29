package com.hentaipark.hentai_park

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.foundation.text.selection.SelectionContainer
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod
import uniffi.park_ffi.CopyCatalog
import uniffi.park_ffi.ProgressStore

private fun searchDestination(keyword: String, filters: JSONObject? = null) =
    JSONObject().put("type","search").put("keyword",keyword).put("filters",filters)

@Composable
internal fun DetailVersions(detail: JSONObject, site: JSONObject, prefs: ReaderPreferences,
                           open: (JSONObject) -> Unit, navigate: (JSONObject) -> Unit) {
    val variants = detail.optJSONArray("variants").objects().filter { it.optString("id").isNotBlank() }
    val code = detail.optString("workCode")
    if (variants.isEmpty() && code.isBlank()) return
    val copy = remember(site,prefs.copy.locale()) { CopyCatalog(prefs.copy.locale(),site.optJSONObject("i18n")?.toString()) }
    DisposableEffect(copy) { onDispose { copy.close() } }
    val phone = androidx.compose.ui.platform.LocalConfiguration.current.smallestScreenWidthDp < 600
    Text(prefs.tr("其他版本"), modifier=if(phone) Modifier.padding(top=4.dp) else Modifier,
        style=if(phone) MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        for (variant in variants) {
            val label = variant.optJSONArray("editions").strings().joinToString(" · ") { copy.text(it,emptyMap()) }
            AssistChip(onClick={ open(variant) },label={ Text(label.ifBlank { variant.optString("title",variant.getString("id")) }) })
        }
        if (code.isNotBlank() && site.optJSONObject("capabilities")?.optBoolean("search")==true)
            AssistChip(onClick={ navigate(searchDestination(code)) },label={ Text(prefs.tr("站内查找版本")) })
        if (code.isNotBlank())
            AssistChip(onClick={ navigate(JSONObject().put("type","domain").put("keyword",code)) },label={ Text(prefs.tr("跨站查找版本")) })
    }
}

private val properNameNamespaces = setOf("artist", "author", "actor", "character", "group", "circle", "creator",
    "studio", "publisher", "director", "uploader", "model", "cosplayer", "performer")

private data class DetailTag(val name: String, val keyword: String, val filters: JSONObject?, val namespace: String,
                             val url: String? = null, val count: Int? = null, val author: Boolean = false)

@Composable
internal fun DetailTags(store: ProgressStore, source: String, site: JSONObject, detail: JSONObject,
                        prefs: ReaderPreferences, translationOverride: Boolean?, navigate: (JSONObject) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val copy = remember(site,prefs.copy.locale()) { CopyCatalog(prefs.copy.locale(),site.optJSONObject("i18n")?.toString()) }
    DisposableEffect(copy) { onDispose { copy.close() } }
    val groups = remember(detail) {
        val rows = mutableListOf<Pair<String,List<DetailTag>>>()
        val raw = detail.optJSONArray("tags") ?: detail.optJSONArray("tagGroups")
        val flat = mutableListOf<DetailTag>()
        for (i in 0 until (raw?.length() ?: 0)) {
            when (val row = raw!!.opt(i)) {
                is String -> flat.add(DetailTag(row,row,null,""))
                is JSONObject -> {
                    val ns = row.optString("namespace")
                    val tags = row.optJSONArray("tags").objects().mapNotNull { tag ->
                        val name = tag.optString("name").takeIf(String::isNotBlank) ?: return@mapNotNull null
                        DetailTag(name,tag.optString("keyword",name),tag.optJSONObject("filters"),ns,count=(tag.opt("count") as? Number)?.toInt())
                    }
                    if (tags.isNotEmpty()) rows.add(row.optString("label").ifBlank { ns } to tags)
                }
            }
        }
        if (flat.isNotEmpty()) rows.add("标签" to flat)
        val authors = detail.optJSONArray("authors").strings()
        if (authors.isNotEmpty() && rows.none { (_,tags) -> tags.any { it.name in authors } }) {
            val search = detail.optJSONObject("authorSearch")
            rows.add(0,"作者" to authors.map { name -> DetailTag(name,search?.optString("keyword",name) ?: name,
                search?.optJSONObject("filters"),"",search?.opt("url") as? String, author=true) })
        }
        rows
    }
    var menu by remember { mutableStateOf<DetailTag?>(null) }
    var translation by remember { mutableStateOf<DetailTag?>(null) }
    var failure by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val visibleGroups = remember(groups) { mutableStateMapOf<Int,Boolean>() }
    DictionaryGuide(prefs,source,site.optString("name",source),
        (translationOverride ?: prefs.autoTranslate) && visibleGroups.values.any { it })
    val revision = DictionaryRepository.revision
    for ((index,group) in groups.withIndex()) {
        val (label,tags) = group
        Row(Modifier.fillMaxWidth().onGloballyPositioned {
            val bounds = it.boundsInWindow()
            visibleGroups[index] = bounds.width > 0 && bounds.height > 0
        }, horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Text(copy.text(label,emptyMap()),Modifier.widthIn(max=84.dp),style=MaterialTheme.typography.labelMedium)
            FlowRow(Modifier.weight(1f),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                for (tag in tags) Surface(shape=MaterialTheme.shapes.small,color=MaterialTheme.colorScheme.surfaceContainer) {
                    val locale = prefs.copy.locale()
                    var resolved by remember(tag, translationOverride, prefs.autoTranslate, locale, revision) { mutableStateOf<String?>(null) }
                    val displayed by produceState(tag.name, tag, translationOverride, prefs.autoTranslate, locale, revision, translationRetry()) {
                        resolved?.let { value = it; return@produceState }
                        value = tag.name
                        if (translationOverride != false) {
                            val local = withContext(Dispatchers.IO) {
                                Dictionaries.translation(context, source, prefs.copy.locale(), tag.name, tag.namespace)
                            }
                            if (local != null) { value = local; resolved = local }
                            else if ((translationOverride ?: prefs.autoTranslate) && !tag.author && tag.namespace.lowercase() !in properNameNamespaces) {
                                try { value = translate(context, prefs.proxy, tag.name, translationCode(locale)); resolved = value }
                                catch (cancel: CancellationException) { throw cancel }
                                catch (_: Exception) { value = tag.name }
                            }
                        }
                    }
                    Text(displayed + (tag.count?.let { "  $it" } ?: ""), Modifier.combinedClickable(
                        onClick={ navigate(tag.url?.let { JSONObject().put("type","link").put("url",it) } ?: searchDestination(tag.keyword,tag.filters)) },
                        onLongClick={failure=null; menu=tag}).padding(horizontal=10.dp,vertical=8.dp))
                }
            }
        }
    }
    detail.optString("uploader").takeIf(String::isNotBlank)?.let { Text(prefs.tr("上传者")+" · "+it) }
    menu?.let { tag ->
        val scoped = tag.namespace.takeIf(String::isNotEmpty)?.let { "$it:${tag.name}" }
        fun save(message: String, operation: suspend () -> Unit) {
            saving=true; failure=null
            scope.launch {
                try { operation(); menu=null; Toast.makeText(context,message,Toast.LENGTH_SHORT).show() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { failure="保存失败，请重试" }
                finally { saving=false }
            }
        }
        AlertDialog(onDismissRequest={ if (!saving) menu=null },title={ Text(scoped ?: tag.name) },text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TextButton(enabled=!saving,onClick={
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("",tag.name))
                    menu=null; Toast.makeText(context,prefs.tr("已复制「{label}」",mapOf("label" to tag.name)),Toast.LENGTH_SHORT).show()
                }) { Text(prefs.tr("复制")) }
                TextButton(enabled=!saving,onClick={ menu=null; translation=tag }) { Text(prefs.tr("翻译")) }
                if (site.optJSONObject("capabilities")?.optBoolean("subscriptionUpdates")==true)
                    TextButton(enabled=!saving,onClick={
                        val target = JSONObject().put("keyword",tag.keyword).put("filters",tag.filters ?: JSONObject()).toString()
                        save(prefs.tr("已添加更新订阅")) {
                            sourceCall(context,prefs.proxy) { service,request ->
                                service.saveSubscription(store,null,source,"filter",target,tag.name,request)
                            }
                            scheduleSubscriptionCheck(context)
                        }
                    }) { Text(prefs.tr("订阅此标签更新")) }
                for (entry in listOfNotNull(tag.name,scoped)) TextButton(enabled=!saving,onClick={
                    save(prefs.tr("已屏蔽「{label}」，列表中将隐藏带有该标签的作品",mapOf("label" to entry))) {
                        prefs.addBlockedTag(entry)
                    }
                }) { Text(prefs.tr(if (entry==tag.name) "屏蔽「{label}」" else "仅屏蔽「{label}」",mapOf("label" to entry))) }
                failure?.let { Text(prefs.tr(it)) }
            }
        },confirmButton={},dismissButton={ TextButton(enabled=!saving,onClick={menu=null}) { Text(prefs.tr("取消")) } })
    }
    translation?.let { tag ->
        var result by remember(tag){mutableStateOf<String?>(null)}
        var dictionary by remember(tag){mutableStateOf(false)}
        var failed by remember(tag){mutableStateOf(false)}
        var busy by remember(tag){mutableStateOf(true)}
        var retry by remember(tag){mutableIntStateOf(0)}
        LaunchedEffect(tag,retry){
            busy=true;failed=false
            try {
                val local=withContext(Dispatchers.IO){Dictionaries.translation(context,source,prefs.copy.locale(),tag.name,tag.namespace)}
                dictionary=local!=null
                result=local ?: translate(context,prefs.proxy,tag.name,translationCode(prefs.copy.locale()))
            } catch(e:CancellationException){throw e} catch(_:Exception){failed=true}
            finally{busy=false}
        }
        AlertDialog(onDismissRequest={translation=null},title={ Text(prefs.tr("划词翻译")) },
            text={ Column(Modifier.verticalScroll(rememberScrollState())) {
                SelectionContainer { Text(tag.name) }
                if(dictionary)Text(prefs.tr("词库译文"))
                if(busy)LinearProgressIndicator()
                result?.let { SelectionContainer { Text(it) } }
                if(failed)Text(prefs.tr("翻译失败，请重试"))
                FlowRow {
                    if(!dictionary)TextButton(enabled=!busy,onClick={retry++}){Text(prefs.tr("重试"))}
                    TextButton(enabled=result!=null,onClick={
                        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("",result))
                    }){Text(prefs.tr("复制译文"))}
                }
            } },confirmButton={ TextButton(onClick={translation=null}) { Text(prefs.tr("关闭")) } })
    }
}

internal fun webAddress(raw: String): Uri? {
    if (raw.length>8192 || raw.any { it<=' ' || it=='\\' || it.code==127 }) return null
    val uri=Uri.parse(raw)
    val host=uri.host?.lowercase() ?: return null
    return uri.takeIf { it.scheme in listOf("https","http") && it.userInfo==null && '.' in host &&
        !host.endsWith(".local") && !host.endsWith(".localhost") }
}

@Composable
internal fun DetailDestination(store: ProgressStore, prefs: ReaderPreferences, source: String, site: JSONObject,
                              catalog: List<JSONObject>, route: JSONObject, back: () -> Unit) {
    val context=LocalContext.current
    var sites by remember { mutableStateOf(catalog) }
    var target by remember { mutableStateOf<JSONObject?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val reader=rememberSiteReader(prefs)
    LaunchedEffect(attempt) {
        error=null
        try {
            if (sites.isEmpty() && route.getString("type") in setOf("link","domain","allSites"))
                sites=JSONArray(sourceCall(context,prefs.proxy){s,r->s.discoverySources(r)}).objects()
            if (route.getString("type")!="link") { target=route; return@LaunchedEffect }
            val raw=route.getString("url")
            val uri=requireNotNull(webAddress(raw))
            for (key in (listOf(source)+sites.map { it.getString("key") }).distinct()) {
                val manifest=if(key==source) site else JSONObject(sourceCall(context,prefs.proxy){s,r->s.sourceManifest(key,r)})
                val domains=manifest.optJSONArray("domains").strings()+listOfNotNull(Uri.parse(manifest.optString("homepage")).host)
                fun matches(host: String?)=host!=null && domains.any { host.equals(it,true) || host.endsWith("."+it,true) }
                if (!matches(uri.host)) continue
                val caps=manifest.optJSONObject("capabilities") ?: continue
                if (caps.optBoolean("resolveContentLink")) {
                    val value=reader.read(context,prefs.proxy){s,r->s.browse(key,BrowseMethod.RESOLVE_CONTENT_LINK,JSONArray().put(raw).toString(),r)}
                    val result=org.json.JSONTokener(value).nextValue() as? JSONObject ?: continue
                    val link=webAddress(result.optString("url"))
                    when(result.optString("type")) {
                        "work" -> if(result.optString("id").length in 1..8192) { target=result.put("source",key);return@LaunchedEffect }
                        "search" -> if(caps.optBoolean("searchLink") && link?.scheme=="https" && matches(link.host)) {
                            target=result.put("type","searchLink").put("source",key);return@LaunchedEffect
                        }
                        "external" -> if(link!=null && matches(link.host)) {
                            context.startActivity(Intent(Intent.ACTION_VIEW,link)); back();return@LaunchedEffect
                        }
                    }
                } else if(caps.optBoolean("detail")) {
                    val match=manifest.optJSONArray("linkPatterns").strings().mapNotNull { Regex(it).find(raw) }.minByOrNull { it.range.first }
                    if(match!=null) { target=JSONObject().put("type","work").put("source",key).put("id",match.groups[if(match.groups.size>1)1 else 0]?.value);return@LaunchedEffect }
                }
            }
            context.startActivity(Intent(Intent.ACTION_VIEW,uri));back()
        } catch(e:CancellationException){ throw e }
        catch(e:Exception){ error=sourceMessage(e) }
    }
    error?.let { SourceReadFailure(source,it,prefs){attempt++};return }
    val page=target ?: run { CircularProgressIndicator();return }
    val keyword=page.optString("keyword")
    if(page.getString("type") in setOf("domain","allSites")) {
        val allSites=page.getString("type")=="allSites"
        AggregateSearch(store,prefs,sites.filter { (allSites || it.optString("category")==site.optString("category")) && it.optBoolean("search") && !it.optBoolean("metadata") },keyword)
        return
    }
    var entry by rememberSaveable { mutableStateOf<String?>(null) }
    BackHandler(entry!=null) {entry=null}
    val row=remember(entry){ entry?.let(::JSONObject) }
    SiteBrowser(store,prefs,page.optString("source",source),row?.getString("id") ?: page.opt("id") as? String,row,
        catalog=sites,initialSearch=keyword,initialFilters=page.optJSONObject("filters")?.toString() ?: "{}",
        searchLink=page.opt("url") as? String) {entry=it.toString()}
}
