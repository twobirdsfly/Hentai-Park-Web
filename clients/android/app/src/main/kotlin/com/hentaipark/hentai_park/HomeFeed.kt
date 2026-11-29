package com.hentaipark.hentai_park

import android.content.Context
import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import uniffi.park_ffi.BrowseMethod

internal class HomeFeed(val arguments: String, val proxy: String) {
    val items = mutableStateListOf<JSONObject>()
    private val seen = mutableSetOf<String>()
    private val cursors = mutableSetOf<String>()
    private var page = 1
    private var offset = 0
    private var cursor: String? = null
    private var restartRequired = false
    var more by mutableStateOf(true)
        private set
    var loading by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var automaticPaused by mutableStateOf(false)
        private set

    suspend fun load(context: Context, source: String, retry: Boolean = false) {
        if (loading || (!retry && (error != null || automaticPaused || !more))) return
        if (retry && (restartRequired || !more)) {
            page = 1
            offset = 0
            cursor = null
            seen.clear()
            cursors.clear()
            items.clear()
            more = true
            restartRequired = false
        }
        loading = true
        error = null
        automaticPaused = false
        try {
            repeat(3) {
                val args = JSONArray(arguments)
                args.getJSONObject(1).put("page", page).put("offset", offset).put("cursor", cursor)
                val result = sourceCall(context, proxy) { service, request ->
                    val response = service.browse(source, BrowseMethod.FEED, args.toString(), request)
                    try { JSONObject(requireNotNull(response.content)) } finally { response.confirmation?.close() }
                }
                val raw = result.optJSONArray("sections").objects().flatMap { it.optJSONArray("items").objects() } +
                    result.optJSONArray("items").objects()
                val fresh = raw.filter { it.optString("id").let { id -> id.isNotBlank() && seen.add(id) } }
                items.addAll(fresh)
                more = result.optBoolean("hasNext")
                cursor = result.optString("cursor").takeUnless { result.isNull("cursor") }
                val next = cursor
                if (more && next != null && !cursors.add(next)) {
                    restartRequired = true
                    error = "分页链接无效"
                    return
                }
                offset += raw.size
                page++
                if (!more || fresh.isNotEmpty()) return
            }
            automaticPaused = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = sourceMessage(e)
        } finally {
            loading = false
        }
    }
}
