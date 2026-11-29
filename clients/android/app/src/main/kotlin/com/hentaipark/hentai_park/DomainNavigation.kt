package com.hentaipark.hentai_park

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import kotlinx.coroutines.launch
import uniffi.park_ffi.StorageException

internal val dimensionLabels = mapOf("all" to "全部", "twoD" to "二次元", "threeD" to "三次元")
internal val mediaLabels = mapOf("all" to "全部", "image" to "图片", "video" to "视频", "voice" to "音声", "other" to "其他")

@Composable
internal fun DomainScopes(prefs: ReaderPreferences, current: String, select: (String) -> Unit) {
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun apply(dimension: String, media: String) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                prefs.setHomeScope(dimension, media)
                if (current !in prefs.homeDomains) select("")
                failed = false
            } catch (_: StorageException) { failed = true }
            finally { saving = false }
        }
    }
    Column {
        val phone = LocalConfiguration.current.smallestScreenWidthDp < 600
        BoxWithConstraints(Modifier.fillMaxWidth().padding(start=16.dp,end=16.dp,top=if(phone) 8.dp else 0.dp,bottom=if(phone) 12.dp else 0.dp)) {
            val measurer=rememberTextMeasurer()
            val density=LocalDensity.current
            val styles=MaterialTheme.typography
            fun labelWidth(text:String, value:String) = with(density) {
                (measurer.measure(prefs.tr(text),styles.labelMedium).size.width +
                    measurer.measure(prefs.tr(value),styles.labelLarge.copy(fontWeight=FontWeight.SemiBold)).size.width).toDp() + 32.dp
            }
            val cell=(maxWidth-8.dp)/2-24.dp
            val stacked=phone && (labelWidth("内容范围",dimensionLabels.getValue(prefs.homeDimension))>cell ||
                labelWidth("媒体类型",mediaLabels.getValue(prefs.homeMedia))>cell)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ScopeChoice("内容范围", prefs.homeDimension, dimensionLabels, prefs, !saving, Modifier.weight(1f),phone,stacked) { apply(it, prefs.homeMedia) }
                ScopeChoice("媒体类型", prefs.homeMedia, mediaLabels, prefs, !saving, Modifier.weight(1f),phone,stacked) { apply(prefs.homeDimension, it) }
            }
        }
        if (failed) Text(prefs.tr("保存失败，请重试"), Modifier.padding(horizontal = 12.dp))
    }
}

@Composable
internal fun DomainLinks(prefs: ReaderPreferences, current: String, subscriptions: () -> Unit, select: (String) -> Unit) {
    val domains = if (current.isEmpty()) prefs.homeDomains else listOf("") + prefs.homeDomains
    val row = rememberLazyListState()
    LaunchedEffect(current, domains) {
        val index = if (current.isEmpty()) 0 else domains.indexOf(current) + 1
        if (row.layoutInfo.visibleItemsInfo.none { it.index == index }) row.scrollToItem(index)
    }
    val phone=LocalConfiguration.current.smallestScreenWidthDp < 600
    val topInset=if(phone) (4f*(LocalDensity.current.fontScale-1f).coerceIn(0f,1f)).dp else 0.dp
    LazyRow(state = row, modifier = Modifier.fillMaxWidth().padding(start=16.dp,end=16.dp,top=topInset,bottom=if(phone) 8.dp else 0.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        item(key = "subscriptions") {
            FilterChip(false, subscriptions, { Text(prefs.tr("订阅"),fontWeight=if(phone) FontWeight.Normal else null) }, modifier = Modifier.heightIn(min = 48.dp),shape=MaterialTheme.shapes.extraLarge)
        }
        items(domains, key = { it }) { id ->
            FilterChip(current == id, { select(id) }, { Text(prefs.tr(domainNames[id] ?: "全部")) },
                modifier = Modifier.heightIn(min = 48.dp),shape=MaterialTheme.shapes.extraLarge)
        }
    }
}

@Composable
private fun ScopeChoice(title: String, value: String, labels: Map<String,String>, prefs: ReaderPreferences,
                        enabled: Boolean, modifier: Modifier, phone: Boolean, stacked: Boolean, select: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        OutlinedButton(onClick = { open = true }, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min=48.dp),
            shape=MaterialTheme.shapes.small,contentPadding=PaddingValues(horizontal=if(phone) 12.dp else 8.dp,vertical=if(phone) 8.dp else 4.dp)) {
            if(phone) {
                val heading:@Composable ()->Unit={ Text(prefs.tr(title),style=MaterialTheme.typography.labelMedium,fontWeight=FontWeight.Normal,maxLines=1,overflow=TextOverflow.Ellipsis) }
                val choice:@Composable ()->Unit={
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {
                        Text(prefs.tr(labels.getValue(value)),Modifier.weight(1f,fill=false),
                            style=MaterialTheme.typography.labelLarge,fontWeight=FontWeight.SemiBold,maxLines=1,overflow=TextOverflow.Ellipsis)
                        Icon(painterResource(R.drawable.dropdown_arrow),null,Modifier.size(20.dp))
                    }
                }
                if(stacked) Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(4.dp)) { heading();choice() }
                else Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) { heading();choice() }
            } else {
            BoxWithConstraints(Modifier.weight(1f)) {
                if(maxWidth/LocalDensity.current.fontScale>=128.dp) Row(verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    Text(prefs.tr(title),style=MaterialTheme.typography.labelSmall)
                    Text(prefs.tr(labels.getValue(value)),style=MaterialTheme.typography.labelLarge)
                } else Column {
                    Text(prefs.tr(title),style=MaterialTheme.typography.labelSmall)
                    Text(prefs.tr(labels.getValue(value)),style=MaterialTheme.typography.labelLarge)
                }
            }
            Icon(painterResource(R.drawable.dropdown_arrow),null,Modifier.size(18.dp))
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            labels.forEach { (id, label) ->
                val selected = value == id
                DropdownMenuItem(text = { Text(prefs.tr(label)) },
                    modifier = if (selected) Modifier.background(MaterialTheme.colorScheme.secondaryContainer) else Modifier,
                    colors = MenuDefaults.itemColors(textColor = if (selected) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface),
                    onClick = { open = false; select(id) })
            }
        }
    }
}

