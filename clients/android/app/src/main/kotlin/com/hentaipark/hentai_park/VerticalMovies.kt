package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONObject
import uniffi.park_ffi.*

internal data class MovieClip(val work:String,val episode:String,val title:String,val item:JSONObject) {
    val identity get() = work to episode
}

private class ClipSlot {
    var player by mutableStateOf<ExoPlayer?>(null)
    var ready by mutableStateOf(false)
    var playing by mutableStateOf(false)
    var ended by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var retry:()->Unit = {}
    var writer:PositionWriter? = null
    var visited = false
    fun save() {
        val p=player ?: return
        if(visited && ready) writer?.save(p.currentPosition.coerceAtLeast(0)/1000,p.duration.takeIf { it>0 }?.div(1000))
    }
}

private suspend fun prepareClip(context:Context,source:String,clip:MovieClip,prefs:ReaderPreferences,slot:ClipSlot,preparing:Semaphore?,loop:Boolean) = coroutineScope {
    val request=Request()
    val cancel=launch(start=CoroutineStart.UNDISPATCHED){try{awaitCancellation()}finally{request.cancel()}}
    var route:PlaybackSession?=null
    val writer=PositionWriter(context,ChapterKey(source,clip.work,clip.episode),clip.title,prefs.incognito)
    var player:ExoPlayer?=null
    try {
        suspend fun open() {
            val resume=writer.resume()
            val address=withContext(Dispatchers.IO){
                AndroidSources.get(context,prefs.proxy).videoLines(source,clip.work,clip.episode,request).use { lines ->
                    val choices=lines.options()
                    require(choices.isNotEmpty())
                    route=lines.play(choices.indexOfFirst{it.preferred}.coerceAtLeast(0),request)
                    requireNotNull(route).localUrl()
                }
            }
            val p=ExoPlayer.Builder(context).build()
            player=p
            if(loop)p.repeatMode=Player.REPEAT_MODE_ONE
            slot.writer=writer
            p.addListener(object:Player.Listener {
                override fun onIsPlayingChanged(isPlaying:Boolean){slot.playing=isPlaying}
                override fun onPlaybackStateChanged(state:Int){
                    if(state==Player.STATE_READY)slot.ready=true
                    slot.ended=state==Player.STATE_ENDED
                    if(state==Player.STATE_ENDED)slot.save()
                }
                override fun onPlayerError(error:PlaybackException){slot.failed=true}
            })
            p.setMediaItem(MediaItem.fromUri(address),resume)
            p.prepare()
            slot.player=p
            snapshotFlow {slot.ready || slot.failed}.first { it }
        }
        if(preparing==null)open() else preparing.withPermit {open()}
        awaitCancellation()
    } catch(e:CancellationException){throw e}
    catch(_:Exception){slot.failed=true}
    finally {
        request.cancel()
        slot.save()
        slot.writer=null
        slot.player=null
        player?.release()
        writer.close()
        withContext(NonCancellable+Dispatchers.IO){cancel.cancelAndJoin();route?.revoke();route?.close();request.close()}
    }
}

