package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.LibraryWork

@Composable
internal fun FavoriteBadges(prefs: ReaderPreferences, stats: JSONObject?) {
    val count=stats?.optLong("unread") ?: 0
    val unread=count>0 && stats?.optBoolean("oneShot")!=true && prefs.favoriteOptions["badgeUnread"]==true
    val downloaded=stats?.optBoolean("downloaded")==true && prefs.favoriteOptions["badgeDownloaded"]==true
    if(!unread && !downloaded)return
    Row(Modifier.padding(4.dp),horizontalArrangement=Arrangement.spacedBy(4.dp)) {
        if(unread) {
            val description=prefs.tr("未读数")+" "+count
            Badge(modifier=Modifier.semantics { contentDescription=description }) { Text(count.toString()) }
        }
        if(downloaded)Badge {
            Icon(androidx.compose.ui.res.painterResource(R.drawable.nav_downloads),prefs.tr("已下载"),Modifier.size(14.dp))
        }
    }
}

internal fun ReaderPreferences.favoriteRows(rows: List<LibraryWork>, stats: JSONObject): List<LibraryWork> {
    fun details(row: LibraryWork) = stats.optJSONObject(row.source + ":" + row.workId)
    val kept = rows.filter { row ->
        (favoriteKind == "all" || favoriteKind == row.media) &&
            (favoriteSources.isEmpty() || row.source in favoriteSources) &&
            (favoriteOptions["libraryFilterDownloaded"] != true || details(row)?.optBoolean("downloaded") == true) &&
            (favoriteOptions["libraryFilterUnread"] != true || (details(row)?.optLong("unread") ?: 0L) > 0)
    }
    val order: Comparator<LibraryWork> = when (favoriteSort) {
        "title" -> compareBy { it.title.lowercase() }
        "read" -> compareBy { it.historyMs ?: 0L }
        else -> compareBy { details(it)?.optLong(favoriteSort) ?: 0L }
    }
    return kept.sortedWith((if (favoriteAscending) order else order.reversed())
        .thenBy { it.title.lowercase() }.thenBy { it.source }.thenBy { it.workId })
}

internal fun ReaderPreferences.lastReadLabel(millis: Long?): String {
    if (millis == null) return tr("未读")
    return tr("上次阅读 {value0}",mapOf("value0" to relativeTimeLabel(millis)))
}

internal fun ReaderPreferences.relativeTimeLabel(millis: Long): String {
    val minutes = ((System.currentTimeMillis()-millis)/60000).coerceAtLeast(0)
    return when {
        minutes == 0L -> tr("刚刚")
        minutes < 60 -> tr("{value0} 分钟前",mapOf("value0" to minutes.toString()))
        minutes < 1440 -> tr("{value0} 小时前",mapOf("value0" to (minutes/60).toString()))
        else -> tr("{value0} 天前",mapOf("value0" to (minutes/1440).toString()))
    }
}

@OptIn(ExperimentalMaterial3Api::class,ExperimentalLayoutApi::class)
@Composable
internal fun FavoriteOptions(prefs: ReaderPreferences, rows: List<LibraryWork>, dismiss: () -> Unit) {
    val scope=rememberCoroutineScope()
    val context=LocalContext.current
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var siteFailure by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var sites by remember { mutableStateOf(emptyMap<String,String>()) }
    LaunchedEffect(retry) {
        try {
            val data=JSONArray(sourceCall(context,prefs.proxy) { service,r->service.discoverySources(r) }).objects()
            sites=data.associate { it.getString("key") to it.optString("name").ifBlank { it.getString("key") } }
            siteFailure=false
        } catch (e:CancellationException){throw e}
        catch (_:Exception){siteFailure=true}
    }
    fun save(update:suspend ()->Unit) {
        if(busy)return
        busy=true
        scope.launch {
            try { update();failed=false }
            catch(e:CancellationException){throw e}
            catch(_:Exception){failed=true}
            finally{busy=false}
        }
    }
    ModalBottomSheet(onDismissRequest={if(!busy)dismiss()}, sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        TabRow(tab) {
            for ((i,label) in listOf("筛选","排序","徽标").withIndex()) Tab(tab==i,{tab=i},text={Text(prefs.tr(label))})
        }
        if(failed)Text(prefs.tr("保存失败，请重试"),Modifier.padding(horizontal=16.dp),color=MaterialTheme.colorScheme.error)
        key(tab) {
            LazyColumn(contentPadding=PaddingValues(16.dp)) {
                if(tab==0) item {
                    val kinds=mapOf("all" to "全部","comic" to "漫画","video" to "视频","voice" to "音声","novel" to "小说","game" to "游戏","article" to "文章")
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) { for((kind,label) in kinds)
                        FilterChip(prefs.favoriteKind==kind,{save{prefs.setFavoriteKindFilter(kind)}},{Text(prefs.tr(label))},enabled=!busy) }
                }
                if(tab!=1) {
                    val flags = if(tab==0) listOf("libraryFilterDownloaded" to "已下载","libraryFilterUnread" to "有未读")
                        else listOf("badgeUnread" to "未读数徽标","badgeDownloaded" to "已下载徽标","badgeSource" to "站点图标")
                    items(flags){(key,label)->
                        val checked=prefs.favoriteOptions[key]==true
                        ListItem(headlineContent={Text(prefs.tr(label))},trailingContent={Checkbox(checked,null,enabled=!busy)},
                            modifier=Modifier.toggleable(checked,enabled=!busy,role=Role.Checkbox){save{prefs.favoriteOption(key,it)}})
                    }
                }
                if(tab==0)item {
                    Text(prefs.tr("站点"),style=MaterialTheme.typography.titleMedium)
                    if(siteFailure)Failure("站点加载失败，请重试",prefs::tr){retry++}
                    val options=rows.associate { it.source to it.source } + sites + ("local" to prefs.tr("本地"))
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) { for ((key,label) in options) {
                        val chosen=key in prefs.favoriteSources
                        FilterChip(chosen,{save{prefs.setFavoriteSourceFilter(if(chosen)prefs.favoriteSources-key else prefs.favoriteSources+key)}},
                            {Text(label)},enabled=!busy)
                    } }
                }
                if(tab==1)items(listOf("added" to "最近添加","read" to "最近阅读","updated" to "最近发现更新","title" to "标题")){(key,label)->
                    TextButton(enabled=!busy,onClick={save{prefs.changeFavoriteSort(key)}}) {
                        Text(prefs.tr(label))
                        if(prefs.favoriteSort==key)Text(if(prefs.favoriteAscending)" ↑" else " ↓")
                    }
                }
            }
        }
    }
}
