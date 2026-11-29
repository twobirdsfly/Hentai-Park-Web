package com.hentaipark.hentai_park

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.LibraryWork

internal class LibraryFilters {
    var query by mutableStateOf("")
    var sort by mutableStateOf("recent")
    var category by mutableStateOf("")
    var uncategorized by mutableStateOf(false)
    var domain by mutableStateOf("")
    var source by mutableStateOf("")
    var media by mutableStateOf("")
    var status by mutableStateOf("")
    var searching by mutableStateOf(false)
    var advanced by mutableStateOf(false)
    var translation by mutableStateOf(PageTranslation.Default)
    val active: Boolean get() = uncategorized || listOf(query.trim(), category, domain, source, media, status).any { it.isNotEmpty() }

    private fun matchesCategories(names: List<String>) = if (uncategorized) names.isEmpty() else category.isEmpty() || category in names

    fun matches(row: LibraryWork, sourceKind: String?): Boolean {
        val term = query.trim()
        return (term.isEmpty() || row.title.contains(term, true) || row.source.contains(term, true)) &&
            matchesCategories(row.categoryNames) && (domain.isEmpty() || domain == row.contentDomain) &&
            (source.isEmpty() || source == row.source) && (media.isEmpty() || media == (row.itemKind ?: sourceKind ?: "comic")) &&
            (status.isEmpty() || status == row.downloadStatus?.toString())
    }

    fun matchesRecording(row: org.json.JSONObject, library: List<LibraryWork>): Boolean {
        val site = row.optString("source")
        val term = query.trim()
        return (term.isEmpty() || row.optString("title").contains(term, true) || site.contains(term, true)) &&
            (source.isEmpty() || source == site) && (domain.isEmpty() || domain == "live") &&
            (media.isEmpty() || media == "video") &&
            matchesCategories(library.firstOrNull { it.source == site && it.workId == row.optString("work") }?.categoryNames.orEmpty())
    }

    fun matchesGame(row: org.json.JSONObject, library: List<LibraryWork>): Boolean {
        val item=row.getJSONObject("item")
        val key=row.gameKey()
        val term=query.trim()
        val state=listOf("queued","running","paused","done","failed").indexOf(row.getString("status"))
        return (term.isEmpty() || item.optString("title").contains(term,true) || key.source.contains(term,true)) &&
            (source.isEmpty() || source==key.source) && (domain.isEmpty() || domain==item.optString("contentDomain","game")) &&
            (media.isEmpty() || media==item.optString("mediaKind","game")) && (status.isEmpty() || status==state.toString()) &&
            matchesCategories(library.firstOrNull { it.source==key.source && it.workId==key.work }?.categoryNames.orEmpty())
    }

