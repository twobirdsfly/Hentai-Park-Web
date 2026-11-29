package com.hentaipark.hentai_park

import android.content.Context
import android.graphics.Bitmap
import android.webkit.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.park_ffi.*
import java.io.ByteArrayInputStream
import java.net.URI

internal class ManualSiteReader {
    internal enum class Decision { DISMISS, REVIEWED, READ_AGAIN }
    internal class Prompt(val page: ManualRead, val answer: CompletableDeferred<Decision>)
    private val queue = Mutex()
    var prompt by mutableStateOf<Prompt?>(null)
        private set

    suspend fun read(context: Context, proxy: String, load: (SourceService, Request) -> BrowseResult): String {
        var result: BrowseResult? = null
        try {
            sourceCall(context, proxy) { service, request -> result = load(service, request) }
            result?.content?.let { return it }
            val page = checkNotNull(result?.confirmation)
            val decision = queue.withLock {
                val ask = Prompt(page, CompletableDeferred())
                prompt = ask
                try { ask.answer.await() } finally { prompt = null }
            }
            if (decision != Decision.READ_AGAIN) throw ManualReadDismissed(decision == Decision.REVIEWED)
            return sourceCall(context, proxy) { _, request -> page.readAgain(request) }
        } finally {
            result?.confirmation?.close()
        }
    }
}

internal class ManualReadDismissed(val reviewed: Boolean) : Exception()

@Composable
internal fun rememberSiteReader(prefs: ReaderPreferences): ManualSiteReader {
    val reader = remember { ManualSiteReader() }
    reader.prompt?.let { ask ->
        key(ask) {
            var visiting by remember { mutableStateOf(false) }
            if (visiting) {
                val mayRead = remember { ask.page.canReadAgain() }
                ManualSitePage(ask.page.url(), prefs, if (mayRead) "重新读取原内容" else "完成",
                    cancel = { ask.answer.complete(ManualSiteReader.Decision.DISMISS) },
                    finish = { ask.answer.complete(if (mayRead) ManualSiteReader.Decision.READ_AGAIN else ManualSiteReader.Decision.REVIEWED) })
            } else AlertDialog(
                onDismissRequest = { ask.answer.complete(ManualSiteReader.Decision.DISMISS) },
                title = { Text(prefs.tr("去确认")) },
                text = { Text(URI(ask.page.url()).host) },
                confirmButton = { TextButton(onClick = { visiting = true }) { Text(prefs.tr("打开原站")) } },
                dismissButton = { TextButton(onClick = { ask.answer.complete(ManualSiteReader.Decision.DISMISS) }) { Text(prefs.tr("取消")) } },
            )
        }
    }
    return reader
}

@Composable
internal fun ManualSitePage(address: String, prefs: ReaderPreferences, action: String, cancel: () -> Unit, finish: () -> Unit) {
    val context = LocalContext.current
    val host = remember(address) { URI(address).host }
    val supported = remember { WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) }
    var failure by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var profile by remember { mutableStateOf<String?>(null) }
    fun allowed(raw: String): Boolean = try {
        val uri = URI(raw)
        uri.scheme.equals("https", true) && uri.host.equals(host, true) &&
            uri.rawUserInfo == null && uri.port in listOf(-1, 443)
    } catch (_: Exception) { false }

    Dialog(onDismissRequest = cancel, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                Text(host, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.titleMedium)
                if (!supported || failure) {
                    Text(prefs.tr(if (supported) "站点加载失败，请重试" else "当前设备无法隔离此站点的浏览器会话"),
                        Modifier.weight(1f).padding(16.dp))
                } else AndroidView(factory = {
                    WebView(it).apply {
                        try {
                            profile = PlayerProfiles.open(this, siteConfirmation = true)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            settings.setSupportMultipleWindows(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, false)
                            setDownloadListener { _, _, _, _, _ -> }
                            webChromeClient = object : WebChromeClient() {
                                override fun onPermissionRequest(request: PermissionRequest) = request.deny()
                            }
                            webViewClient = object : WebViewClient() {
                                // 主文档错误可能先于首次 onPageStarted 到达。只在新的主文档请求发出时清除该地址的结果。
                                private val failedDocuments = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
                                private fun document(url: String) = url.substringBefore('#')
                                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                                    !allowed(request.url.toString())
                                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                                    val url = request.url.toString()
                                    if (request.isForMainFrame) failedDocuments.remove(document(url))
                                    return if (allowed(url)) null
                                    else WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))
                                }
                                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                                    loaded = false
                                    if (!allowed(url)) { view.stopLoading(); failure = true }
                                }
                                override fun onPageFinished(view: WebView, url: String) {
                                    val current = document(url)
                                    loaded = allowed(url) && !failure && current == view.url?.let(::document) && current !in failedDocuments
                                }
                                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                                    if (request.isForMainFrame) failure = true
                                }
                                override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
                                    if (request.isForMainFrame) { failedDocuments.add(document(request.url.toString())); loaded = false }
                                }
                                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                                    failure = true
                                    return true
                                }
                            }
                            loadUrl(address)
                        } catch (_: RuntimeException) { failure = true }
                    }
                }, onRelease = { view ->
                    view.webViewClient = WebViewClient()
                    view.webChromeClient = null
                    view.stopLoading()
                    view.destroy()
                    profile?.let { PlayerProfiles.release(it, context.applicationContext) }
                }, modifier = Modifier.fillMaxWidth().weight(1f))
                Row(Modifier.fillMaxWidth().padding(8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = cancel) { Text(prefs.tr("取消")) }
                    Button(enabled = loaded && !failure, onClick = finish) { Text(prefs.tr(action)) }
                }
            }
        }
    }
}
