package com.hentaipark.hentai_park

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import java.io.File
import java.security.KeyStore
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONTokener
import org.json.JSONObject
import androidx.webkit.WebViewCompat
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.*
import uniffi.park_ffi.*

internal object AndroidSources {
    private var service: SourceService? = null
    private var browser: AndroidSourceBrowser? = null
    private var activeProxy: String? = null

    @Synchronized
    fun get(context: Context, proxy: String): SourceService {
        if (activeProxy == proxy) service?.let { return it }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        trust.init(null as KeyStore?)
        val certs = trust.trustManagers.filterIsInstance<X509TrustManager>()
            .flatMap { manager -> manager.acceptedIssuers.map { it.encoded } }
        val script = context.assets.open("park_polyfills.js").bufferedReader().use { it.readText() }
        val nextBrowser = AndroidSourceBrowser(context.applicationContext)
        val replacement = SourceService.newWithBrowser(
            context.filesDir.path, context.cacheDir.path, script, proxy, certs, nextBrowser
        )
        try {
            val index = context.assets.open("sources/index.json").bufferedReader().use { it.readText() }
            Request().use { request ->
                replacement.loadBundledPlugins(index, object : BundledScripts {
                    override fun asset(name: String): ByteArray? =
                        try { context.assets.open("sources/$name").use { it.readBytes() } }
                        catch (_: java.io.IOException) { null }
                }, request)
            }
        } catch (error: Exception) { replacement.close(); throw error }
        service?.close()
        browser?.close()
        service = replacement
        browser = nextBrowser
        activeProxy = proxy
        return replacement
    }
}

/** Android 浏览器模式的共享请求执行器，Cookie 保存在每个源独立的 WebView Profile。 */
private class AndroidSourceBrowser(private val context: Context) : SourceBrowser {
    private val handler = Handler(Looper.getMainLooper())
    private val entries = ConcurrentHashMap<String, Entry>()
    private data class Entry(val view: WebView, val profile: String, var origin: String? = null)
    private data class PageTask(val domains: org.json.JSONArray, val run: () -> Unit)

    override fun request(source: String, payload: String): String {
        val result = CompletableFuture<String>()
        if (!handler.post { execute(source, payload, result) }) return "{\"error\":\"NETWORK\"}"
        return try { result.get(35, TimeUnit.SECONDS) }
        catch (_: Exception) { "{\"error\":\"TIMEOUT\"}" }
    }

    private fun execute(source: String, payload: String, result: CompletableFuture<String>) {
        try {
            val input = JSONObject(payload)
            val origin = input.getString("origin")
            val entry = entries[source] ?: create().also { entries[source] = it }
            val run = { fetch(entry, input, result) }
            val host = Uri.parse(origin).host
            if (host.isNullOrBlank() || !allowedHost(host, input.optJSONArray("domains"))) {
                result.complete("{\"error\":\"BLOCKED\"}")
                return
            }
            val domains = input.optJSONArray("domains") ?: org.json.JSONArray()
            if (entry.origin != origin || Uri.parse(entry.view.url.orEmpty()).host != host) {
                entry.origin = origin
                entry.view.loadUrl(origin)
                entry.view.tag = PageTask(domains, run)
            } else run()
        } catch (_: Exception) { result.complete("{\"error\":\"CONFIG\"}") }
    }

    private fun create(): Entry {
        val view = WebView(context)
        val profile = PlayerProfiles.open(view)
        view.visibility = View.INVISIBLE
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowContentAccess = false
            allowFileAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                (view.tag as? PageTask)?.let { task ->
                    if (allowedHost(Uri.parse(url).host.orEmpty(), task.domains)) {
                        view.tag = null
                        task.run()
                    } else {
                        view.stopLoading()
                        view.tag = null
                    }
                }
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host.orEmpty()
                return request.url.scheme != "https" || request.url.port.let { it != -1 && it != 443 } ||
                    !allowedHost(host, (view.tag as? PageTask)?.domains)
            }
        }
        return Entry(view, profile)
    }

    private fun allowedHost(host: String, domains: org.json.JSONArray?): Boolean {
        if (host.isBlank() || domains == null) return false
        return (0 until domains.length()).any {
            val domain = domains.optString(it).trim('.').lowercase()
            host.equals(domain, true) || host.endsWith(".$domain", true)
        }
    }

    private fun fetch(entry: Entry, input: JSONObject, result: CompletableFuture<String>) {
        val script = """
            (() => {
              const p = JSON.parse(${JSONObject.quote(input.toString())});
              const init = {method:p.method, headers:p.headers || {}, credentials:'include', redirect:'follow'};
              if (p.body !== null && p.body !== undefined) init.body = p.body;
              return fetch(p.url, init).then(async r => {
                const bytes = new Uint8Array(await r.arrayBuffer());
                if (bytes.length > 16777216) throw new Error('LIMIT');
                let raw = '';
                for (let i = 0; i < bytes.length; i += 32768) raw += String.fromCharCode(...bytes.subarray(i, i + 32768));
                return JSON.stringify({status:r.status,url:r.url,headers:Object.fromEntries(r.headers.entries()),bodyBase64:btoa(raw)});
              }).catch(() => JSON.stringify({error:'NETWORK'}));
            })()
        """.trimIndent()
        try {
            entry.view.evaluateJavascript(script) { raw ->
                try {
                    result.complete(JSONTokener(raw).nextValue() as? String ?: "{\"error\":\"NETWORK\"}")
                } catch (_: Exception) { result.complete("{\"error\":\"NETWORK\"}") }
            }
        } catch (_: Exception) { result.complete("{\"error\":\"NETWORK\"}") }
    }

    fun close() {
        handler.post {
            entries.values.forEach { entry ->
                entry.view.stopLoading()
                entry.view.destroy()
                PlayerProfiles.release(entry.profile, context)
            }
            entries.clear()
        }
    }
}

