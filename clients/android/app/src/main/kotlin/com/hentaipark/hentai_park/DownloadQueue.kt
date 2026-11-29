package com.hentaipark.hentai_park

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import uniffi.park_ffi.LibraryWork

internal data class DownloadKey(val source: String, val work: String, val edition: String? = null, val channel: String? = null) {
    fun parts() = listOf(source, work, checkNotNull(edition), checkNotNull(channel))
}
internal data class QueuePlan(
    val keys: Set<DownloadKey>, val wifiOnly: Boolean, val proxy: String,
    val sites: UInt, val works: UInt, val pages: UInt, val title: String, val notice: String
)

private fun ConnectivityManager.allowed(wifiOnly: Boolean): Boolean {
    val network = getNetworkCapabilities(activeNetwork) ?: return false
    return network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        (!wifiOnly || network.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
}

private fun ConnectivityManager.connectivity(wifiOnly: Boolean) = callbackFlow {
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { trySend(allowed(wifiOnly)) }
        override fun onLost(network: Network) { trySend(allowed(wifiOnly)) }
    }
    registerDefaultNetworkCallback(callback)
    trySend(allowed(wifiOnly))
    awaitClose { unregisterNetworkCallback(callback) }
}.distinctUntilChanged()

@Composable
internal fun DownloadQueue(prefs: ReaderPreferences, catalog: List<LibraryWork>?, games: List<org.json.JSONObject>): Boolean {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val stage by lifecycle.currentStateFlow.collectAsState()
    val manager = remember(context) { context.getSystemService(ConnectivityManager::class.java) }
    val wifiOnly = prefs.downloadWifiOnly
    val online by remember(manager, wifiOnly) { manager.connectivity(wifiOnly) }.collectAsState(manager.allowed(wifiOnly))
    val keys = remember(catalog, games) {
        catalog?.filter { it.downloadStatus in listOf(0, 1) && it.pendingDeletion == null && !it.invalidDownload }
            ?.mapTo(mutableSetOf()) { DownloadKey(it.source, it.workId) }?.apply {
                addAll(games.filter { it.optString("status") in setOf("queued","running") }.map { it.gameKey() })
            }
    } ?: return online
    val plan = QueuePlan(keys, wifiOnly, prefs.proxy, prefs.downloadSites, prefs.downloadWorks, prefs.downloadPages,
        prefs.tr("下载、录制与翻译"), prefs.tr("任务进行中，切到后台后继续"))
    LaunchedEffect(plan, online, stage) {
        if (!DownloadService.update(context, plan, online && stage.isAtLeast(Lifecycle.State.STARTED))) {
            Toast.makeText(context, prefs.tr("无法启动后台下载，请返回应用后重试"), Toast.LENGTH_SHORT).show()
        }
    }
    return online
}

/** 页面提交队列快照，前台服务持有请求与数据库句柄，Activity 销毁后仍能完成已领取的章节。 */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = mutableMapOf<DownloadKey, Job>()
    private val finished = mutableSetOf<DownloadKey>()
    private var wake: PowerManager.WakeLock? = null
    private var monitor: Job? = null
    private var plan: QueuePlan? = null
    private lateinit var manager: ConnectivityManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val next = requested
        try {
            val title = next?.title ?: "HentaiPark"
            if (Build.VERSION.SDK_INT >= 26) getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel(CHANNEL, title, NotificationManager.IMPORTANCE_LOW))
            @Suppress("DEPRECATION")
            val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this)
            val open = PendingIntent.getActivity(this, ID, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val note = builder.setContentTitle(title).setContentText(next?.notice).setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true).setCategory(Notification.CATEGORY_PROGRESS)
                .setVisibility(Notification.VISIBILITY_PRIVATE).build()
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else startForeground(ID, note)
            if (next == null || next.keys.isEmpty()) { stopSelf(startId); return START_NOT_STICKY }
            manager = getSystemService(ConnectivityManager::class.java)
            if (wake == null) wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HentaiPark:downloads").apply { setReferenceCounted(false); acquire() }
            owner = this
            accept(next)
        } catch (_: RuntimeException) { stopSelf(startId) }
        return START_NOT_STICKY
    }

    private fun accept(next: QueuePlan) {
        val previous = plan
        plan = next
        finished.retainAll(next.keys)
        if (previous?.wifiOnly != next.wifiOnly) {
            monitor?.cancel()
            monitor = scope.launch { manager.connectivity(next.wifiOnly).collect { reconcile() } }
        }
        reconcile()
    }

    private fun reconcile() {
        val next = plan ?: return
        val wanted = if (manager.allowed(next.wifiOnly)) next.keys else emptySet()
        jobs.filterKeys { it !in wanted }.values.forEach { it.cancel() }
        for (key in wanted - finished - jobs.keys) {
            if (jobs.keys.count { it.source == key.source } >= next.works.toInt().coerceAtLeast(1) ||
                (jobs.keys.none { it.source == key.source } && jobs.keys.distinctBy { it.source }.size >= next.sites.toInt().coerceAtLeast(1))) continue
            val worker = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val grant = if (key.edition != null) GameQueueGrants.take(key) else null
                    grant.use {
                    withContext(Dispatchers.IO) {
                        openLibrary(this@DownloadService).use { store ->
                            if (key.edition != null) sourceCall(this@DownloadService, next.proxy) { service, request ->
                                service.runGameDownload(store, key.parts(), grant, request)
                            } else while (!sourceCall(this@DownloadService, next.proxy) { service, request ->
                                service.runDownload(store, key.source, key.work, next.sites, next.works, next.pages, request)
                            }) delay(700)
                        }
                    }
                    }
                    finished.add(key)
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { finished.add(key) }
            }
            jobs[key] = worker
            worker.invokeOnCompletion {
                scope.launch {
                    jobs.remove(key)
                    DownloadChanges.notifyQueued()
                    reconcile()
                }
            }
            worker.start()
        }
        if (jobs.isEmpty()) {
            owner = null
            stopSelf()
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) { scope.cancel(); stopSelf(startId) }
    override fun onDestroy() {
        if (owner === this) owner = null
        scope.cancel()
        wake?.let { if (it.isHeld) it.release() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "downloads"
        private const val ID = 3001
        private var owner: DownloadService? = null
        private var requested: QueuePlan? = null
        internal fun update(context: Context, plan: QueuePlan, mayStart: Boolean): Boolean {
            requested = plan
            owner?.let { it.accept(plan); return true }
            if (!mayStart || plan.keys.isEmpty()) return true
            return try {
                ContextCompat.startForegroundService(context, Intent(context, DownloadService::class.java))
                true
            } catch (_: RuntimeException) { false }
        }
    }
}
