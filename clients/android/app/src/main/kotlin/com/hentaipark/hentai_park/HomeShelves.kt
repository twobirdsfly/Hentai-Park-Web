package com.hentaipark.hentai_park

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.*

internal class HomeShelves {
    var catalog by mutableStateOf<List<JSONObject>?>(null)
    var failed by mutableStateOf(false)
    var revision by mutableIntStateOf(0)
    val previews = mutableStateMapOf<String,HomeFeed>()
    var showBlocked by mutableStateOf(false)
    var translation by mutableStateOf(PageTranslation.Default)
}

private fun JSONArray?.names(): List<String> = buildList {
    val values = this@names ?: return@buildList
    for (i in 0 until values.length()) when (val value = values.opt(i)) {
        is String -> add(value)
        is JSONObject -> add(value.optString("name"))
    }
}.filter(String::isNotBlank)

internal fun JSONObject.filterTags(): List<String> = buildList {
    for (key in listOf("tags", "tagGroups")) {
        val values = optJSONArray(key) ?: continue
        for (i in 0 until values.length()) when (val tag = values.opt(i)) {
            is String -> add(tag)
            is JSONObject -> {
                val namespace = tag.optString("namespace")
                val names = tag.optJSONArray("tags")?.names() ?: listOf(tag.optString("name"))
                for (name in names.filter(String::isNotBlank)) add(if (namespace.isEmpty()) name else "$namespace:$name")
            }
        }
    }
}.distinct()

internal fun JSONObject.filterAuthors(): List<String> = buildList {
    addAll(optJSONArray("authors").names())
    for (key in listOf("uploader", "author")) (opt(key) as? String)?.let(::add)
    for (group in optJSONArray("tagGroups").objects()) if (group.optString("namespace") in setOf("artist","author","group"))
        addAll(group.optJSONArray("tags").names())
}.filter(String::isNotBlank).distinct()

internal fun ContentFilter.matchItem(source: String, item: JSONObject): String? =
    workMatch(source,item.optString("id"),item.optString("title"),item.filterTags(),item.filterAuthors())

@Composable
internal fun LoadHomeSites(home: HomeShelves, prefs: ReaderPreferences, active: Boolean) {
    val context = LocalContext.current
    LaunchedEffect(home, active, home.revision) {
        if (!active || home.catalog != null) return@LaunchedEffect
        home.failed = false
        try {
            home.catalog = JSONArray(sourceCall(context,prefs.proxy) { s,r -> s.discoverySources(r) }).objects()
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { home.failed = true }
    }
}

internal fun LazyListScope.homeShelves(home: HomeShelves, store: ProgressStore, prefs: ReaderPreferences,
                                      domain: String, active: Boolean, enter: (String) -> Unit, open: (String,JSONObject?) -> Unit,
                                      album: (JSONObject,JSONObject)->Unit, directory: () -> Unit) {
    val catalog = home.catalog
    if (catalog == null) {
        item { if (home.failed) Failure("站点加载失败，请重试",prefs::tr) { home.revision++ } else LinearProgressIndicator(Modifier.fillMaxWidth()) }
        return
    }
    val domains = if (domain.isEmpty()) prefs.homeDomains.filter { prefs.homeCategories.isEmpty() || it in prefs.homeCategories } else listOf(domain)
    val ordered = prefs.displayOrder.apply(catalog)
    val configurable = ordered.filter { it.optBoolean("feed") || it.optBoolean("subscription") }
        .groupBy { it.optString("category") }
    val grouped = ordered.filter { site ->
        !site.optBoolean("rankingOnly") && !site.optBoolean("metadata") && !site.optBoolean("reverseOnly") &&
            !site.optBoolean("unavailable") && (prefs.dataSaver || site.optBoolean("feed") || site.optBoolean("subscription"))
    }.groupBy { it.optString("category") }
    var count = 0
    for (category in domains) {
        val sites = grouped[category].orEmpty()
        if (sites.isEmpty()) continue
        val expanded = category in prefs.expandedDomains
        if (domain.isEmpty()) item(key="domain/$category") {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(prefs.tr(domainNames.getValue(category)),Modifier.weight(1f),style=MaterialTheme.typography.titleLarge,fontFamily=FontFamily.Serif)
                val choices = configurable[category].orEmpty()
                if (choices.isNotEmpty()) FeaturedSite(home,prefs,choices)
                if (sites.size > 1) ShelfToggle(prefs,category,true,expanded)
                TextButton(onClick={ enter(category) }) { Text(prefs.tr("进入域")) }
            }
        }
        val visible = if (domain.isNotEmpty() || expanded) sites else sites.take(1)
        items(visible, key={ "site/"+it.getString("key") }) { site ->
            HomeShelf(home,store,prefs,site,active,open,album)
        }
        count += visible.size
    }
    if (count == 0) item {
        val enabled = ordered.any { site ->
            site.optString("category") in domains && !site.optBoolean("rankingOnly") &&
                !site.optBoolean("metadata") && !site.optBoolean("reverseOnly") && !site.optBoolean("unavailable")
        }
        LibraryEmptyState(prefs, R.drawable.nav_discovery,
            if (enabled) "暂时没有内容" else if (domain.isEmpty()) "还没有启用的站点" else "这个分类还没有启用的站点",
            if (enabled) "可切换分类，或通过站点入口浏览和搜索" else "在站点管理中启用或安装站点") {
            Button(onClick = directory) { Text(prefs.tr(if (enabled) "站点" else "查看全部")) }
        }
    }
}

