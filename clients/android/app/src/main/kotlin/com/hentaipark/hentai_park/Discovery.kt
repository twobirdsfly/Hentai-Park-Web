package com.hentaipark.hentai_park

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else List(length()) { optJSONObject(it) }.filterNotNull()

internal val domainNames = mapOf("feed" to "吃瓜", "gallery" to "三次元美图", "illustration" to "二次元美图",
    "doujin" to "本子", "anime" to "里番", "jav" to "JAV", "adult" to "成人视频", "shortvideo" to "短视频",
    "aiDrama" to "AI短剧", "recording" to "录播", "live" to "直播", "asmr" to "音声", "novel" to "小说",
    "tavern" to "酒馆", "onlineGame" to "在线游戏", "game" to "游戏资源", "other" to "创作社区")

internal fun JSONObject.isOrdinarySite(): Boolean =
    !optBoolean("rankingOnly") && !optBoolean("metadata") && !optBoolean("reverseOnly") && (optBoolean("feed") || optBoolean("search") || optBoolean("unavailable"))

internal fun JSONObject.hasMetadataFor(domain: String): Boolean {
    if (!optBoolean("metadata") && !(optBoolean("rankingOnly") && optBoolean("metadataDetail"))) return false
    if (optString("category") == domain) return true
    val categories = optJSONArray("rankingCategories") ?: return false
    return (0 until categories.length()).any { categories.optString(it) == domain }
}

internal fun sourceMessage(e: Exception) = when (e) {
    is SourceFailure.LoginRequired -> "这个站点需要登录后才能浏览"
    is ManualReadDismissed -> if (e.reviewed) "请核对原站操作结果" else "已取消"
    else -> "站点加载失败，请重试"
}

@Composable
internal fun UseReaderToolbar() {
    val change=LocalReaderToolbar.current
    DisposableEffect(change) {
        change?.invoke(true)
        onDispose { change?.invoke(false) }
    }
}

private val LocalReaderToolbar=staticCompositionLocalOf<((Boolean)->Unit)?> { null }

private val LocalDetailActions = compositionLocalOf<MutableState<(@Composable () -> Unit)?>?> { null }

@Composable
internal fun DetailBarActions(content: @Composable () -> Unit) {
    val slot = LocalDetailActions.current
    if (slot == null) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement=Arrangement.End) { content() }
    } else {
        val latest = rememberUpdatedState(content)
        DisposableEffect(slot) {
            val actions: @Composable () -> Unit = { latest.value() }
            slot.value = actions
            onDispose { if (slot.value === actions) slot.value = null }
        }
    }
}

