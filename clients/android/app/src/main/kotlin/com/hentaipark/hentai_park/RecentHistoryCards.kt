package com.hentaipark.hentai_park

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import uniffi.park_ffi.HistoryPosition
import uniffi.park_ffi.LibraryWork
import uniffi.park_ffi.ProgressStore

@Composable
internal fun RecentHistoryCards(store:ProgressStore,prefs:ReaderPreferences,rows:List<LibraryWork>,
    positions:Map<Pair<String,String>,HistoryPosition>,sites:Map<String,JSONObject>,translated:Boolean,
    changed:()->Unit,openExisting:(String,String)->Unit,open:(LibraryWork,Boolean)->Unit) {
    var actions by remember { mutableStateOf<LibraryWork?>(null) }
    actions?.let { selected ->
        val work=rows.firstOrNull { it.source==selected.source && it.workId==selected.workId }
        val position=positions[selected.source to selected.workId]
        if(work==null || position==null) LaunchedEffect(selected) { actions=null }
        else RecentWorkActions(store,prefs,work,position,sites,
            changed={actions=null;changed()},dismiss={actions=null},details={actions=null;open(work,false)},
            openExisting={source,id->actions=null;openExisting(source,id)})
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val phone = LocalConfiguration.current.smallestScreenWidthDp < 600
        val width=((maxWidth-32.dp)/2).coerceIn(160.dp,238.dp)
        val titleStyle=MaterialTheme.typography.titleSmall.copy(fontFamily=FontFamily.Serif,fontWeight=FontWeight.SemiBold)
        val bodyStyle=MaterialTheme.typography.bodySmall
        val subtitleStyle=if(phone && LocalConfiguration.current.fontScale<=1f)
            bodyStyle.copy(letterSpacing=(bodyStyle.letterSpacing.value+.15f).sp) else bodyStyle
        fun subtitle(row: LibraryWork): String {
            val site=when(row.source) {
                "local" -> prefs.tr("本地导入")
                "tavern-session" -> prefs.tr("酒馆")
                else -> sites[row.source]?.optString("name")?.takeIf(String::isNotBlank) ?: row.source
            }
            val action=when {
                row.source=="tavern-session" -> "继续对话"
                row.media in setOf("video","voice") -> "继续播放"
                else -> "继续阅读"
            }
            return site+" · "+prefs.tr(action)
        }
        val height=if(phone) {
            val measure=rememberTextMeasurer()
            with(LocalDensity.current) {
                val bounds=Constraints(maxWidth=(width-72.dp).roundToPx())
                rows.fold(116.dp) { tallest,row ->
                    val title=measure.measure(row.title,style=titleStyle,maxLines=2,overflow=TextOverflow.Ellipsis,constraints=bounds)
                    val meta=measure.measure(subtitle(row),style=subtitleStyle,constraints=bounds)
                    val progress=positions.getValue(row.source to row.workId).pageCount>0
                    maxOf(tallest,(title.size.height+meta.size.height).toDp()+32.dp+if(progress) 7.dp else 0.dp)
                }
            }
        } else 116.dp
        LazyRow(contentPadding=PaddingValues(horizontal=16.dp),horizontalArrangement=Arrangement.spacedBy(if(phone) 12.dp else 8.dp)) {
            items(rows,key={it.source+":"+it.workId}) { row ->
                val p=positions.getValue(row.source to row.workId)
                Card(modifier=Modifier.width(width)) {
                    val gestures=Modifier.fillMaxWidth().combinedClickable(onLongClick={actions=row},
                        onClick={open(row,p.pageCount>0 || p.position!=null)})
                    Row(gestures.heightIn(min=height).padding(8.dp),verticalAlignment=Alignment.CenterVertically) {
                        LibraryCover(store,row,prefs,Modifier.size(width=48.dp,height=88.dp),subduedPlaceholder=phone)
                        Column(Modifier.padding(start=8.dp)) {
                            RemoteText(row.title,translated && row.source !in setOf("local","tavern-session"),prefs,
                                titleStyle,maxLines=2)
                            if(phone) Spacer(Modifier.height(4.dp))
                            Text(subtitle(row),style=subtitleStyle,
                                color=if(phone) MaterialTheme.colorScheme.onSurfaceVariant else LocalContentColor.current,
                                maxLines=1,overflow=TextOverflow.Ellipsis)
                            if(p.pageCount>0 && phone) LinearProgressIndicator(progress={ ((row.historyPage+1).toFloat()/p.pageCount).coerceIn(0f,1f) },
                                modifier=Modifier.fillMaxWidth().padding(top=8.dp).height(3.dp),
                                trackColor=MaterialTheme.colorScheme.surfaceContainerHighest,drawStopIndicator={})
                            else if(p.pageCount>0) LinearProgressIndicator(progress={ ((row.historyPage+1).toFloat()/p.pageCount).coerceIn(0f,1f) },
                                modifier=Modifier.fillMaxWidth().padding(top=8.dp).height(3.dp))
                            if(phone) Spacer(Modifier.height(if(p.pageCount>0) 4.dp else 8.dp))
                        }
                    }
                }
            }
        }
    }
}