    companion object {
        val Saver = listSaver<LibraryFilters, String>(
            save = { listOf(it.query, it.sort, it.category, it.domain, it.source, it.media, it.status, it.searching.toString(), it.advanced.toString(), it.translation.name,it.uncategorized.toString()) },
            restore = { values -> LibraryFilters().apply {
                query = values[0]; sort = values[1]; category = values[2]; domain = values[3]
                source = values[4]; media = values[5]; status = values[6]
                searching = values.getOrNull(7)?.toBoolean() ?: query.isNotEmpty()
                advanced = values.getOrNull(8).toBoolean()
                translation = PageTranslation.entries.find { it.name == values.getOrNull(9) } ?: PageTranslation.Default
                uncategorized = values.getOrNull(10).toBoolean()
            } },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadFilters(filters: LibraryFilters, prefs: ReaderPreferences) {
    ModalBottomSheet(onDismissRequest = { filters.advanced = false }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp)) {
            val media = listOf("" to "全部", "comic" to "漫画", "video" to "视频", "voice" to "音声",
                "novel" to "小说", "tavern" to "酒馆", "game" to "游戏", "article" to "吃瓜", "mixed" to "混合", "unknown" to "未知")
            val states = listOf("" to "全部", "0" to "等待中", "1" to "正在下载", "2" to "已暂停", "3" to "已完成", "4" to "下载失败")
            Text(prefs.tr("类型"), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((kind, label) in media) FilterChip(filters.media == kind, { filters.media = kind }, { Text(prefs.tr(label)) })
            }
            Spacer(Modifier.height(16.dp))
            Text(prefs.tr("下载状态"), style = MaterialTheme.typography.titleMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((status, label) in states) FilterChip(filters.status == status, { filters.status = status }, { Text(prefs.tr(label)) })
            }
        }
    }
}

@Composable
internal fun rememberLibraryFilters() = rememberSaveable(saver = LibraryFilters.Saver) { LibraryFilters() }

@Composable
internal fun FavoriteSelectionHeader(
    prefs: ReaderPreferences, count: Int, enabled: Boolean, cancel: () -> Unit,
    categorize: () -> Unit, markRead: () -> Unit, migrate: () -> Unit, remove: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val category = prefs.tr("分类")
    val labels = listOf(category, prefs.tr("标为已读"), prefs.tr("迁移到其他站点"), prefs.tr("取消收藏"))
    val actions = listOf(categorize, markRead, migrate, remove)
    val icons = listOf(R.drawable.folder_action, R.drawable.read_action, R.drawable.migrate_action, R.drawable.unfavorite_action)
    val text = androidx.compose.ui.text.rememberTextMeasurer().measure(category, MaterialTheme.typography.labelMedium)
    val labelWidth = with(androidx.compose.ui.platform.LocalDensity.current) { text.size.width.toDp() }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = (labelWidth + 16.dp).coerceAtLeast(48.dp) + 156.dp > maxWidth / 2
        Row(Modifier.fillMaxWidth().padding(horizontal=4.dp), verticalAlignment=Alignment.CenterVertically) {
            IconButton(onClick=cancel) { Icon(painterResource(R.drawable.close_action), prefs.tr("取消选择")) }
            Text(prefs.tr("已选 {value0}", mapOf("value0" to count.toString())), Modifier.weight(1f), style=MaterialTheme.typography.titleLarge)
            if (compact) Box {
                IconButton(onClick={ menu = true }) { Icon(painterResource(R.drawable.more_action), prefs.tr("更多")) }
                DropdownMenu(expanded=menu, onDismissRequest={ menu=false }) {
                    labels.forEachIndexed { i, label ->
                        DropdownMenuItem(text={Text(label)}, leadingIcon={Icon(painterResource(icons[i]), null)},
                            enabled=enabled && (i != 1 || !prefs.incognito), onClick={menu=false; actions[i]()})
                    }
                }
            } else {
                TextButton(enabled=enabled, onClick=categorize) { Text(category) }
                for (i in 1..3) IconButton(enabled=enabled && (i != 1 || !prefs.incognito), onClick=actions[i]) {
                    Icon(painterResource(icons[i]), labels[i])
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LibraryHeader(title: String, prefs: ReaderPreferences, filters: LibraryFilters, grid: Boolean, enabled: Boolean,
                          toggleGrid: () -> Unit, actions: List<Pair<String, () -> Unit>>, onUpdates: (() -> Unit)? = null) {
    var menu by remember { mutableStateOf(false) }
    val phone = androidx.compose.ui.platform.LocalConfiguration.current.smallestScreenWidthDp < 600
    val buttons: @Composable () -> Unit = {
        Row(verticalAlignment=Alignment.CenterVertically) {
            PageTranslationAction(prefs, filters.translation, true) { filters.translation=it }
            IconButton(enabled=enabled, onClick={ filters.searching = !filters.searching; if (!filters.searching) filters.query="" }) {
                Icon(painterResource(if (filters.searching) R.drawable.close_action else R.drawable.search_action), prefs.tr(if (filters.searching) "关闭搜索" else "搜索"), Modifier.size(if (phone && !filters.searching) 22.dp else 24.dp))
            }
            IconButton(enabled=enabled, onClick=toggleGrid) {
                Icon(painterResource(if (grid) R.drawable.list_action else R.drawable.grid_action), prefs.tr(if (grid) "切换为列表" else "切换为网格"))
            }
            IconToggleButton(checked=filters.advanced, enabled=enabled, onCheckedChange={ filters.advanced=it }) {
                Icon(painterResource(if (phone) R.drawable.library_filter else R.drawable.tune), prefs.tr(if (title == "收藏") "筛选与排序" else "筛选"))
            }
            Box {
                IconButton(enabled=enabled, onClick={ menu=true }) { Icon(painterResource(R.drawable.more_action), prefs.tr("更多")) }
                DropdownMenu(expanded=menu, onDismissRequest={menu=false}) {
                    for ((key, action) in actions) DropdownMenuItem(text={Text(prefs.tr(key))},onClick={menu=false;action()})
                }
            }
        }
    }
    val header = if (phone) Modifier.fillMaxWidth().height(64.dp).padding(horizontal=16.dp)
        else Modifier.fillMaxWidth().padding(start=16.dp,end=4.dp)
    if (title == "收藏") {
        Row(header, verticalAlignment=Alignment.CenterVertically) {
            if (filters.searching) {
                val focus = remember { androidx.compose.ui.focus.FocusRequester() }
                androidx.compose.foundation.text.BasicTextField(filters.query, { filters.query = it },
                    modifier=Modifier.weight(1f).focusRequester(focus), singleLine=true,
                    textStyle=MaterialTheme.typography.bodyLarge.copy(color=MaterialTheme.colorScheme.onSurface),
                    decorationBox={ field ->
                        Box {
                            if (filters.query.isEmpty()) Text(prefs.tr("搜索书架"), maxLines=1)
                            field()
                        }
                    })
                LaunchedEffect(Unit) { focus.requestFocus() }
            } else if (onUpdates != null) ShelfSegments(prefs, false, onUpdates, Modifier.weight(1f))
            else Text(prefs.tr(title), Modifier.weight(1f), style=MaterialTheme.typography.headlineSmall, fontFamily=FontFamily.Serif)
            if(phone && !filters.searching) Spacer(Modifier.width(16.dp))
            buttons()
        }
    } else Row(header,verticalAlignment=Alignment.CenterVertically) {
        Text(prefs.tr(title), Modifier.weight(1f).padding(vertical=8.dp),maxLines=1,
            overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,style=MaterialTheme.typography.headlineSmall, fontFamily=FontFamily.Serif,
            letterSpacing=if(phone && androidx.compose.ui.platform.LocalDensity.current.fontScale>1f) (-.25).sp else 0.sp)
        if(phone) Spacer(Modifier.width(16.dp))
        buttons()
    }

}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LibraryScopeChoices(rows: List<LibraryWork>, filters: LibraryFilters, prefs: ReaderPreferences,
                                store:ProgressStore,catalog:List<org.json.JSONObject>,revision:Int,
                                recordings: List<org.json.JSONObject> = emptyList(), games: List<org.json.JSONObject> = emptyList()) {
    var creating by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf("") }
    var failure by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    val scope=rememberCoroutineScope()
    val categories by produceState<Result<List<String>>?>(null,store,revision,reload) {
        value=try { Result.success(withContext(Dispatchers.IO){store.libraryCategories(null,null).map{it.name}}) }
        catch(e:CancellationException){throw e} catch(e:Exception){Result.failure(e)}
    }
    val byKey=catalog.associateBy { it.getString("key") }
    val defaultKey="\u0000"
    if(creating)AlertDialog(onDismissRequest={if(!busy)creating=false},title={Text(prefs.tr("新建分类"))},text={
        Column { OutlinedTextField(name,{name=it;failure=false},singleLine=true,enabled=!busy)
            if(failure)Text(prefs.tr("保存失败，请重试"),color=MaterialTheme.colorScheme.error) }
    }, dismissButton={TextButton(enabled=!busy,onClick={creating=false}){Text(prefs.tr("取消"))}},
        confirmButton={TextButton(enabled=name.isNotBlank() && !busy,onClick={
            busy=true
            scope.launch {
                try {val clean=name.trim();withContext(Dispatchers.IO){store.nameCategory(null,clean)}
                    filters.category=clean;filters.uncategorized=false;creating=false;reload++}
                catch(e:CancellationException){throw e} catch(_:Exception){failure=true} finally{busy=false}
            }
        }){Text(prefs.tr("保存"))}})
    val phone = androidx.compose.ui.platform.LocalConfiguration.current.smallestScreenWidthDp < 600
    FlowRow(Modifier.fillMaxWidth().padding(horizontal=16.dp), horizontalArrangement=Arrangement.spacedBy(if(phone) 8.dp else 6.dp),
        verticalArrangement=Arrangement.spacedBy(if(phone) 8.dp else 0.dp)) {
        val domains=(prefs.domainOrder+domainNames.keys+rows.mapNotNull { it.contentDomain }).distinct().associateWith { prefs.tr(domainNames[it] ?: it) }
        LibraryChoice(prefs.tr("全部域"),filters.domain,domains) { filters.domain=it;filters.source="" }
        val sites=(rows.filter{filters.domain.isEmpty() || it.contentDomain==filters.domain}.map{it.source} +
            catalog.filter{filters.domain.isEmpty() || it.optString("category")==filters.domain}.map{it.getString("key")} +
            recordings.filter{filters.domain.isEmpty() || filters.domain=="live"}.map{it.getString("source")} +
            games.map{it.getJSONObject("item")}.filter{filters.domain.isEmpty() || filters.domain==it.optString("contentDomain","game")}.map{it.getString("source")}).distinct()
            .associateWith{if(it=="local")prefs.tr("本地") else byKey[it]?.optString("name",it) ?: it}.toList().sortedBy{it.second}.toMap()
        LibraryChoice(prefs.tr("全部站点"),filters.source,sites) { filters.source=it }
        val names=(categories?.getOrNull().orEmpty()+rows.flatMap{it.categoryNames}).distinct().associateWith{it}
        LibraryChoice(prefs.tr("全部分类"),if(filters.uncategorized)defaultKey else filters.category,mapOf(defaultKey to prefs.tr("默认"))+names,
            prefs.tr("新建分类") to {name="";failure=false;creating=true}) { filters.uncategorized=it==defaultKey;filters.category=if(filters.uncategorized)"" else it }

    }
    if(categories?.isFailure==true)Failure("加载失败",prefs::tr){reload++}
}

@Composable
private fun LibraryChoice(all: String, selected: String, options: Map<String, String>, footer:Pair<String,()->Unit>?=null, change: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        if (androidx.compose.ui.platform.LocalConfiguration.current.smallestScreenWidthDp < 600) {
            Box(Modifier.heightIn(min=48.dp).clickable { expanded=true },contentAlignment=Alignment.Center) {
                Surface(shape=androidx.compose.foundation.shape.CircleShape,
                    color=if(selected.isNotEmpty()) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Row(Modifier.heightIn(min=36.dp).padding(start=14.dp,end=8.dp),verticalAlignment=Alignment.CenterVertically) {
                        Text(options[selected] ?: all,style=MaterialTheme.typography.labelLarge,maxLines=1,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier=Modifier.weight(1f,fill=false))
                        Icon(painterResource(R.drawable.dropdown_arrow),null,Modifier.size(22.dp))
                    }
                }
            }
        } else FilterChip(selected.isNotEmpty(), { expanded = true }, label = { Text(options[selected] ?: all) },
            trailingIcon={ Icon(painterResource(R.drawable.dropdown_arrow),null,Modifier.size(20.dp)) },shape = MaterialTheme.shapes.extraLarge,
            border=null,colors=FilterChipDefaults.filterChipColors(containerColor=MaterialTheme.colorScheme.surfaceContainerHigh))
        DropdownMenu(expanded, { expanded = false }) {
            for ((id, text) in mapOf("" to all) + options) DropdownMenuItem(
                text = { Text(text) },
                onClick = { change(id); expanded = false },
            )
            footer?.let { (label,action) -> DropdownMenuItem(text={Text(label)},onClick={expanded=false;action()}) }
        }
    }
}


@Composable
internal fun ShelfSegments(prefs: ReaderPreferences, updates: Boolean, switch: () -> Unit, modifier: Modifier = Modifier) {
    val scroll = rememberScrollState()
    LaunchedEffect(updates, scroll.maxValue) { scroll.scrollTo(if (updates) scroll.maxValue else 0) }
    Row(modifier.horizontalScroll(scroll).selectableGroup(), verticalAlignment=Alignment.CenterVertically) {
        for ((index, title) in listOf("收藏","更新").withIndex()) {
            val selected = (index == 1) == updates
            Box(Modifier.heightIn(min=48.dp).selectable(selected, role=Role.Tab) { if (!selected) switch() }
                .padding(end=12.dp), contentAlignment=Alignment.CenterStart) {
                Text(prefs.tr(title), maxLines=1, style=MaterialTheme.typography.headlineSmall, fontFamily=FontFamily.Serif,
                    color=if (selected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
