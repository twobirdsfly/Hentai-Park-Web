package com.hentaipark.hentai_park

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import java.util.concurrent.CompletableFuture
import uniffi.park_ffi.ProgressStore
import uniffi.park_ffi.RecoveryBrowser

internal fun openLibrary(context: Context): ProgressStore {
    check(Looper.myLooper() != Looper.getMainLooper())
    return ProgressStore.openLibraryWithBrowser(context.filesDir.absolutePath, AndroidRecoveryBrowser)
}

internal object AndroidRecoveryBrowser : RecoveryBrowser {
    override fun setCookie(source: String, url: String, header: String): Boolean {
        val acknowledged = CompletableFuture<Boolean>()
        val handler = Handler(Looper.getMainLooper())
        if (!handler.post {
            try {
                CookieManager.getInstance().setCookie(url, header) { acknowledged.complete(it) }
            } catch (_: RuntimeException) {
                acknowledged.complete(false)
            }
        }) return false
        return acknowledged.join()
    }

    override fun flush(): Boolean = try {
        CookieManager.getInstance().flush()
        true
    } catch (_: RuntimeException) {
        false
    }
}