@Composable
private fun FeaturedSite(home: HomeShelves, prefs: ReaderPreferences, sites: List<JSONObject>) {
    var choosing by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    IconButton(onClick={choosing=true}) {
        Icon(painterResource(R.drawable.tune), prefs.tr("选择展示站点"))
    }
    if (!choosing) return
    AlertDialog(onDismissRequest={if(!saving) choosing=false}, title={Text(prefs.tr("选择展示站点"))}, text={
        Column {
            if (failed) Text(prefs.tr("保存失败，请重试"))
            LazyColumn {
                items(sites,key={it.getString("key")}) { site ->
                    val id = site.getString("key")
                    Row(Modifier.fillMaxWidth().clickable(enabled=!saving) {
                        saving=true
                        scope.launch {
                            try {
                                val first = home.catalog.orEmpty().first { it.optString("category") == site.optString("category") }
                                sourceCall(context,prefs.proxy) { s,r -> s.movePlugin(id,first.getString("key"),false,r) }
                                prefs.displayOrder.clear()
                                home.catalog=null
                                home.revision++
                                choosing=false
                            } catch (e: CancellationException) { throw e }
                            catch (_: Exception) { failed=true }
                            finally { saving=false }
                        }
                    }.padding(vertical=8.dp), verticalAlignment=Alignment.CenterVertically) {
                        RadioButton(site === sites.first(),onClick=null)
                        Text(site.optString("name",id),Modifier.padding(start=12.dp))
                    }
                }
            }
        }
    },confirmButton={TextButton(enabled=!saving,onClick={choosing=false}) { Text(prefs.tr("取消")) }})
}

@Composable
private fun ShelfToggle(prefs: ReaderPreferences, id: String, domain: Boolean, selected: Boolean) {
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val action = if (domain) {
        if (selected) "收起为仅显示首个站点" else "展开域内全部站点"
    } else if (selected) "隐藏该站点的作品并停止自动加载" else "显示该站点的作品并自动加载"
    val run = {
        saving = true
        scope.launch {
            try { prefs.toggleHomeSection(id,domain); failed=false }
            catch (_: StorageException) { failed=true }
            finally { saving=false }
        }
        Unit
    }
    if (domain) TextButton(onClick=run,enabled=!saving) { Text(prefs.tr(if(selected) "收起" else "展开")) }
    else IconButton(onClick=run,enabled=!saving) {
        Icon(painterResource(if(selected) R.drawable.visibility else R.drawable.visibility_off),prefs.tr(action))
    }
    if (failed) Text(prefs.tr("保存失败，请重试"))
}

