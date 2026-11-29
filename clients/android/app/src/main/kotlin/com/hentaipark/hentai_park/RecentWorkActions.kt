package com.hentaipark.hentai_park

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecentWorkActions(store: ProgressStore, prefs: ReaderPreferences, work: LibraryWork,
    position: HistoryPosition, sites: Map<String,JSONObject>, changed: () -> Unit, dismiss: () -> Unit,
    details: () -> Unit, openExisting: (String,String) -> Unit) {
    val source=work.source
    val id=work.workId
    val context=LocalContext.current
    val reader=rememberSiteReader(prefs)
    val scope=rememberCoroutineScope()
    var page by remember(source,id) { mutableStateOf("menu") }
    var item by remember(source,id) { mutableStateOf<JSONObject?>(null) }
    var authors by remember { mutableStateOf(emptyList<String>()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(source,id,reload) {
        try {
            val raw=withContext(Dispatchers.IO) { store.storedWork(source,id) }
            item=(raw?.let(::JSONObject) ?: JSONObject()).put("id",id).put("title",work.title)
            error=null
        } catch(e:CancellationException){throw e} catch(_:Exception){error="加载失败"}
    }
    fun perform(failure:String="保存失败，请重试", action:suspend ()->Unit) {
        if(busy)return
        busy=true
        scope.launch {
            try {error=null;action()}
            catch(e:CancellationException){throw e}
            catch(_:Exception){error=failure}
            finally {busy=false}
        }
    }
    fun notifyUser(message:String) {
        android.widget.Toast.makeText(context,prefs.tr(message),android.widget.Toast.LENGTH_SHORT).show()
    }
    val summary=item
    if(page=="interaction") { SiteInteractionDialog(source,id,prefs,dismiss);return }
    if(page=="categories" && summary!=null) {
        FavoriteCategories(store,prefs,source,id,dismiss) { ids->
            withContext(Dispatchers.IO){store.favoriteWithCategories(source,summary.toString(),ids)}
            changed()
        }
        return
    }
    ModalBottomSheet(onDismissRequest={if(!busy)dismiss()},
        sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()) {
            ListItem(headlineContent={RemoteText(work.title,prefs.autoTranslate && source !in setOf("local","tavern-session"),
                prefs,MaterialTheme.typography.titleMedium,maxLines=2)},
                supportingContent={Text(summary?.optString("subtitle")?.ifBlank { id } ?: id)})
            HorizontalDivider()
            if(page=="authors") {
                Text(prefs.tr("屏蔽作者"),Modifier.padding(16.dp),style=MaterialTheme.typography.titleMedium)
                for(author in authors) WorkMenuRow(author,!busy) {
                    perform {prefs.blockWorkOrAuthor(source,id,"blockedAuthors",author);notifyUser("已屏蔽作者");changed()}
                }
            } else if(summary!=null) {
                if(sites[source]?.optBoolean("interaction")==true)
                    WorkMenuRow(prefs.tr("原站互动"),!busy) { page="interaction" }
                WorkMenuRow(prefs.tr("屏蔽作品"),!busy) {
                    perform {prefs.blockWorkOrAuthor(source,id,"blockedWorks",work.title);notifyUser("已屏蔽作品");changed()}
                }
                WorkMenuRow(prefs.tr("屏蔽作者"),!busy) {
                    perform("作者信息获取失败，请重试") {
                        authors=summary.filterAuthors()
                        val post=summary.optString("presentation")!="work" && summary.optJSONArray("media")!=null
                        if(authors.isEmpty() && !post) {
                            val args=JSONArray().put(id).put(summary).toString()
                            val raw=reader.read(context,prefs.proxy){ service,request->
                                service.browse(source,BrowseMethod.DETAIL,args,request)
                            }
                            val result=JSONObject(raw)
                            require(result.optString("id",id)==id)
                            authors=result.filterAuthors()
                        }
                        if(authors.isEmpty()) {notifyUser("本站未提供作者信息");dismiss()} else page="authors"
                    }
                }
                WorkFavoriteAction(store,prefs,source,id,summary,work.favorite,sites.values.toList(),{changed()},
                    {target->openExisting(target.getString("source"),target.getString("id"))},dismiss) { enabled,toggle->
                    WorkMenuRow(prefs.tr(if(work.favorite)"取消应用内收藏" else "应用内收藏"),enabled && !busy,toggle)
                }
                if(work.favorite) WorkMenuRow(prefs.tr("设置分类"),!busy) { page="categories" }
                WorkMenuRow(prefs.tr("打开详情"),!busy,details)
                WorkMenuRow(prefs.tr("删除阅读记录"),!busy) {
                    perform {withContext(Dispatchers.IO){store.removeHistoryPositions(listOf(position))};changed()}
                }
            } else if(error==null) LinearProgressIndicator(Modifier.fillMaxWidth())
            error?.let { if(summary==null) Failure(it,prefs::tr){reload++}
                else Text(prefs.tr(it),Modifier.padding(16.dp),color=MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun WorkMenuRow(label:String, enabled:Boolean, action:()->Unit) {
    ListItem(headlineContent={Text(label)},modifier=Modifier.fillMaxWidth().clickable(enabled=enabled,onClick=action))
}
