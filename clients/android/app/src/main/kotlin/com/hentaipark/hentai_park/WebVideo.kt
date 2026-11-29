package com.hentaipark.hentai_park

import android.graphics.Bitmap
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.webkit.*
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.util.UUID
import uniffi.park_ffi.WebPlayback
import java.util.concurrent.atomic.AtomicBoolean

// 只在主线程操作配置。进程被结束遗留的临时配置在下一次打开时回收。
internal object PlayerProfiles {
    private const val prefix = "park_web_video_"
    private const val confirmationPrefix = "park_source_confirmation_"
    private fun temporary(name: String) = name.startsWith(prefix) || name.startsWith(confirmationPrefix)
    private val active = mutableSetOf<String>()
    fun cleanup(context: Context, scan: Boolean = false) {
        val prefs = context.getSharedPreferences("web_playback",Context.MODE_PRIVATE)
        if ((!scan && !prefs.getBoolean("pending",false)) || !WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return
        val profiles = ProfileStore.getInstance()
        val inactive = profiles.allProfileNames.filter { temporary(it) && it !in active }
        for (name in inactive) {
            // 部分 WebView 会延迟到进程退出才释放已载入的配置。
            try { profiles.deleteProfile(name) } catch (_: IllegalStateException) { continue }
        }
        if (profiles.allProfileNames.none(::temporary)) prefs.edit().remove("pending").apply()
    }
    fun open(view: WebView, siteConfirmation: Boolean = false): String {
        val context = view.context.applicationContext
        cleanup(context, scan = true)
        context.getSharedPreferences("web_playback",Context.MODE_PRIVATE).edit().putBoolean("pending",true).apply()
        val name = (if (siteConfirmation) confirmationPrefix else prefix) + UUID.randomUUID()
        WebViewCompat.setProfile(view, name)
        active.add(name)
        return name
    }
    fun release(name: String, context: Context) {
        active.remove(name)
        Handler(Looper.getMainLooper()).post { cleanup(context) }
    }
}

@Composable
internal fun WebVideo(target: WebPlayback, onFailure: (String) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val active = remember(target) { AtomicBoolean(true) }
    DisposableEffect(target) {
        onDispose { synchronized(active) { active.set(false); target.close() } }
    }
    fun navigation(url: String, frame: Boolean) = synchronized(active) {
        active.get() && target.allowsNavigation(url, frame)
    }
    val supported = remember { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }
    if (!supported) {
        LaunchedEffect(Unit) { onFailure("请更新 Android System WebView 后重试网页播放") }
        return
    }
    var browser by remember { mutableStateOf<WebView?>(null) }
    var profile by remember { mutableStateOf<String?>(null) }
    DisposableEffect(lifecycle, browser) {
        val view = browser
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    view?.evaluateJavascript("document.querySelectorAll('video,audio').forEach(m=>m.pause())", null)
                    view?.onPause()
                }
                Lifecycle.Event.ON_RESUME -> view?.onResume()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    AndroidView(factory = { context ->
        WebView(context).apply {
            val view = this
            try {
                profile = PlayerProfiles.open(view)
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    allowContentAccess = false
                    allowFileAccess = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    setSupportMultipleWindows(true)
                    javaScriptCanOpenWindowsAutomatically = false
                }
                CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
                setDownloadListener { _, _, _, _, _ -> }
                webChromeClient = object : WebChromeClient() {
                    override fun onPermissionRequest(request: PermissionRequest) = request.deny()
                    override fun onCreateWindow(view: WebView?, dialog: Boolean, gesture: Boolean, result: Message?) = false
                }
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                        !navigation(request.url.toString(), !request.isForMainFrame)
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                        val url = request.url.toString()
                        val allowed = when {
                            request.isForMainFrame -> navigation(url, false)
                            request.requestHeaders.any { (k,v) -> k.equals("Sec-Fetch-Dest", true) && v in setOf("frame","iframe","object","embed") } ->
                                navigation(url, true)
                            else -> synchronized(active) { active.get() && target.allowsResource(url) }
                        }
                        return if (allowed) null else WebResourceResponse("text/plain","UTF-8",403,"Blocked",emptyMap(),ByteArrayInputStream(byteArrayOf()))
                    }
                    override fun onPageStarted(view: WebView, url: String, icon: Bitmap?) {
                        if (active.get() && !navigation(url, false)) {
                            view.stopLoading()
                            onFailure("播放器跳转地址未获授权")
                        }
                    }
                    override fun onReceivedError(view: WebView, req: WebResourceRequest, error: WebResourceError) {
                        if (active.get() && req.isForMainFrame) onFailure("媒体播放失败")
                    }
                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        onFailure("媒体播放失败")
                        return true
                    }
                }
                browser = view
                loadUrl(target.url())
            } catch (_: RuntimeException) { onFailure("请更新 Android System WebView 后重试网页播放") }
        }
    }, onRelease = { view ->
        view.webViewClient = WebViewClient()
        view.webChromeClient = null
        view.stopLoading()
        view.onPause()
        view.removeAllViews()
        view.destroy()
        browser = null
        profile?.let { PlayerProfiles.release(it, view.context.applicationContext) }
    }, modifier = Modifier.fillMaxSize())
}