@Composable
internal fun Discovery(store: ProgressStore, prefs: ReaderPreferences, initialSource: String?, initialId: String?, initialEpisode:String?=null, initialAggregate:Boolean=false, searchDomain:String="", initialPreview:JSONObject?=null, initialSpecial:String="", manageSites:()->Unit, enterDomain:(String)->Unit, leave: () -> Unit) {
    val context = LocalContext.current
    var sources by remember { mutableStateOf<List<JSONObject>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    var source by rememberSaveable { mutableStateOf(initialSource) }
    var id by rememberSaveable { mutableStateOf(initialId) }
    var preview by remember { mutableStateOf(initialPreview) }
    val directoryList = rememberLazyListState()
    val accounts = remember { mutableStateMapOf<String,SiteAccount>() }
    var optionsSite by rememberSaveable { mutableStateOf<String?>(null) }
    var promptManaged by rememberSaveable { mutableStateOf(false) }
    var initialFeed by rememberSaveable { mutableStateOf<String?>(null) }
    var dedicatedSearch by rememberSaveable { mutableStateOf(false) }
    var randomSite by rememberSaveable { mutableStateOf<String?>(null) }
    var randomResult by rememberSaveable { mutableStateOf(false) }
    val domain = searchDomain
    var aggregate by rememberSaveable {mutableStateOf(initialAggregate)}
    var reverse by rememberSaveable {mutableStateOf(initialSpecial=="图片反搜")}
    var special by rememberSaveable {mutableStateOf(initialSpecial.takeIf { it=="排行榜" || it=="搜索作品资料" }.orEmpty())}
    var metadataInput by rememberSaveable(stateSaver = androidx.compose.ui.text.input.TextFieldValue.Saver) {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue())
    }
    var metadataSearch by rememberSaveable { mutableStateOf<String?>(null) }
    val domains = remember(prefs.domainOrder) {
        discoveryDomains(prefs.domainOrder,"all","all")
    }
    fun up() {
        if (optionsSite != null) optionsSite=null
        else if (randomSite != null || randomResult) {
            randomSite=null; randomResult=false; id=null; preview=null; source=null
        }
        else if(reverse){ if(initialSpecial=="图片反搜") leave() else reverse=false }
        else if(aggregate && source==null) { if(initialAggregate) leave() else aggregate=false }
        else if (source==null && metadataSearch!=null) metadataSearch=null
        else if (source==null && special.isNotEmpty()){ if(initialSpecial==special) leave() else special="" }
        else if (initialId != null || source == null || (initialSource != null && id == null)) leave()
        else if (id != null) { id = null; preview = null }
        else { source = null; initialFeed=null; dedicatedSearch=false }
    }
    BackHandler(onBack = ::up)
    val dispatcher=androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
    LaunchedEffect(attempt) {
        if (initialSource != null) return@LaunchedEffect
        failed = false
        try { sources = JSONArray(sourceCall(context, prefs.proxy) { s,r -> s.discoverySources(r) }).objects() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true }
    }
    var readerToolbar by remember { mutableStateOf(false) }
    val changeToolbar=remember { { active:Boolean -> readerToolbar=active } }
    optionsSite?.let { key ->
        SourceOptions(key,prefs,promptManaged=promptManaged){accounts.remove(key);optionsSite=null;promptManaged=false}
        return
    }
    val toolbarActions = remember { mutableStateOf<(@Composable () -> Unit)?>(null) }
    CompositionLocalProvider(LocalReaderToolbar provides changeToolbar, LocalDetailActions provides toolbarActions.takeUnless { readerToolbar }) {
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        if(!readerToolbar)Row(Modifier.fillMaxWidth(), verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            IconButton(onClick = { if(dispatcher!=null)dispatcher.onBackPressed() else up() }) {
                Icon(painterResource(R.drawable.back_action),prefs.tr("返回"))
            }
            if (source == null) Text(prefs.tr(if(reverse)"图片反搜" else if(aggregate)"搜索" else special.ifEmpty{"全部站点"}),Modifier.weight(1f),style=MaterialTheme.typography.headlineSmall,fontFamily=FontFamily.Serif)
            if(source==null && !reverse && !aggregate && special.isEmpty())
                TextButton(onClick=manageSites){Text(prefs.tr("站点管理"))}
            toolbarActions.value?.let { actions ->
                Spacer(Modifier.weight(1f))
                actions()
            }
        }
        val key = source
        if (key != null) {
            key(key) { SiteBrowser(store, prefs, key, id, preview,initialEpisode,catalog=sources.orEmpty(),
                initialFeed=initialFeed,dedicatedSearch=dedicatedSearch) { item -> preview = item; id = item.getString("id") } }
            return@Column
        }
        if (failed) { Failure("站点加载失败，请重试",prefs::tr) { attempt++ }; return@Column }
        val baseline = sources ?: run { CircularProgressIndicator(); return@Column }
        val catalog = remember(baseline,prefs.displayOrder.results) { prefs.displayOrder.apply(baseline) }
        randomSite?.let { selected ->
            val row=catalog.find { it.optString("key")==selected }
            val reader=rememberSiteReader(prefs)
            var problem by remember(selected){mutableStateOf<String?>(null)}
            var retry by remember(selected){mutableIntStateOf(0)}
            LaunchedEffect(selected,retry) {
                problem=null
                try {
                    suspend fun reference(method:BrowseMethod,args:JSONArray):String {
                        val raw=reader.read(context,prefs.proxy){s,r->s.browse(selected,method,args.toString(),r)}
                        val value=org.json.JSONTokener(raw).nextValue()
                        val text=when(value){is String->value;is Number->value.toString();else->""}
                        require(text.isNotBlank() && text.length<=4096 && text.none { it.code<32 })
                        return text
                    }
                    val ref=reference(BrowseMethod.RANDOM,JSONArray().put(JSONObject()))
                    val target=if(row?.optBoolean("resolveLink")==true)reference(BrowseMethod.RESOLVE_LINK,JSONArray().put(ref)) else ref
                    randomResult=true; randomSite=null; id=target; source=selected
                } catch(e:CancellationException){throw e}
                catch(e:Exception){problem=sourceMessage(e)}
            }
            problem?.let { SourceReadFailure(selected,it,prefs){retry++} } ?: CircularProgressIndicator()
            return@Column
        }
        if(reverse){ReverseSearch(store,prefs,catalog);return@Column}
        if(aggregate){
            AggregateSearch(store,prefs,catalog.filter{it.optBoolean("search") && !it.optBoolean("metadata") && it.optString("category") in prefs.homeDomains},initialDomain=domain)
            return@Column
        }
        if(special=="排行榜"){
            Rankings(store,prefs,baseline,catalog,domain)
            return@Column
        }
        if(special.isNotEmpty()){
            val scoped=special=="搜索作品资料"
            val sites=baseline.filter { if(scoped) it.hasMetadataFor(domain) else it.optBoolean("metadata") }
            val keyword=metadataSearch
            if (keyword!=null) {
                AggregateSearch(store,prefs,catalog.filter { it.optBoolean("metadata") && !it.optBoolean("rankingOnly") &&
                    it.optBoolean("search") },keyword,searchLabel="搜索作品资料",initialDomain=domain)
                return@Column
            }
            if(sites.isEmpty()) {
                Text(prefs.tr("没有启用的资料插件"), Modifier.padding(16.dp))
                Text(prefs.tr("在站点管理中启用或安装资料插件"), Modifier.padding(horizontal=16.dp))
            } else if(scoped) {
                SearchField(metadataInput,{metadataInput=it},emptyList(),prefs,false,
                    label=if(domain=="jav") "搜索番号、作品名或演员" else "搜索作品名、标签或作者") { term,_ ->
                    if(term.isNotBlank()) metadataSearch=term
                }
            }
            LazyColumn(state=directoryList){items(sites,key={it.getString("key")}){site->
                ListItem(headlineContent={Text(site.optString("name",site.getString("key")))},modifier=Modifier.clickable{source=site.getString("key")})
            }}
            return@Column
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal=8.dp)){
            TextButton(onClick={aggregate=true}){Text(prefs.tr("搜索"))}
            if(catalog.any{it.optBoolean("rankings")})TextButton(onClick={special="排行榜"}){Text(prefs.tr("排行榜"))}
            if(catalog.any{it.optBoolean("metadata")})TextButton(onClick={special="作品资料"}){Text(prefs.tr("作品资料"))}
            if(catalog.any{it.optBoolean("reverse")})TextButton(onClick={reverse=true}){Text(prefs.tr("图片反搜"))}
        }
        val ordinary = catalog.filterNot {
            it.optBoolean("metadata") || it.optBoolean("rankingOnly") || it.optBoolean("reverseOnly")
        }.groupBy { it.optString("category") }
        var saveFailure by remember { mutableStateOf(false) }
        var opening by remember { mutableStateOf(false) }
        val navScope = rememberCoroutineScope()
        if (saveFailure) Text(prefs.tr("保存失败，请重试"), Modifier.padding(horizontal = 12.dp))
        LazyColumn(state=directoryList) {
            (domains + ordinary.keys.filterNot { it in domains }).forEach { category ->
                val rows = ordinary[category].orEmpty()
                if (rows.isNotEmpty()) {
                    item(key = "domain/"+category) {
                        Row(Modifier.fillMaxWidth().padding(horizontal=16.dp), verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                            Text(prefs.tr(domainNames[category] ?: "站点"), Modifier.weight(1f), style=MaterialTheme.typography.titleMedium)
                            if (category in domains) TextButton(enabled=!opening, onClick={
                                opening = true
                                navScope.launch {
                                    try {
                                        if (category !in prefs.homeDomains) prefs.setHomeScope("all","all")
                                        enterDomain(category)
                                    } catch (_:StorageException) { saveFailure = true }
                                    finally { opening = false }
                                }
                            }) { Text(prefs.tr("进入域")) }
                        }
                    }
                    items(rows, key={it.getString("key")}) { site ->
                        val siteKey=site.getString("key")
                        DirectorySiteRow(site,prefs,accounts,open={source=siteKey},settings={promptManaged=it;optionsSite=siteKey},
                            search={dedicatedSearch=true;source=siteKey},ranking={initialFeed=it;source=siteKey},
                            random={randomSite=siteKey})
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun DirectorySiteRow(site:JSONObject,prefs:ReaderPreferences,accounts:MutableMap<String,SiteAccount>,
                             open:()->Unit,settings:(Boolean)->Unit,
                             search:()->Unit,ranking:(String)->Unit,random:()->Unit) {
    val context=LocalContext.current
    val key=site.getString("key")
    val name=(site.opt("name") as? String)?.takeIf(String::isNotBlank) ?: key
    var menu by remember { mutableStateOf(false) }
    val account=accounts[key]
    LaunchedEffect(menu,key) {
        if((menu || account==null) && site.optBoolean("accountStatus")) try {
            accounts[key]=sourceCall(context,prefs.proxy){s,r->s.siteAccount(key,r)}
        } catch(e:CancellationException){throw e} catch(_:Exception){ /* 保留最近一次确认的状态。 */ }
    }
    val needsAccount=site.optBoolean("accountRequired") && account?.loggedIn!=true
    val status=when {
        site.optBoolean("unavailable")->prefs.tr("站点加载失败，请重试")
        account?.loggedIn==true->account?.name?.takeIf(String::isNotBlank)?.let{prefs.tr("已登录：{name}",mapOf("name" to it))} ?: prefs.tr("已登录")
        needsAccount->prefs.tr("需要登录")
        else->null
    }
    val description=listOfNotNull(status,site.opt("description") as? String).filter(String::isNotBlank).joinToString(" · ")
    ListItem(headlineContent={Text(name)},leadingContent={SiteMark(key,site,prefs,36.dp)},
        supportingContent=description.takeIf(String::isNotEmpty)?.let { {Text(it,maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis)} },
        modifier=Modifier.combinedClickable(onClick=open,onLongClick={settings(false)}),
        trailingContent={Box {
            IconButton(onClick={menu=true}){Icon(painterResource(R.drawable.more_action),prefs.tr("更多"))}
            DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
                if(site.optBoolean("search"))DropdownMenuItem({Text(prefs.tr("在此站点搜索"))},{menu=false;search()})
                if(prefs.dataSavingMode!="super") {
                    (site.opt("rankFeed") as? String)?.let {feed->DropdownMenuItem({Text(prefs.tr("排行"))},{menu=false;ranking(feed)})}
                    if(site.optBoolean("random"))DropdownMenuItem({Text(prefs.tr("随机一部"))},{menu=false;random()})
                }
                if(needsAccount)DropdownMenuItem({Text(prefs.tr("登录或配置账号"))},{menu=false;settings(true)})
                DropdownMenuItem({Text(prefs.tr("站点设置"))},{menu=false;settings(false)})
            }
        }})
}

@Composable
internal fun SiteBrowser(store:ProgressStore, prefs:ReaderPreferences, source:String, id:String?, preview:JSONObject?, initialEpisode:String?=null,catalog:List<JSONObject> = emptyList(), initialSearch:String="", chart:RankingBoard?=null, chartOptions:String="{}", openChartSearch:((String)->Unit)?=null, chartDetails:((JSONObject)->Unit)?=null, metadataView:Boolean=false, metadataContext:JSONObject?=null, initialFilters:String="{}", searchLink:String?=null, initialFeed:String?=null, dedicatedSearch:Boolean=false, initialResults:SearchFirstPage?=null, initialShowBlocked:Boolean=false, initialHidePreviews:Boolean=false, select:(JSONObject)->Unit) {
    val context=LocalContext.current
    val siteReader = rememberSiteReader(prefs)
    var manifest by remember { mutableStateOf<JSONObject?>(null) }
    var images by remember { mutableStateOf<SourceImages?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(source,reload) {
        error=null
        var acquired:SourceImages?=null
        try {
            manifest=chart?.manifest ?: JSONObject(sourceCall(context,prefs.proxy){s,r->s.sourceManifest(source,r)})
            sourceCall(context,prefs.proxy){s,r->acquired=s.sourceImages(source,store,r)}
            images=acquired
            kotlinx.coroutines.awaitCancellation()
        } catch(e:CancellationException){throw e}
        catch(e:Exception){error=sourceMessage(e)}
        finally { images=null; acquired?.close() }
    }
    error?.let { Failure(it,prefs::tr){reload++};return }
    val site=manifest ?: run { CircularProgressIndicator(); return }
    val feeds=remember(site,chart){if(chart!=null)emptyList() else site.optJSONArray("feeds").objects()}
    val boards=remember(site){site.optJSONArray("rankings").objects()}
    val copy=remember(site){CopyCatalog(prefs.copy.locale(), site.optJSONObject("i18n")?.toString())}
    DisposableEffect(copy){onDispose{copy.close()}}
    val capabilities=site.getJSONObject("capabilities")
    var input by rememberSaveable(stateSaver = androidx.compose.ui.text.input.TextFieldValue.Saver) {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(initialSearch))
    }
    var query by rememberSaveable { mutableStateOf(initialSearch) }
    var needsFocus by rememberSaveable { mutableStateOf(dedicatedSearch) }
    var keywords by rememberSaveable { mutableStateOf(ArrayList(initialResults?.terms.orEmpty())) }
    var firstPage by remember { mutableStateOf(initialResults) }
    var board by rememberSaveable { mutableStateOf(false) }
    var feed by rememberSaveable { mutableStateOf(chart?.key ?: initialFeed ?: site.optString("defaultFeed").takeIf { f->feeds.any{it.optString("key")==f} }
        ?: feeds.firstOrNull()?.optString("key") ?: boards.firstOrNull()?.optString("key").orEmpty()) }
    var useInitialFilters by rememberSaveable { mutableStateOf(JSONObject(initialFilters).length() > 0) }
    val searchOnly=dedicatedSearch || (prefs.dataSavingMode=="super" && chart==null && searchLink==null && !metadataView)
    val searching = query.isNotEmpty() || useInitialFilters || searchOnly
    val ranking = !searching && (board || feeds.isEmpty() && boards.isNotEmpty())
    val metadata=metadataView || site.optBoolean("metadataOnly")
    val method=when {
        searchLink != null -> BrowseMethod.SEARCH_LINK
        searching && metadata && !capabilities.optBoolean("search") -> BrowseMethod.METADATA_SEARCH
        searching -> BrowseMethod.SEARCH
        ranking -> BrowseMethod.RANKING
        else -> BrowseMethod.FEED
    }
    val spec=(if(ranking) boards else feeds).find{it.optString("key")==feed}
    var rankingQuery by rememberSaveable{mutableStateOf<String?>(null)}
    BackHandler(rankingQuery!=null){rankingQuery=null}
    rankingQuery?.let{keyword->
        val domain=spec?.optString("category")?.ifBlank{null} ?: site.optString("category")
        AggregateSearch(store,prefs,catalog.filter{it.optBoolean("search") && !it.optBoolean("metadata")},keyword,initialDomain=domain)
        return
    }
    val options=(if(searching) site.optJSONArray("searchFilters") else spec?.optJSONArray("options")).objects()
    val common=(if(searching) site.optJSONObject("searchCommonFilters") else spec?.optJSONObject("commonFilters")) ?: JSONObject()
    var localFilter by rememberSaveable(source,method,feed,query,useInitialFilters){mutableStateOf(if(useInitialFilters) JSONObject().put("options",JSONObject(initialFilters)).toString() else "{}")}
    val filterText=if(chart!=null) chartOptions else localFilter
    var filtering by rememberSaveable{mutableStateOf(false)}
    val filter=remember(prefs.filterJson){prefs.contentFilter()}
    DisposableEffect(filter){onDispose{filter.close()}}
    val keywordPages = remember(source, method, query, feed, filterText, keywords) {
        firstPage?.takeIf { query == it.terms.first() && filterText == "{}" }?.paging?.fork()
            ?: KeywordPages(keywords.takeIf { it.firstOrNull()==query } ?: listOf(query))
    }
    var allRows by remember(keywordPages){mutableStateOf(emptyList<JSONObject>())}
    var showBlocked by rememberSaveable { mutableStateOf(initialShowBlocked) }
    var hidePreviews by rememberSaveable { mutableStateOf(initialHidePreviews) }
    val view=remember(allRows,filter,searching,showBlocked,hidePreviews) {
        allRows.filter { row -> (searching && showBlocked || filter.matchItem(source,row)==null) &&
            (!searching || !hidePreviews || !row.onlyPreviews()) }
    }
    var page by remember(keywordPages){mutableIntStateOf(1)}
    var cursor by remember(keywordPages){mutableStateOf<String?>(null)}
    var offset by remember(keywordPages){mutableIntStateOf(0)}
    var more by remember(keywordPages){mutableStateOf(false)}
    var busy by remember(keywordPages){mutableStateOf(true)}
    var problem by remember(keywordPages){mutableStateOf<String?>(null)}
    var retry by remember {mutableIntStateOf(0)}
    var delivered by remember(keywordPages){mutableStateOf<Pair<Int,Int>?>(null)}
    val list=androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(keywordPages){list.scrollToItem(0)}
    val short=!metadata && site.optString("category")=="shortvideo"
    var albumScope by rememberSaveable(source) { mutableStateOf<String?>(null) }
    albumScope?.let { snapshot ->
        UseReaderToolbar()
        MediaAlbum(store,prefs,source,if(searching) query else site.optString("name",source),snapshot) { albumScope=null }
        return
    }
    if (id != null && !short) {
        key(source, id) {
            var path by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
            val history = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            val related = remember(path) { path.lastOrNull()?.let(::JSONObject) }
            val current = related?.getString("id") ?: id
            BackHandler(path.isNotEmpty()) {
                history.removeState(current)
                path = ArrayList(path.dropLast(1))
            }
            history.SaveableStateProvider(current) {
                var sourcePage by rememberSaveable { mutableStateOf(false) }
                var sourceEntry by rememberSaveable { mutableStateOf<String?>(null) }
                if(sourcePage) {
                    BackHandler { if(sourceEntry!=null)sourceEntry=null else sourcePage=false }
                    val entry=remember(sourceEntry){sourceEntry?.let(::JSONObject)}
                    SiteBrowser(store,prefs,source,entry?.optString("id"),entry,catalog=catalog){sourceEntry=it.toString()}
                    return@SaveableStateProvider
                }
                TranslationPage(current) {
                    OnlineDetail(store, source, current, related ?: preview, metadata && related == null,
                        site, images, prefs, catalog, initialEpisode.takeIf { related == null }, metadataContext, { sourcePage=true }) { row ->
                        val next = row.getString("id")
                        if (next != current) {
                            val index = path.indexOfFirst { JSONObject(it).getString("id") == next }
                            if (next == id || index >= 0) {
                                val keep = if (next == id) 0 else index + 1
                                path.drop(keep).forEach { history.removeState(JSONObject(it).getString("id")) }
                                path = ArrayList(path.take(keep))
                            } else {
                                path = ArrayList(path + row.toString())
                            }
                        }
                    }
                }
            }
        }
        return
    }
    LaunchedEffect(keywordPages,page,retry) {
        if(delivered==page to retry)return@LaunchedEffect
        busy=true;problem=null
        try {
            if(searchOnly && query.isBlank() && !useInitialFilters && JSONObject(filterText).length()==0){more=false;return@LaunchedEffect}
            if (feed.isEmpty() && !searching && searchLink==null) {more=false;return@LaunchedEffect}
            val selection=JSONObject(filterText)
            val chosen=selection.optJSONObject("options") ?: JSONObject()
            val options=JSONObject().put("page",page).put("cursor",cursor).put("options",chosen).put("common",selection.optJSONObject("common") ?: JSONObject())
            val args=when(method) {
                BrowseMethod.SEARCH_LINK -> JSONArray().put(searchLink).put(options)
                BrowseMethod.SEARCH -> JSONArray().put(options.put("keyword",query).put("filters",chosen))
                BrowseMethod.METADATA_SEARCH -> JSONArray().put(query).put(JSONObject().put("category",site.optString("category")))
                BrowseMethod.RANKING -> JSONArray().put(feed).put(options.put("offset",offset))
                else -> JSONArray().put(feed).put(options)
            }
            val initial = firstPage?.takeIf { page == 1 && query == it.terms.first() && filterText == "{}" }
            firstPage = null
            val result=if (initial != null) initial.document else if (method==BrowseMethod.SEARCH && (initialResults!=null || keywords.size>1)) {
                keywordPages.next { word, number, token ->
                    val opts=JSONObject(options.toString()).put("keyword",word).put("page",number).put("cursor",token)
                    JSONObject(siteReader.read(context,prefs.proxy){s,r->s.browse(source,method,JSONArray().put(opts).toString(),r)})
                }
            } else {
                val raw=siteReader.read(context,prefs.proxy){s,r->s.browse(source,method,args.toString(),r)}
                if (method==BrowseMethod.METADATA_SEARCH) JSONObject().put("items",JSONArray(raw)) else JSONObject(raw)
            }
            val fresh=(result.optJSONArray("items").objects() + result.optJSONArray("sections").objects().flatMap { it.optJSONArray("items").objects() })

            offset+=result.optJSONArray("items")?.length() ?: 0
            val next=if(result.isNull("cursor")) null else result.optString("cursor")
            more=result.optBoolean("hasNext") && (next==null || next!=cursor)
            cursor=next
            allRows=((if(page==1) emptyList() else allRows)+fresh).distinctBy { it.optString("id").ifBlank {it.optString("workId").ifBlank {it.toString()}} }
            delivered=page to retry
        } catch(e:CancellationException){throw e}
        catch(e:Exception){problem=sourceMessage(e)}
        finally {busy=false}
    }
    if (short && id!=null) {
        key(id) {
            val starting=remember(id){view}
            var seed by remember {mutableStateOf(preview ?: starting.find{it.optString("id")==id})}
            var missing by remember {mutableStateOf(false)}
            LaunchedEffect(id){
                if(seed==null)try {seed=withContext(Dispatchers.IO){store.storedWork(source,id)?.let(::JSONObject)};missing=seed==null}
                catch(e:CancellationException){throw e}catch(_:Exception){missing=true}
            }
            val selected=seed ?: view.find{it.optString("id")==id}
            if(selected==null){if(missing)Text(prefs.tr("站点加载失败，请重试")) else CircularProgressIndicator()}
            else {
            val clips=remember(starting,selected,view) {
                (starting+selected+view).distinctBy{it.optString("id")}.map {
                    val item=JSONObject(it.toString()).put("mediaKind","video").put("contentDomain","shortvideo")
                    MovieClip(item.getString("id"),"_",item.optString("title"),item)
                }
            }
            val dispatcher=androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            VerticalMovies(store,source,clips,clips.indexOfFirst{it.work==id},false,prefs,
                {if(more && !busy && problem==null){busy=true;page++}}, {dispatcher?.onBackPressed()})
            }
        }
        return
    }
    if(chart==null) Text(site.optString("name",source),Modifier.padding(horizontal=16.dp),style=MaterialTheme.typography.headlineSmall,fontFamily=FontFamily.Serif)
    if(searchLink==null && chart==null && (capabilities.optBoolean("search") || capabilities.optBoolean("metadataSearch"))) {
        val suggestions = if (capabilities.optBoolean("searchSuggestions")) listOf(SuggestionSite(source,site.optString("name",source))) else emptyList()
        val requester=remember { androidx.compose.ui.focus.FocusRequester() }
        LaunchedEffect(Unit){if(needsFocus){requester.requestFocus();needsFocus=false}}
        SearchField(input, { input = it }, suggestions, prefs, false,focusOnEntry=requester) { keyword, _ ->
            input = androidx.compose.ui.text.input.TextFieldValue(keyword, androidx.compose.ui.text.TextRange(keyword.length))
            keywords = arrayListOf()
            useInitialFilters=false
            query = keyword
        }
        if (!metadata && capabilities.optBoolean("search")) KeywordTranslationButton(input.text.trim(), prefs) {
            keywords = ArrayList(it)
            useInitialFilters=false
            query = it.first()
        }
    }
    if(searchLink==null && chart==null) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal=12.dp),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        if(options.isNotEmpty() || common.length()>0) TextButton(onClick={filtering=true}){Text(prefs.tr("筛选"))}
        if(!searchOnly)(feeds.map { false to it }+boards.map{true to it}).forEach { (rank,f) ->
            val key=f.getString("key")
            FilterChip(!searching && ranking==rank && key==feed,{useInitialFilters=false;board=rank;feed=key;query="";input=androidx.compose.ui.text.input.TextFieldValue("")},
                {Text(copy.text(f.optString("label",key),emptyMap()))})
        }
    }
    if(filtering) DiscoveryFilters(source,feed,query,options,common,filterText,copy,prefs,{filtering=false}) { localFilter=it;filtering=false }
    if(!ranking && !metadata && searchLink==null && site.optString("category")=="other" && capabilities.optBoolean("album") &&
        (if(searching) keywords.size<=1 && (query.isNotBlank() || useInitialFilters) else feed.isNotBlank())) {
        TextButton(onClick={
            val selected=JSONObject(filterText)
            val values=selected.optJSONObject("options") ?: JSONObject()
            val shared=selected.optJSONObject("common") ?: JSONObject()
            albumScope=(if(searching) JSONObject().put("search",JSONObject().put("keyword",query).put("filters",values).put("common",shared))
                else JSONObject().put("feed",feed).put("options",values).put("common",shared)).toString()
        }) { Text(prefs.tr("相册")) }
    }
    if (searching) SearchVisibilityOptions(prefs,showBlocked,hidePreviews,{ showBlocked=it },{ hidePreviews=it })
    LazyColumn(state=list){
        items(view){item->
            val key=if(ranking) item.optString("workId").ifBlank {item.optString("id")} else item.optString("id")
            val boardKind=spec?.optString("kind","work")
            val keyword=item.optString("keyword").ifBlank{item.optString("title")}
            val searchRank=ranking && (boardKind!="work" || spec.optString("feed").isBlank())
            val allowed=(!ranking || boardKind!="seller") && (if(searchRank)keyword.isNotBlank() else key.isNotEmpty() && (metadata || short || capabilities.optBoolean("detail")))
            val open={if(searchRank){if(openChartSearch!=null)openChartSearch(keyword) else rankingQuery=keyword} else select(JSONObject(item.toString()).put("id",key))}
            if(site.optString("type")=="article" && !ranking) {
                Column(Modifier.fillMaxWidth().clickable(enabled=allowed,onClick=open).padding(16.dp),verticalArrangement=Arrangement.spacedBy(8.dp)){
                    Text(item.optString("title"),style=MaterialTheme.typography.titleMedium,fontFamily=FontFamily.Serif)
                    item.optString("uploaded").takeIf{it.isNotBlank()}?.let{Text(it,style=MaterialTheme.typography.bodySmall)}
                    item.optString("cover").takeIf{it.startsWith("https://")}?.let{url->
                        val aspect=item.optDouble("coverAspect",16.0/9.0).takeIf{it.isFinite()} ?: 16.0/9.0
                        OnlinePicture(images,url,item.optString("title"),prefs,cover=true,sourceBlurred=item.optBoolean("coverBlurred"),
                            modifier=Modifier.fillMaxWidth().aspectRatio(aspect.coerceIn(1.0,2.0).toFloat()))
                    }
                }
            } else ListItem(headlineContent={Text(item.optString("title").ifBlank{item.optString("name")},fontFamily=FontFamily.Serif)},
                supportingContent=if(ranking) {{ Column {
                    item.optString("rank").takeIf{it.isNotBlank()}?.let{Text(prefs.tr("第 {rank} 名",mapOf("rank" to it)))}
                    item.optString("subtitle").takeIf{it.isNotBlank()}?.let{Text(it)}
                } }} else null,
                trailingContent=if(chartDetails!=null && boardKind=="work") {{TextButton(onClick={chartDetails(item)}){Text(prefs.tr("详情"))}}} else null,
                leadingContent=item.optString("cover").takeIf { it.startsWith("https://") }?.let { url ->
                    { OnlinePicture(images,url,item.optString("title"),prefs,cover=true,sourceBlurred=item.optBoolean("coverBlurred"),modifier=Modifier.size(60.dp,80.dp)) }
                },
                modifier=Modifier.clickable(enabled=allowed,onClick=open))
        }
        item {
            when {
                problem!=null->SourceReadFailure(source,problem!!,prefs){retry++}
                busy->CircularProgressIndicator(Modifier.padding(16.dp))
                more->TextButton(onClick={if(!busy){busy=true;page++}}){Text(prefs.tr("加载更多"))}
                view.isEmpty()->Text(prefs.tr(when {
                    searchOnly && !capabilities.optBoolean("search")->"此站点不支持搜索"
                    searchOnly && query.isBlank() && !useInitialFilters->"站点页不自动加载作品，输入关键词后搜索"
                    else->"暂无内容"
                }),Modifier.padding(16.dp))
            }
        }
    }
}
