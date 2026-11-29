package com.hentaipark.hentai_park

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.size
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.park_ffi.LibraryWork
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.SourceImages
import uniffi.park_ffi.ChapterKey
import uniffi.park_ffi.Request

@Composable
internal fun LibraryCover(store: ProgressStore, row: LibraryWork, prefs: ReaderPreferences, modifier: Modifier, description: String? = null,
                          subduedPlaceholder: Boolean = false) {
    val context = LocalContext.current
    var images by remember(row.source, row.workId) { mutableStateOf<SourceImages?>(null) }
    var url by remember(row.source, row.workId) { mutableStateOf("") }
    var blurred by remember(row.source, row.workId) { mutableStateOf(false) }
    var localCover by remember(row.source,row.workId,row.downloaded) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(store, row.source, row.workId, row.downloaded, prefs.proxy, prefs.dataSaver) {
        if (prefs.dataSaver && row.source!="local") return@LaunchedEffect
        var owned: SourceImages? = null
        try {
            val work = withContext(Dispatchers.IO) { store.storedWork(row.source, row.workId)?.let(::JSONObject) }
            val cover = work?.optString("cover").orEmpty()
            blurred = work?.optBoolean("coverBlurred") == true
            if (row.source=="local" && row.downloaded && cover.startsWith("file:") && row.media=="comic") {
                val chapter=row.chapters.firstOrNull() ?: return@LaunchedEffect
                localCover=withContext(Dispatchers.IO) {
                    store.chapterImages(ChapterKey(row.source,row.workId,chapter.id),context.cacheDir.path).use { pages ->
                        Request().use { request -> pages.image(0,false,false,request).use { asset -> readBitmap(asset.path(),400_000L) } }
                    }
                }
                return@LaunchedEffect
            }
            if (prefs.dataSaver || !cover.startsWith("https://")) return@LaunchedEffect
            receiveHandle(context, prefs.proxy, { service, request -> service.sourceImages(row.source, store, request) }) {
                owned = it
                url = cover
                images = it
            }
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // 未安装或已停用的源仍保留书库条目与详情入口。
        } finally {
            if (images === owned) images = null
            owned?.close()
        }
    }
    Box(modifier.clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center) {
        val local=localCover
        if (local!=null) CoverPicture(local,description ?: row.title,when { prefs.blurCovers->14.dp; blurred->6.dp; else->0.dp })
        else if (images != null) OnlinePicture(images, url, description ?: row.title, prefs, cover = true, sourceBlurred = blurred,
            modifier = Modifier.fillMaxSize())
        else CoverPlaceholder(row.media, description, Modifier.fillMaxSize(), subduedPlaceholder)
    }
}

@Composable
internal fun CoverPlaceholder(kind: String, description: String?, modifier: Modifier, subdued: Boolean = false) {
    val icon = when (kind) {
        "novel", "comic", "manga" -> R.drawable.settings_read
        "video", "live" -> R.drawable.settings_video
        "game" -> R.drawable.game_cover
        else -> R.drawable.nav_discovery
    }
    Box(modifier.clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.surfaceContainerHigh),
        contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), description, Modifier.size(28.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (subdued) .4f else 1f))
    }
}

@Composable
internal fun SiteMark(key: String, site: JSONObject?, prefs: ReaderPreferences, size: Dp) {
    val name = if(key=="local") prefs.tr("本地") else site?.optString("name",key) ?: key
    val color = remember(site) { site?.optString("color")?.takeIf { it.matches(Regex("#[0-9a-fA-F]{6}")) }
        ?.let { Color(android.graphics.Color.parseColor(it)) } } ?: MaterialTheme.colorScheme.outline
    val clean = name.filter { it.isLetterOrDigit() }
    val caps = clean.filter { it in 'A'..'Z' }
    val mark = when {
        clean.firstOrNull()?.let { it in '\u4e00'..'\u9fff' } == true -> clean.take(1)
        caps.length>=2 -> caps.take(2)
        else -> clean.take(2).uppercase().ifEmpty { "?" }
    }
    Box(Modifier.size(size).semantics { contentDescription=name }.background(color,RoundedCornerShape(size*.28f)),
        contentAlignment=Alignment.Center) {
        val ink = if(color.luminance()>.4f) Color.Black else Color.White
        if(key=="local") Icon(painterResource(R.drawable.settings_read),null,Modifier.size(size*.65f),tint=ink)
        else Text(mark,style=MaterialTheme.typography.labelSmall.copy(fontSize=(size.value*.48f).sp,lineHeight=(size.value*.55f).sp),
            maxLines=1,color=ink,fontWeight=FontWeight.SemiBold)
    }
}