// 离页后的最后一个写入与下一次读取在同一队列中执行。
private val positionDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
internal class PositionWriter(val context: Context, val key: ChapterKey, val title: String, val privateMode: Boolean, val offlineBundle: ChapterKey? = null) {
    private val scope = CoroutineScope(positionDispatcher + SupervisorJob())
    private var store: ProgressStore? = null
    private var saved: Pair<Long, Long?>? = null
    private var stamp = 0L
    suspend fun resume(): Long = withContext(positionDispatcher) {
        val db = store ?: openLibrary(context)
        store = db
        val row = db.read(key)
        stamp = row?.positionUpdatedMs ?: 0
        saved = row?.let { it.positionSeconds to it.durationSeconds.takeIf { seconds -> seconds > 0 } }
        (row?.positionSeconds ?: 0L) * 1000L
    }
    fun save(seconds: Long, duration: Long?): Deferred<Boolean> = scope.async {
        if (privateMode || saved == (seconds to duration)) return@async true
        val db = store ?: return@async false
        val next = maxOf(System.currentTimeMillis(), stamp + 1)
        try {
            val position = MediaPosition(key, title, seconds, duration, next)
            Request().use { request ->
                try {
                    db.savePosition(position, request)
                } catch (missing: StorageException.MissingWork) {
                    val parent = offlineBundle ?: throw missing
                    db.saveBundlePosition(parent, position, request)
                }
            }
            saved = seconds to duration
            stamp = next
            true
        } catch (_: StorageException) { false }
    }
    fun close() { scope.launch { store?.close(); store = null; scope.cancel() } }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
internal fun VideoReader(store: ProgressStore, work: LibraryWork, chapter: OfflineChapter, prefs: ReaderPreferences,
                         volume: Float, changeVolume: (Float) -> Unit, select: (String) -> Unit, back: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val key = remember { ChapterKey(work.source, work.workId, chapter.id) }
    val writer = remember { PositionWriter(context, key, chapter.title, prefs.incognito) }
    val player = remember { ExoPlayer.Builder(context).build().apply { setSeekParameters(SeekParameters.EXACT) } }
    var resume by remember { mutableLongStateOf(0L) }
    var wantedPlay by remember { mutableStateOf(true) }
    var ready by remember { mutableStateOf(false) }
    var lines by remember { mutableStateOf<VideoLines?>(null) }
    var web by remember { mutableStateOf<WebPlayback?>(null) }
    var options by remember { mutableStateOf(emptyList<VideoLine>()) }
    var local by remember { mutableStateOf<BundleFile?>(null) }
    var line by remember { mutableIntStateOf(-1) }
    var attempt by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var saveError by remember { mutableStateOf(false) }
    var menu by rememberSaveable { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<Long?>(null) }
    fun save(): Deferred<Boolean>? {
        if (!ready || prefs.incognito) return null
        val end = player.duration.takeIf { it > 0 }?.div(1000)
        val result = writer.save(player.currentPosition.coerceAtLeast(0) / 1000, end)
        scope.launch { saveError = !result.await() }
        return result
    }
    fun leave(action: () -> Unit) {
        player.pause()
        val pending = save()
        scope.launch { if (pending?.await() != false) action() }
    }
    androidx.activity.compose.BackHandler { leave(back) }
    DisposableEffect(player, lifecycle) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) ready = true
                if (state == Player.STATE_ENDED) save()
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) { if (!isPlaying) save() }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) save()
            }
            override fun onPlayerError(failure: PlaybackException) { error = "媒体播放失败" }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) { player.pause(); save() }
        }
        player.addListener(listener)
        lifecycle.addObserver(observer)
        onDispose {
            save()
            player.removeListener(listener)
            lifecycle.removeObserver(observer)
            player.release()
            writer.close()
        }
    }
    LaunchedEffect(player) {
        while (true) { delay(5000); if (player.isPlaying) save() }
    }
    SideEffect { player.volume = volume }
    LaunchedEffect(attempt) {
        val request = Request()
        val cancellation = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { request.cancel() }
        }
        var acquired: VideoLines? = null
        try {
            error = null
            if (attempt == 0 || !ready) resume = writer.resume()
            if (work.downloaded) {
                local = withContext(Dispatchers.IO) { store.videoFile(key) }
            } else {
                withContext(Dispatchers.IO) {
                    acquired = AndroidSources.get(context, prefs.proxy).videoLines(work.source, work.workId, chapter.id, request)
                }
                val available = acquired!!.options()
                web = acquired!!.webPlayback()
                options = available
                lines = acquired
                line = if (available.isEmpty()) -1 else available.indexOfFirst { it.preferred }.coerceAtLeast(0)
            }
            awaitCancellation()
        } catch (cancel: CancellationException) { throw cancel }
        catch (failure: StorageException) { error = storageMessage(failure) }
        catch (_: SourceFailure.LoginRequired) { error = "这个站点需要登录后才能浏览" }
        catch (_: Exception) { error = "媒体播放失败" }
        finally {
            request.cancel()
            withContext(NonCancellable) { cancellation.cancelAndJoin() }
            lines = null
            web = null
            local = null
            acquired?.close()
            request.close()
        }
    }
    LaunchedEffect(lines, line, local) {
        val file = local
        val available = lines
        if (file == null && (available == null || line < 0)) return@LaunchedEffect
        val request = Request()
        val cancellation = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { request.cancel() }
        }
        var route: PlaybackSession? = null
        try {
            if(file!=null) {
                player.setMediaSource(offlineMediaSource(context,file),resume)
            } else {
                val uri=withContext(Dispatchers.IO) {
                    route = available!!.play(line, request)
                    Uri.parse(route.localUrl())
                }
                player.setMediaItem(MediaItem.fromUri(uri), resume)
            }
            player.prepare()
            player.playWhenReady = wantedPlay && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            awaitCancellation()
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { error = "媒体播放失败" }
        finally {
            request.cancel()
            withContext(NonCancellable) { cancellation.cancelAndJoin() }
            route?.revoke()
            route?.close()
            request.close()
        }
    }
    Column(Modifier.fillMaxSize().systemBarsPadding()) {
        Row {
            TextButton(onClick = { leave(back) }) { Text(prefs.tr("返回")) }
            Text(chapter.title, Modifier.padding(12.dp), maxLines = 1)
        }
        val webTarget = web
        if (error == null && webTarget != null) {
            Box(Modifier.fillMaxWidth().weight(1f)) { WebVideo(webTarget) { error = it } }
        } else if (error == null) {
            Box(Modifier.fillMaxWidth().weight(1f)) {
                AndroidView(factory = { VideoStage(it, player, changeVolume) { ms -> preview = ms } },
                    onRelease = { it.detach() }, modifier = Modifier.fillMaxSize())
                preview?.let { ms ->
                    val seconds = ms / 1000
                    Text("%d:%02d".format(seconds / 60, seconds % 60),
                        Modifier.align(androidx.compose.ui.Alignment.Center), style = MaterialTheme.typography.titleLarge)
                }
            }
        } else {
            Box(Modifier.weight(1f)) {
                Failure(error!!, prefs::tr) {
                    if (ready) resume = player.currentPosition
                    ready = false
                    player.stop()
                    attempt++
                }
            }
        }
        if (saveError) TextButton(onClick = { save() }) { Text(prefs.tr("保存失败，请重试")) }
        Row {
            if (work.chapters.size > 1) Box {
                TextButton(onClick = { menu = "episodes" }) { Text(prefs.tr("选集")) }
                DropdownMenu(menu == "episodes", { menu = null }) {
                    work.chapters.forEach { row -> DropdownMenuItem(text = { Text(row.title) }, onClick = {
                        menu = null
                        if (row.id != chapter.id) leave { select(row.id) }
                    }) }
                }
            }
            if (options.size > 1) Box {
                TextButton(onClick = { menu = "quality" }) { Text(options.getOrNull(line)?.label ?: prefs.tr("清晰度")) }
                DropdownMenu(menu == "quality", { menu = null }) {
                    options.forEachIndexed { index, option -> DropdownMenuItem(text = { Text(option.label) }, onClick = {
                        menu = null
                        if (index != line) {
                            if (ready) resume = player.currentPosition
                            wantedPlay = player.playWhenReady
                            save()
                            ready = false
                            player.stop()
                            line = index
                        }
                    }) }
                }
            }
            if (webTarget == null) TextButton(onClick = { menu = if (menu == "volume") null else "volume" }) { Text(prefs.tr("音量")) }
        }
        if (menu == "volume") Slider(volume, changeVolume, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
    }
}