@Composable
internal fun VerticalMovies(store:ProgressStore, source:String, clips:List<MovieClip>, initial:Int, drama:Boolean,
                           prefs:ReaderPreferences, more:()->Unit, back:()->Unit) {
    if(clips.isEmpty()) return
    val context=LocalContext.current.applicationContext
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    var foreground by remember {mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))}
    DisposableEffect(lifecycle){
        val observer=LifecycleEventObserver{_,_->foreground=lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)}
        lifecycle.addObserver(observer)
        onDispose {lifecycle.removeObserver(observer)}
    }
    val feed by rememberUpdatedState(clips)
    val pager=rememberPagerState(initialPage=initial.coerceIn(clips.indices)){feed.size}
    val current=clips[pager.settledPage.coerceIn(clips.indices)]
    val slots=remember { mutableStateMapOf<Pair<String,String>,ClipSlot>() }
    val recent=remember { mutableStateListOf<Pair<String,String>>() }
    val active=slots[current.identity]
    val keep=if(drama)2 else prefs.shortRetain
    val ahead=if(drama)1 else prefs.shortPreload
    val permits=remember(ahead,keep){Semaphore(if(drama)3 else 1+ahead+keep)}
    val preparing=remember { Semaphore(2) }
    val prior=recent.filter { it!=current.identity }.take(keep)
    var wantsPlay by rememberSaveable {mutableStateOf(true)}
    var clean by rememberSaveable {mutableStateOf(false)}
    var favorite by remember(current.identity){mutableStateOf(false)}
    var writeFailed by remember(current.identity){mutableStateOf(false)}
    val scope=rememberCoroutineScope()
    val fetchMore by rememberUpdatedState(more)
    LaunchedEffect(current.identity,clips.size){
        if(pager.settledPage>=clips.size-maxOf(3,ahead+1))fetchMore()
    }
    LaunchedEffect(current.identity){
        recent.remove(current.identity);recent.add(0,current.identity)
        while(recent.size>1+keep)recent.removeAt(recent.lastIndex)
        try{favorite=withContext(Dispatchers.IO){if(prefs.incognito)store.isFavorite(source,current.work)
            else store.saveWorkSummary(source,current.item.toString(),null)}}
        catch(e:CancellationException){throw e}catch(_:Exception){writeFailed=true}
    }
    // 只有连续稳定播放两秒才释放旧集。暂停、缓冲、退后台或重新选集都会取消倒计时。
    LaunchedEffect(current.identity,active?.playing,foreground,wantsPlay){
        if(drama && foreground && wantsPlay && active?.playing==true){
            delay(2000);recent.removeAll{it!=current.identity}
        }
    }
    LaunchedEffect(current.identity,active?.ended,foreground,wantsPlay) {
        if(drama && foreground && wantsPlay && active?.ended==true) {
            if(pager.settledPage<clips.lastIndex)pager.animateScrollToPage(pager.settledPage+1)
            else wantsPlay=false
        }
    }
    val desired=buildList {
        add(current)
        for(id in prior) clips.find{it.identity==id}?.let{add(it)}
        if((!drama || prior.isEmpty()) && active?.ready==true && foreground)
            addAll(clips.drop(pager.settledPage+1).take(ahead))
    }.distinctBy{it.identity}
    for(clip in desired) key(clip.identity){
        var attempt by remember {mutableIntStateOf(0)}
        val slot=remember(attempt){ClipSlot()}
        DisposableEffect(slot){slot.retry={attempt++};slots[clip.identity]=slot;onDispose{if(slots[clip.identity]===slot)slots.remove(clip.identity)}}
        // 许可从发起解析一直持有到播放器与媒体路由全部释放；取消中的实例也计入额度。
        LaunchedEffect(slot){permits.withPermit {
            prepareClip(context,source,clip,prefs,slot,preparing.takeUnless {clip.identity==current.identity},!drama)
        }}
        val selected=clip.identity==current.identity
        DisposableEffect(selected,slot.player,foreground,wantsPlay){
            val p=slot.player
            if(selected){slot.visited=true;p?.playWhenReady=foreground && wantsPlay}
            else p?.pause()
            onDispose {if(selected && slot.player===p){p?.pause();slot.save()}}
        }
        LaunchedEffect(selected,foreground,slot.playing){if(selected && foreground && slot.playing)while(true){delay(5000);slot.save()}}
    }
    Dialog(onDismissRequest=back,properties=DialogProperties(usePlatformDefaultWidth=false,decorFitsSystemWindows=false)){
        Box(Modifier.fillMaxSize().background(Color.Black)){
            VerticalPager(pager,Modifier.fillMaxSize()){index->
                val clip=feed[index]
                val player=slots[clip.identity]?.player
                Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){
                    if(player!=null)AndroidView(factory={PlayerView(it).apply {useController=false}},update={it.player=player},
                        onRelease={it.player=null},modifier=Modifier.fillMaxSize())
                    if(index==pager.settledPage && active?.ready!=true && active?.failed!=true)CircularProgressIndicator()
                    Box(Modifier.fillMaxSize().clickable { clean=!clean })
                }
            }
            if(active?.failed==true) Surface(modifier=Modifier.align(Alignment.Center)){
                Failure("媒体播放失败",prefs::tr){active.retry()}
            }
            if(!clean) {
                TextButton(onClick=back,modifier=Modifier.align(Alignment.TopStart).systemBarsPadding()){Text(prefs.tr("返回"),color=Color.White)}
                Column(Modifier.align(Alignment.BottomStart).systemBarsPadding().padding(12.dp).background(Color.Black.copy(alpha=.7f)).padding(8.dp)){
                    Text(current.title,color=Color.White)
                    Row{
                        TextButton(onClick={
                            if(!wantsPlay && active?.ended==true)active.player?.seekTo(0)
                            wantsPlay=!wantsPlay
                        }){Text(prefs.tr(if(wantsPlay)"暂停" else "播放"),color=Color.White)}
                        TextButton(onClick={scope.launch {
                            try{favorite=withContext(Dispatchers.IO){store.saveWorkSummary(source,current.item.toString(),!favorite)};writeFailed=false}
                            catch(e:CancellationException){throw e}catch(_:Exception){writeFailed=true}
                        }}){Text(prefs.tr(if(favorite)"取消应用内收藏" else "应用内收藏"),color=Color.White)}
                    }
                    if(writeFailed)Text(prefs.tr("保存失败，请重试"),color=Color.White)
                }
            }
        }
    }
}
