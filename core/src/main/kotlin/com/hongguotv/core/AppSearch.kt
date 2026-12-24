// SPDX-License-Identifier: GPL-3.0-only
// Search response mapping adapted from fyworld/hongguoTV 2dd5d761 (GPL-3.0-only).
package com.hongguotv.core

import java.io.IOException
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

/** Anonymous catalog search when the website search endpoint returns HTTP 444. */
internal class AppSearch(http: OkHttpClient, private val session: PlaybackDeviceSession, private val clock: () -> Long) {
    private val client = http.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()
    private val api = AppApiTransport(client, clock)
    private data class Cursor(val offset: Int, val id: String, val passback: String, val more: Boolean, val time: Long)
    private val cursors = linkedMapOf<Triple<String, ContentType, Int>, Cursor>()

    fun clear(query: String, type: ContentType) = synchronized(cursors) {
        cursors.keys.removeAll { it.first == query && it.second == type }
    }

    fun first(query: String, type: ContentType): JSONObject {
        clear(query, type)
        return fetch(query, type, 1, null)
    }

    fun next(query: String, type: ContentType, page: Int): JSONObject? {
        val cursor = synchronized(cursors) { cursors[Triple(query, type, page)] } ?: return null
        if (clock() - cursor.time !in 0..300_000L) throw SearchSessionExpiredException()
        if (!cursor.more) return JSONObject().put("searchList", JSONArray()).put("hasMore", false)
        return fetch(query, type, page, cursor)
    }

    private fun fetch(query: String, type: ContentType, page: Int, cursor: Cursor?): JSONObject {
        if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("请求已取消")
        val profile = session.profile(client)
        val offset = cursor?.offset ?: 0
        val params = profile.values.toMutableMap().apply {
            put("query", query)
            put("count", "20")
            put("offset", offset.toString())
            put("tab_type", type.searchTab.toString())
            put("bookshelf_search_plan", "4")
            put("use_correct", "true")
            put("user_is_login", "0")
            cursor?.id?.takeIf { it.isNotBlank() }?.let { put("search_id", it) }
            cursor?.passback?.takeIf { it.isNotBlank() }?.let { put("passback", it) }
        }
        val request = api.sign("https://api5-normal-sinfonlinea.fqnovel.com/reading/bookapi/search/tab/v",
            params, null, VendorConstants.APP_UA, versionCode = "72232", versionName = "7.2.2.32")
        val headers = request.headers.toMutableMap()
        if (profile.cookie.isNotBlank()) headers["Cookie"] = profile.cookie
        val root = api.requestUrl(request.url, null, headers, callTimeoutMs = 10_000L)
        val tabs = root.optJSONArray("search_tabs") ?: root.optJSONObject("data")?.optJSONArray("search_tabs")
        val tab = tabs?.objects()?.firstOrNull { it.optInt("tab_type") == type.searchTab }
            ?: throw IOException("搜索结果缺少${type.label}栏目")
        val cells = tab.optJSONArray("data") ?: throw IOException("搜索列表格式异常")
        val rows = JSONArray()
        for (cell in cells.objects()) {
            appendVideos(rows, cell)
            val embedded = when (val raw = cell.opt("lynx_data")) {
                is JSONObject -> raw
                is String -> runCatching { JSONObject(raw) }.getOrNull()
                else -> null
            }
            embedded?.optJSONArray("cell_data")?.objects()?.forEach { appendVideos(rows, it) }
        }
        val next = tab.optInt("next_offset", offset + 20)
        val more = (tab.optBoolean("has_more") || tab.optInt("has_more") == 1) &&
            next > offset && rows.length() > 0
        synchronized(cursors) {
            if (cursors.size >= 128) cursors.remove(cursors.keys.first())
            cursors[Triple(query, type, page + 1)] =
                Cursor(next, tab.str("search_id"), tab.str("passback"), more, clock())
        }
        return JSONObject().put("searchList", rows).put("hasMore", more)
    }

    // A single cell can hold several seasons. Keep video metadata for theme filters.
    private fun appendVideos(rows: JSONArray, cell: JSONObject) {
        val videos = when (val raw = cell.opt("video_data")) {
            is JSONObject -> listOf(raw)
            is JSONArray -> raw.objects()
            else -> return
        }
        for (video in videos) {
            val title = video.str("series_name").ifEmpty { video.str("series_title") }
                .ifEmpty { video.str("title") }
                .ifEmpty { cell.optJSONObject("search_high_light")?.optJSONObject("title")?.str("text").orEmpty() }
                .ifEmpty { cell.str("cell_name") }
            video.put("series_title", Jsoup.parse(title).text())
            if (video.str("series_id").isEmpty()) {
                video.put("series_id", cell.str("book_id").ifEmpty { cell.str("search_result_id") })
            }
            if (video.str("cover").isEmpty()) video.put("cover", video.str("cover_url"))
            if (video.str("series_intro").isEmpty()) video.put("series_intro", video.str("video_desc"))
            rows.put(JSONObject().put("video_data", video))
        }
    }
}