@Composable
private fun HomeShelf(home: HomeShelves, store: ProgressStore, prefs: ReaderPreferences, site: JSONObject,
                      active: Boolean, open: (String,JSONObject?) -> Unit, album:(JSONObject,JSONObject)->Unit) {
    val id = site.getString("key")
    val visible = id !in prefs.hiddenHomeSources
    val arguments = remember(site) { site.entryArguments() }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp,end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        SiteMark(id,site,prefs,24.dp)
        Text(site.optString("name",id),Modifier.weight(1f).padding(start=8.dp),style=MaterialTheme.typography.titleSmall)
        ShelfToggle(prefs,id,false,visible)
        if(visible && !prefs.dataSaver && site.optBoolean("album") && arguments!=null) {
            TextButton(onClick={
                val args=JSONArray(arguments)
                album(site,JSONObject().put("feed",args.getString(0)).put("options",args.getJSONObject(1).getJSONObject("options")))
            }) { Text(prefs.tr("相册")) }
        }
        TextButton(onClick={open(id,null)}) { Text(prefs.tr("进入")) }
    }
    LaunchedEffect(visible) { if (!visible) home.previews.remove(id) }
    if (prefs.dataSaver || !visible || arguments == null) return
    val context = LocalContext.current
    val session = remember(id, arguments, prefs.proxy, home.revision) {
        home.previews[id]?.takeIf { it.arguments == arguments && it.proxy == prefs.proxy }
            ?: HomeFeed(arguments,prefs.proxy).also { home.previews[id] = it }
    }
    val position = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val retry = { scope.launch { session.load(context,id,retry=true) }; Unit }
    val rows by remember(session,home.showBlocked,prefs.filterJson) {
        derivedStateOf {
            if (home.showBlocked || !prefs.hasBlockRules) session.items.toList()
            else prefs.contentFilter().use { filter -> session.items.filter { filter.matchItem(id,it)==null } }
        }
    }
    LaunchedEffect(session,active,home.showBlocked,prefs.filterJson) {
        if (!active) return@LaunchedEffect
        var fills = 0
        var first = -1
        snapshotFlow {
            val layout = position.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()
            val nearEnd = rows.isEmpty() || (last != null && last.index >= rows.lastIndex &&
                last.offset + last.size - layout.viewportEndOffset < layout.viewportSize.width / 2)
            Triple(position.firstVisibleItemIndex,rows.size,nearEnd)
        }.collect { (index,_,nearEnd) ->
            if (index != first) { first=index; fills=0 }
            if (nearEnd && fills < 3) { fills++; session.load(context,id) }
        }
    }
    var images by remember { mutableStateOf<SourceImages?>(null) }
    val needsImages by remember(session) {
        derivedStateOf { session.items.any { it.optString("cover").startsWith("https://") } }
    }
    LaunchedEffect(session,active,needsImages) {
        if (!active || !needsImages) return@LaunchedEffect
        try {
            receiveHandle(context,prefs.proxy,{ s,r -> s.sourceImages(id,store,r) }) { images=it }
            awaitCancellation()
        } catch (e: CancellationException) { throw e }
        catch (_: SourceFailure) { images=null }
        finally { images?.close(); images=null }
    }
    session.error?.let { Failure(it,prefs::tr,retry) }
    if (rows.isEmpty()) {
        if (session.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (session.error==null) Failure("暂时没有内容",prefs::tr,retry)
    } else {
        SiteWorkShelf(site, rows, images, prefs, home.translation.enabled(prefs), wide=200.dp,
            position=position,tail={
                if (session.more || session.error!=null) item("tail/$id") {
                    Box(Modifier.width(112.dp),contentAlignment=Alignment.Center) {
                        if (session.loading) CircularProgressIndicator()
                        else OutlinedButton(onClick=retry) { Text(prefs.tr(if(session.error==null) "加载更多" else "重试")) }
                    }
                }
            }) { open(id,it) }
    }
}

@Composable
internal fun SiteWorkShelf(site: JSONObject, rows: List<JSONObject>, images: SourceImages?, prefs: ReaderPreferences,
    translated: Boolean, wide: androidx.compose.ui.unit.Dp = 160.dp, narrow: androidx.compose.ui.unit.Dp = 112.dp,
    position: LazyListState = rememberLazyListState(), tail: LazyListScope.() -> Unit = {},
    open: (JSONObject) -> Unit) {
    LazyRow(state=position,contentPadding=PaddingValues(horizontal=16.dp),horizontalArrangement=Arrangement.spacedBy(10.dp),
        verticalAlignment=Alignment.CenterVertically) {
        items(rows,key={it.getString("id")}) { row ->
            val title=row.optString("title")
            val kind = site.optString("type")
            val live = site.optString("category") == "live"
            val aspect = row.optDouble("coverAspect").takeIf { it.isFinite() && it > 0 }?.toFloat()
                ?: if (live || kind == "video") 16f/9 else .7f
            Column(Modifier.width(if(aspect > 1) wide else narrow).clickable { open(row) }.padding(vertical=6.dp)) {
                val cover=row.optString("cover")
                val frame = Modifier.fillMaxWidth().aspectRatio(aspect.coerceIn(.45f,2.4f)).clip(MaterialTheme.shapes.small)
                if (cover.startsWith("https://")) OnlinePicture(images,cover,title,prefs,cover=true,
                    sourceBlurred=row.optBoolean("coverBlurred"),modifier=frame)
                else CoverPlaceholder(kind, if(live) title else null, frame)
                if (!live) {
                    Spacer(Modifier.height(4.dp))
                    RemoteText(title,translated,prefs,
                        style=MaterialTheme.typography.bodyMedium.copy(fontFamily=FontFamily.Serif),maxLines=2)
                }
            }
        }
        tail()
    }
}
