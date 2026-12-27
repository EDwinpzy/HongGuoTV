// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

internal fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }
internal fun JSONObject.str(key: String) = if (isNull(key)) "" else optString(key, "").trim()
internal fun cleanUrl(s: String) = s.replace("\\/","/").replace("\\u002F","/",ignoreCase=true).replace("\\u0026","&").replace("&amp;","&")

/**
 * TV-playable cover for account-endpoint rows.
 *
 * The account endpoints (favorites / history / reservations) return signed HEIC cover
 * URLs from p*-reading-sign.fqnovelpic.com. HEIF decoding needs API 28+, so those
 * covers decode to null on Android 7/8 TVs and every synced card renders blank
 * (the feed hit the same wall once — 3c603d6 routed grids to the website for that).
 * The signature locks the full path including the extension (.heic → 200, anything
 * else → 403), so no URL trick can ask that CDN for a different format.
 *
 * The escape hatch: fqnovelpic and byteimg share the novel-pic/{hash} object store.
 * The SAME hash served unsigned from p3-novel.byteimg.com with the website's
 * `~tplv-shrink:640:0.image` template returns a JPEG (verified live: 200,
 * image/jpeg, FFD8; .webp works too). So rewrite the host+template, drop the
 * signature query — no extra request, no expiry (the signed URL's x-expires dies
 * in ~30 days; this URL never does). Unrelated hosts/formats pass through as-is.
 */
internal fun coverUrl(s: String): String {
    val url = cleanUrl(s)
    val marker = "fqnovelpic.com/novel-pic/"
    val at = url.indexOf(marker)
    if (at < 0) return url
    val hash = url.substring(at + marker.length).substringBefore("~")
    if (!hash.matches(Regex("[0-9a-f]{16,64}"))) return url
    return "https://p3-novel.byteimg.com/novel-pic/$hash~tplv-shrink:640:0.image"
}
data class Series(
    val id: String,
    val title: String,
    val cover: String = "",
    val description: String = "",
    val badge: String = "",
    val tags: String = "",
    val landscape: Boolean? = null,
    val contentType: ContentType? = null,
    /**
     * Season count proven by the official 相关作品 cell, or 0 when nothing proved it.
     * The card badge carries the same number as text, but a badge is one line that a
     * later fetch can replace; the feed's info panel needs the number itself.
     */
    val seasons: Int = 0,
) {
    fun toJson() = JSONObject().put("id",id).put("title",title).put("cover",cover)
        .put("description",description).put("badge",badge).put("tags",tags)
        .put("landscape",landscape ?: JSONObject.NULL).put("contentType",contentType?.storedValue)
        .put("seasons",seasons)

    companion object {
        fun fromJson(o: JSONObject) = Series(
            o.str("id"),o.str("title"),o.str("cover"),o.str("description"),o.str("badge"),o.str("tags"),
            if(o.has("landscape") && !o.isNull("landscape")) o.optBoolean("landscape") else null,
            ContentType.entries.firstOrNull { it.storedValue == o.str("contentType") },
            o.optInt("seasons", 0),
        )
    }
}
data class Detail(val series: Series, val episodes: List<String>, val contentType: ContentType = ContentType.SHORT)
data class RankPosition(val rank: Int?, val heat: String)
data class ComicRanking(val positions: Map<String,RankPosition>, val totalPages: Int, val updatedText: String)
data class CatalogPage(val items: List<Series>, val hasMore: Boolean, val ranking: ComicRanking? = null, val warning: String = "")
/**
 * One playback address. [codec]/[width]/[height] are the API metadata of the chosen
 * rendition (upstream Rendition fields, 2026-11-14 port) so the app layer can verify
 * them against the device's real decoder capabilities; [qualityValue] is the numeric
 * tier (0 = unknown/auto) for ladder-style comparisons. [bitrate]/[fps] expose the
 * server's source metadata so the TV can distinguish a high-bitrate 1080P rendition
 * from a heavily compressed one. Defaults keep the legacy constructors working.
 */
data class StreamInfo(val url: String, val key: ByteArray?, val quality: String,
                      val codec: String = "", val width: Int = 0, val height: Int = 0,
                      val qualityValue: Int = 0, val isFallback: Boolean = false,
                      val bitrate: Long = 0, val fps: Float = 0f,
                      /** The channel that served this tier; "" for synthetic/test tiers. */
                      val channel: String = "")

internal fun playbackQualityValue(width: Int, height: Int, definition: Int = 0): Int =
    when {
        width > 0 && (height == 0 || width < height) -> width
        height > 0 -> height
        definition > 0 -> definition
        else -> 0
    }

class SearchSessionExpiredException: IOException("搜索结果已过期，请从第 1 页重新搜索")

/**
 * The App API answered 200 with an empty body: the per-device empty-response
 * shield. Distinct from a transport/parse failure so [ContentRepository.detail]
 * can rotate the anonymous identity once before falling back to the website.
 */
private class DetailIdentityShieldedException : IOException("剧集详情响应为空")

/**
 * Content repository rebuilt on the working provider chain from HongguoTV-Phone-TV-NoAds:
 *  - catalog: App landpage API with the lightweight X-Khronos/X-Gorgon signature
 *    (transport in AppApiTransport)
 *  - detail:  App API multi_video_detail (primary) with the website /detail page
 *    as fallback; the last successful detail is also kept on disk by the app
 *  - stream:  channel scheduler over StreamSource implementations
 *    (mobile v5 preload, video_tab GET, App API, website fallbacks)
 *  - search / ranking / suggestions: website pages and JSON endpoints
 * The old drpys multi_video_model chain (x-argus/x-ladon/x-helios/x-medusa) is retired.
 */
class ContentRepository(
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15,TimeUnit.SECONDS)
        .readTimeout(30,TimeUnit.SECONDS)
        .callTimeout(45,TimeUnit.SECONDS)
        .build(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val playbackSession: PlaybackDeviceSession = PlaybackDeviceSession.shared,
) {
    private val site = "https://hongguoduanju.com"
    private val webUa = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.6 Mobile/15E148 Safari/604.1"
    /** Server-registered device identity: the 2026-10-27 crackdown rejects unregistered
     *  device_ids on the App API (playback + landpage feed) with HTTP 200 + empty body. */
    // ---------- shared HTTP helpers ----------

    private fun text(
        url: String,
        headers: Map<String,String> = emptyMap(),
        callTimeoutMs: Long? = null,
    ): String {
        // The site's CDN edges intermittently 404/5xx a page that serves fine seconds
        // later (verified 2026-10: all four rank boards 404 on one probe, 200 on the
        // next). Retry transient failures once or twice so the blip never surfaces.
        var lastError: IOException? = null
        for (attempt in 1..5) {
            try { return textOnce(url, headers, callTimeoutMs) }
            catch (e: IOException) {
                if (e is WebSearchUnavailable) throw e
                lastError = e
                val transient = e.message?.contains("HTTP 4") == true || e.message?.contains("HTTP 5") == true
                if (!transient || attempt == 5) throw e
                Thread.sleep(400L * attempt)
            }
        }
        throw lastError ?: IOException("内容请求失败")
    }

    private fun textOnce(url: String, headers: Map<String,String>, callTimeoutMs: Long? = null): String {
        val builder = Request.Builder().url(url)
        for ((k,v) in headers) builder.header(k,v)
        val call = http.newCall(builder.build())
        if (callTimeoutMs != null) call.timeout().timeout(callTimeoutMs, TimeUnit.MILLISECONDS)
        return RequestScope.execute(call) { response ->
            if (response.code == 444 && call.request().url.encodedPath == "/api/search/result") {
                throw WebSearchUnavailable()
            }
            if (!response.isSuccessful) throw IOException("内容请求失败（HTTP ${response.code}）")
            val body = response.body ?: throw IOException("内容响应为空")
            if (body.contentLength() > 16*1024*1024) throw IOException("内容响应过大")
            val input=body.byteStream(); val out=java.io.ByteArrayOutputStream(); val buffer=ByteArray(8192)
            while(out.size()<=16*1024*1024) { val n=input.read(buffer); if(n<0) break; out.write(buffer,0,n) }; val bytes=out.toByteArray()
            if(bytes.size > 16*1024*1024) throw IOException("内容响应过大")
            String(bytes,Charsets.UTF_8)
        }
    }

    private fun webText(url: String, referer: String = "$site/") = text(url, mapOf(
        "User-Agent" to webUa, "Referer" to referer, "Accept-Language" to "zh-CN,zh;q=0.9"))

    /** Same website read with one bounded attempt, for the detail/related chains. */
    private fun webTextBounded(url: String, referer: String = "$site/") = text(url, mapOf(
        "User-Agent" to webUa, "Referer" to referer, "Accept-Language" to "zh-CN,zh;q=0.9"),
        CONTENT_CALL_TIMEOUT_MS)

    // ---------- App API transport + playback channels (AppApiTransport / StreamSource) ----------

    /** Shared App API transport: device identity, query profile, X-Khronos/X-Gorgon signature. */
    private val appApi = AppApiTransport(http, clock)

    /** Full-episode website fallback for episodes whose App model only offers non-H264 tiers. */
    private val webFallback = WebFallbackStreamSource(http, webUa, site)

    /** Playback fallback chain: v5 App API -> legacy App API -> full-episode web -> 10s public MP4. */
    private val streams = StreamScheduler(
        StreamSource.default(appApi, http, webUa, site, webFallback, playbackSession)
    )

    private fun appRequest(path: String, payload: String?): JSONObject =
        appApi.request(path, payload, signed = true, identity = playbackSession.profile(http))

    // ---------- danmaku (comment API, full signature chain) ----------

    /** Danmaku list client (30s window pagination; dedup/merge handled by the caller). */
    private val danmakuClient = DanmakuRepository(http, appApi)

    /** One danmaku page, including its independent time and list cursors. */
    fun danmakuPage(
        videoId: String,
        seriesId: String,
        startOffsetMs: Long,
        durationMs: Long,
        cursor: String = "",
        emptyPageRetries: Int = 0,
    ): DanmakuPage = danmakuClient.page(videoId, seriesId, startOffsetMs, durationMs, cursor, emptyPageRetries)

    /** Whole-series reviews ("剧评") for the detail screen; read-only and cursor-paginated. */
    private val seriesReviewClient = SeriesReviewRepository(http, appApi)

    fun seriesReviews(seriesId: String, cursor: String = ""): SeriesReviewPage =
        seriesReviewClient.page(seriesId, cursor)

    // ---------- catalog (App landpage) ----------

    private val catalogCursors = linkedMapOf<String, Pair<Int,String>>() // genre key -> (offset, session)

    private fun card(item: JSONObject): Series {
        val o = if (item.optJSONObject("video_data") != null) item.optJSONObject("video_data")!! else item
        val count = o.optInt("episode_cnt", o.optJSONObject("series_episode_info")?.optInt("episode_cnt", 0) ?: 0)
        // The landpage feed rows carry category_schema (a JSON string of {category_id,name}
        // pairs) instead of tags/category_list; parse it so the card keeps its tag row.
        val tags = o.optJSONArray("tags") ?: o.optJSONArray("category_list")
            ?: runCatching { JSONArray(o.str("category_schema")) }.getOrDefault(JSONArray())
        return Series(
            o.str("series_id_str").ifEmpty { o.str("series_id") },
            o.str("series_title").ifEmpty { o.str("series_name").ifEmpty { o.str("title").ifEmpty { item.str("name") } } },
            coverUrl(o.str("series_cover").ifEmpty { o.str("cover") }),
            o.str("series_intro").ifEmpty { o.str("description") },
            o.str("episode_right_text").ifEmpty { if(count>0) "全 $count 集" else "" },
            (0 until minOf(tags.length(),5)).joinToString(" · ") { tags.optJSONObject(it)?.str("name") ?: tags.optString(it) },
            portraitFlag(o)?.let { !it },
        )
    }

    /**
     * Portrait flag of a series row: the feed marks it on the first video
     * (`video_list[].vertical`), falling back to the row itself. Null when the
     * server omits it, so a TV-only feed can keep "unknown" apart from "portrait".
     */
    private fun portraitFlag(row: JSONObject): Boolean? {
        row.optJSONArray("video_list")?.objects()?.forEach { video ->
            orientationValue(video.opt("vertical"))?.let { return it }
        }
        return orientationValue(row.opt("vertical"))
    }

    private fun orientationValue(value: Any?): Boolean? = when (value) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> when (value.trim().lowercase()) {
            "true", "1", "vertical", "portrait" -> true
            "false", "0", "horizontal", "landscape" -> false
            else -> null
        }
        else -> null
    }

    private fun valid(rows: List<Series>) = rows.filter { it.id.matches(Regex("[0-9]{1,30}")) && it.title.isNotBlank() }.distinctBy { it.id }

    fun home(page: Int = 1, type: ContentType = ContentType.SHORT): CatalogPage {
        require(page in 1..100)
        // The App feed carries one channel per content type (phone-version hongguoAppGenres):
        // short_play (real drama) and ai_series (AI drama). Each channel needs its own
        // req_scene as well, otherwise the server falls back to the real-drama feed and
        // the tabs would show the same content.
        // 2026-10: the feed's cover URLs switched to HEIC (p*-reading-sign.fqnovelpic.com,
        // signature-locked, no CDN format conversion) - HEIF decoding needs API 28+, so
        // covers went blank on Android 7/8 TVs. The website category pages serve the same
        // catalog with jpg/webp covers (byteimg CDN, no signature) and true pagination
        // (24/page), so the "全部" grid now reads the website for every content type.
        // The feed channels stay reserved for theme filtering (category_dim_theme) and
        // the home recommendation shelves.
        return ThemeCategory.parse(webText("$site/category/${categoryPath(type)}?page=$page"),page,
            Theme("all","全部"),type)
    }

    /** Interleave the public catalogs with every content type eligible. */
    fun recommendations(page: Int = 1): CatalogPage {
        require(page in 1..100)
        val catalogs = mutableListOf<Pair<ContentType, CatalogPage>>()
        var firstFailure: IOException? = null
        for (type in ContentType.entries) {
            try {
                catalogs += type to home(page, type)
            } catch (problem: IOException) {
                if (Thread.currentThread().isInterrupted || problem.message == "请求已取消") throw problem
                if (firstFailure == null) firstFailure = problem
            }
        }
        val size = catalogs.maxOfOrNull { it.second.items.size } ?: 0
        val items = buildList {
            for (index in 0 until size) {
                for ((type, catalog) in catalogs) {
                    catalog.items.getOrNull(index)?.let { add(it.copy(contentType = type)) }
                }
            }
        }
        if (items.isEmpty()) firstFailure?.let { throw it }
        return CatalogPage(items, catalogs.any { it.second.hasMore })
    }
    /** One landpage feed page.
     *  [themeIds] carries a numeric category_dim_theme filter (e.g. "37" for 穿越) —
     *  honoured on the short_play and comic_series channels. (The ai_series channel
     *  ignores the theme filter; the AI tab's 穿越 moved to its website category
     *  page on 2026-11-02, so no locally-filtered feed route remains.) */
    private fun feedPage(
        page: Int,
        genre: String,
        scene: String,
        themeIds: List<String>,
    ): CatalogPage {
        val cursorKey = "category:$genre:theme${themeIds.joinToString(",")}"
        val target = if (page == 1) 12 else 1
        // The App feed is cursor-based: the server returns next_offset + session_id and
        // may return ANY number of items per call (5, 14, 23… — it used to be a fixed 18).
        // Page 1 keeps fetching forward until a full shelf (12+) is collected, so the home
        // shelves and the short-drama grid always open with a proper page of content.
        // Follow-up rounds are fault-tolerant (2026-10-31): risk control can answer any
        // single round with HTTP 200 + empty body; a mid-loop failure keeps the rows
        // already collected instead of discarding the page.
        var cursor = synchronized(catalogCursors) { catalogCursors[cursorKey] }
        var offset = if (page == 1) 0 else cursor?.first ?: (page - 1) * 18
        var sessionId = if (page == 1) "" else cursor?.second ?: ""
        val all = mutableListOf<Series>()
        var hasMore = false
        var round = 0
        while (true) {
            val payload = JSONObject()
                .put("req_scene", scene).put("offset", offset)
                .put("limit", 18)
                .put("req_type", "only_content").put("need_selector_panel", false)
                .put("client_req_type", if (offset > 0) 2 else 3)
                .put("session_id", sessionId).put("filter_ids", "")
                .put("select_items", JSONObject()
                    .put("genre", JSONArray().put(genre)).put("sort", JSONArray().put("online_time"))
                    .put("gender", JSONArray()).put("category_dim_theme", JSONArray(themeIds))
                    .put("category_dim_role", JSONArray()).put("category_dim_epoch", JSONArray())
                    .put("online_time", JSONArray()).put("creation_status", JSONArray()))
            val data = try {
                appRequest("/reading/distribution/category/landpage/v/", payload.toString())
            } catch (e: IOException) {
                // A follow-up round hitting risk control (HTTP 200 + empty body) must not
                // discard the rows already collected: the page returns what it has and
                // reports no further pages. Only the FIRST round's failure propagates —
                // an empty first round means the channel itself is unavailable.
                if (round == 0) throw e
                hasMore = false; break
            }
            val rows = data.optJSONObject("data")?.optJSONArray("video_data")
                ?: if (round == 0) throw IOException("首页数据暂不可用") else { hasMore = false; break }
            all += valid(rows.objects().map(::card))
            hasMore = data.optJSONObject("data")?.optBoolean("has_more", false) ?: false
            offset = data.optJSONObject("data")?.optInt("next_offset", offset + 18) ?: offset + 18
            sessionId = data.optJSONObject("data")?.str("session_id") ?: sessionId
            synchronized(catalogCursors) { catalogCursors[cursorKey] = offset to sessionId }
            round++
            // Enough content, nothing more, or a safety cap on follow-up rounds.
            // Catalog grids: page 1 fills a 12-row shelf, later pages take one round.
            if (all.size >= target || !hasMore || round >= 3) break
        }
        return CatalogPage(all, hasMore && page < 100)
    }

    fun comicRanking(page: Int = 1): CatalogPage = ranking(RankBoard.COMIC,page)

    // ---------- theme sub-categories (website category pages) ----------

    /** Website category root path for a content type (real-drama / comic-drama / ai-drama). */
    private fun categoryPath(type: ContentType) = when(type) {
        ContentType.COMIC -> "comic-drama"
        ContentType.AI -> "ai-drama"
        else -> "real-drama"
    }

    private val themeCache=linkedMapOf<String, Pair<Long,List<Theme>>>()
    private val themeTtlMs=30*60*1000L

    /** Cached theme strip only; never touches the network (safe on the UI thread). */
    fun cachedThemes(type: ContentType): List<Theme>? {
        val key="themes:${type.storedValue}"
        val now=System.currentTimeMillis()
        synchronized(themeCache) {
            val cached=themeCache[key] ?: return null
            return cached.second.takeIf { now<cached.first }
        }
    }

    /** Built-in strip for first paint while [themes] refreshes in the background. */
    fun fallbackThemes(type: ContentType): List<Theme> = ThemeCategory.fallback(type)

    /** Theme list for a content type: read from the category root page (selectorList,
     *  follows site changes); falls back to the built-in list when the page fails.
     *  Search-backed themes the site omits (穿越) are appended either way. */
    fun themes(type: ContentType): List<Theme> {
        val key="themes:${type.storedValue}"
        val now=System.currentTimeMillis()
        synchronized(themeCache) {
            val cached=themeCache[key]
            if(cached!=null && now<cached.first) return cached.second
        }
        val themes=runCatching { ThemeCategory.parseThemes(webText("$site/category/${categoryPath(type)}"),type) }
            .getOrNull()
        val list=themes?.let { ThemeCategory.withSearchBacked(it,type) } ?: ThemeCategory.fallback(type)
        if(themes!=null) synchronized(themeCache) { themeCache[key]=now+themeTtlMs to list }
        return list
    }

    /** One theme's series page.
     *  Routing (2026-11-02): the 穿越 theme is retired from every tab — no tab's
     *  strip carries it anymore. The routing markers and the defensive slug check
     *  stay for stale caches: a Library disk-cached 穿越 theme (7-day TTL) must
     *  still route to the search chain instead of a 404 category page. Fresh themes
     *  all walk their website category pages. */
    fun themeCatalog(type: ContentType, theme: Theme, page: Int = 1): CatalogPage {
        require(theme.slug.matches(Regex("[a-z0-9-]{1,40}")) && page in 1..100)
        if(theme.feedThemeId!=null && type!=ContentType.AI)
            return feedPage(page, feedGenre(type), feedScene(type), listOf(theme.feedThemeId))
        if(theme.searchKeyword!=null || theme.slug in ThemeCategory.searchBackedSlugs(type))
            return searchTheme(theme.searchKeyword ?: theme.label,page,type,
                if(type==ContentType.SHORT) 205 else null)
        return ThemeCategory.parse(webText("$site/category/${categoryPath(type)}/${theme.slug}?page=$page"),page,theme,type)
    }

    private fun feedGenre(type: ContentType) = when(type) {
        ContentType.COMIC -> "comic_series"; ContentType.AI -> "ai_series"; else -> "short_play"
    }
    private fun feedScene(type: ContentType) = when(type) {
        ContentType.COMIC -> "comic_series"; ContentType.AI -> "ai_series"; else -> "default"
    }

    /**
     * Search-backed theme catalog: website search for the theme keyword. The site's
     * search mixes real and AI dramas and carries no reliable per-type marker (the
     * category_list id system differs per page, genre is always 205), so the results
     * are shown unfiltered — same approach as the phone-version's keyword themes.
     *
     * 2026-11-01: the "genre is always 205" note was a stale observation from the old
     * SSR page — the XHR endpoint DOES carry a usable genre (205 real-drama, 203 comic,
     * 207 AI; probed 30 rows for 穿越: 29x205, 1x203, 0x207). Theme routing now uses
     * it: the real-drama 穿越 walks this chain with a genre=205 filter so the tab
     * stays real-drama-only while the search's 215-hit, 10-row true pagination
     * (vs the feed channel's risk-control-sensitive ~36/round) provides the depth.
     *
     * 2026-11-02: the search serves only 10 rows/page — after the genre filter a
     * theme page carried ~9 cards while every other theme's category page carries
     * 24, so the grid looked thin. Each theme page now merges 3 search pages
     * (~27 filtered rows): same depth as the category pages, and the infinite
     * scroll still walks the search's true pagination underneath.
     */
    private fun searchTheme(keyword: String, page: Int, type: ContentType, genreFilter: Int? = null): CatalogPage {
        val searchPages = 3
        val first = (0 until searchPages).map { offset ->
            val searchPage = (page - 1) * searchPages + 1 + offset
            runCatching { searchResult(keyword, searchPage, type) }
                .getOrNull()?.let { data ->
                    val rows = data.optJSONArray("searchList") ?: return@let null
                    rows.objects()
                        .filter { genreFilter == null || it.optJSONObject("video_data")?.optInt("genre", -1) == genreFilter }
                        .mapNotNull { it.optJSONObject("video_data")?.let(::card) }
                        .let { items -> items to data.optBoolean("hasMore", false) }
                }
        }
        // First search page failing means the theme itself cannot load — surface the error.
        if (first[0] == null) throw IOException("${keyword}数据结构已变化")
        val items = valid(first.mapNotNull { it?.first }.flatten())
        // hasMore: the deepest fetched search page still had more (or it was skipped
        // after a mid-loop failure — keep scrolling so the user can retry deeper).
        val hasMore = first.mapNotNull { it?.second }.any { it } || first.any { it == null }
        return CatalogPage(items, hasMore && page < 100)
    }

    /** The four website boards: 总热播榜 / 真人剧榜 / 漫剧榜 / AI剧榜.
     *  Each board holds 100 entries (5 pages x 20). Return the requested page only so
     *  the TV grid can show its first 20 cards after one request; the infinite scroll
     *  appends the remaining pages on demand instead of blocking on five sequential
     *  ~210KB page loads. */
    fun ranking(board: RankBoard, page: Int = 1): CatalogPage {
        require(page in 1..100)
        // The board page has been observed returning a 200 skeleton (or a transient
        // 404 from one CDN edge) while the next request a second later carries the
        // full SSR payload. Retry the parse once as well as the HTTP fetch itself.
        var last: IOException? = null
        for (attempt in 1..2) {
            try {
                return ComicRank.parse(webText("$site/rank/${board.path}?page=$page"), page, board)
            } catch (e: IOException) {
                last = e
                if (attempt == 2) break
                try {
                    Thread.sleep(600L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
        }
        throw last ?: IOException("榜单加载失败")
    }

    // ---------- search (website XHR) ----------

    /**
     * The website search page went client-rendered (2026-10): /search/{keyword} now
     * returns a JS-only shell with no _ROUTER_DATA, and the data moved to the XHR
     * endpoint /api/search/result?query=...&page=... (discovered via the page's
     * _SdkGlueInit bdms config). The row shape is the same searchList the SSR page
     * used to embed, so card() parses rows unchanged. The endpoint serves real
     * pagination (10 rows/page, hasMore + totalPages fields).
     */
    private class WebSearchUnavailable : IOException("网页搜索暂不可用")
    private val appSearch by lazy { AppSearch(http, playbackSession, clock) }

    private fun searchResult(keyword: String, page: Int, type: ContentType): JSONObject {
        // Keep all subsequent pages on the same backend and its own cursor.
        if (page > 1) appSearch.next(keyword, type, page)?.let { return it }
        val encoded = appApi.urlEscape(keyword)
        return try {
            val body = text("$site/api/search/result?query=$encoded&page=$page", mapOf(
                "User-Agent" to webUa, "Referer" to "$site/", "Accept" to "application/json", "Accept-Language" to "zh-CN,zh;q=0.9"))
            JSONObject(body).also { if (page == 1) appSearch.clear(keyword, type) }
        } catch (_: WebSearchUnavailable) {
            if (page != 1) throw SearchSessionExpiredException()
            appSearch.first(keyword, type)
        }
    }

    fun search(keyword: String, page: Int = 1, type: ContentType = ContentType.SHORT): CatalogPage {
        require(keyword.isNotBlank() && keyword.length<=80 && page in 1..100)
        // The website search does not constrain content type; use it for both.
        val data = searchResult(keyword, page, type)
        val rows = data.optJSONArray("searchList") ?: throw IOException("搜索数据结构已变化")
        val items = valid(rows.objects().map(::card))
        return CatalogPage(items, items.isNotEmpty() && data.optBoolean("hasMore", false) && page < 100)
    }

    // ---------- search suggestions (pinyin-initials capable, from provider_hongguo_suggestions.go) ----------

    private val suggestionCache = linkedMapOf<String, Pair<Long,List<String>>>()

    /** Search suggestions for the TV keyboard: supports pinyin initials like "BFLC". Cached 2 minutes. */
    fun suggestions(query: String): List<String> {
        val keyword = SearchSuggest.normalizeKeyword(query)
        if (keyword.isBlank()) return emptyList()
        val now = System.currentTimeMillis()
        synchronized(suggestionCache) {
            suggestionCache.entries.removeAll { now >= it.value.first }
            if (suggestionCache.size >= 128) suggestionCache.remove(suggestionCache.keys.first())
            val cached = suggestionCache[keyword]
            if (cached != null && now < cached.first) return cached.second
        }
        val encoded = appApi.urlEscape(keyword)
        val body = text("$site/incent_resource/suggestion?app_id=8662&query=$encoded&count=10", mapOf(
            "User-Agent" to webUa, "Referer" to "$site/", "Accept" to "application/json", "Accept-Language" to "zh-CN,zh;q=0.9"))
        val records = SearchSuggest.parseRecords(body)
        if (records.isEmpty()) throw IOException("搜索联想暂不可用")
        val names = SearchSuggest.suggestionNames(records)
        synchronized(suggestionCache) { suggestionCache[keyword] = now + 2*60*1000L to names }
        return names
    }

    /** Enhanced search (phone-version): website page + name records merged, ranked by title match. */
    fun searchEnhanced(keyword: String, type: ContentType = ContentType.SHORT): CatalogPage {
        val query = SearchSuggest.normalizeKeyword(keyword)
        val pageResult = runCatching { search(query, 1, type) }
        val names = runCatching { nameSearch(query) }
        if (pageResult.isFailure && names.isFailure) throw IOException("搜索暂不可用，请稍后重试")
        var dramas = pageResult.getOrDefault(CatalogPage(emptyList(), false)).items
        dramas = SearchSuggest.mergeDramas(dramas, names.getOrDefault(emptyList()))
        // Season completion: query missing seasons through the name endpoint.
        if (dramas.isNotEmpty()) {
            val extraQueries = SearchSuggest.seasonQueries(query, dramas)
            for (extra in extraQueries) {
                val more = runCatching { nameSearch(extra) }.getOrDefault(emptyList())
                dramas = SearchSuggest.mergeDramas(dramas, more)
            }
        }
        val sorted = SearchSuggest.sortForQuery(dramas, query)
        val warning = when {
            pageResult.isFailure -> "红果综合搜索暂不可用，已保留名称匹配结果，可重试"
            names.isFailure -> "红果名称检索暂不可用，结果可能缺少部分剧集，可重试"
            else -> ""
        }
        return CatalogPage(sorted, sorted.isNotEmpty() && pageResult.getOrNull()?.hasMore == true, null, warning)
    }

    /** Name-search dramas from the suggestion endpoint (mirrors fetchHongguoSearchNames, count=50). */
    private fun nameSearch(keyword: String): List<Series> {
        val encoded = appApi.urlEscape(keyword)
        val body = text("$site/incent_resource/suggestion?app_id=8662&query=$encoded&count=50", mapOf(
            "User-Agent" to webUa, "Referer" to "$site/", "Accept" to "application/json", "Accept-Language" to "zh-CN,zh;q=0.9"))
        val records = SearchSuggest.parseRecords(body)
        return SearchSuggest.nameSearchDramas(records)
    }

    // ---------- official related works / seasons ----------

    private val relatedCache = linkedMapOf<String, List<RelatedWork>>()

    /**
     * Platform "相关作品" rows for the current drama. This is the authoritative
     * season/same-IP list behind the phone app's series selector; title matching
     * cannot recover sibling titles that use a different subtitle.
     *
     * Public GET, no account credentials. The upstream protocol pins 7.2.2.32 and
     * retries the three equivalent API hosts on an empty or rejected response.
     */
    fun related(id: String, force: Boolean = false): List<RelatedWork> {
        require(id.matches(Regex("[0-9]{1,30}")))
        if (!force) synchronized(relatedCache) {
            relatedCache[id]?.let { return it }
        }
        val identity = playbackSession.profile(http)
        val values = identity.values.toMutableMap().apply {
            putAll(mapOf(
                "scene" to "10",
                "from" to "detail_page_more_related",
                "book_id" to id,
                "new_search_middle_page" to "false",
                "bookstore_tab_type" to "0",
                "query_history_removed" to "false",
                "user_is_login" to "0",
                "bookstore_tab" to "0",
                "search_middle_page_version" to "0",
                "pad_column_detail" to "0",
                "hot_word_exchange" to "false",
                "device_level" to "3",
                "limit" to "0",
                "offset" to "0",
                "is_horizontal_screen" to "false",
                "reader_single_col_from_ip_strategy" to "false",
                "ts" to (clock() / 1000).toString(),
            ))
        }
        var lastFailure: Exception? = null
        for (host in RELATED_HOSTS) {
            try {
                val signed = appApi.sign(
                    "https://$host/reading/bookapi/plan/v:version/",
                    values,
                    null,
                    VendorConstants.APP_UA,
                    versionCode = "72232",
                    versionName = "7.2.2.32",
                )
                val headers = signed.headers.toMutableMap()
                if (identity.cookie.isNotBlank()) headers["Cookie"] = identity.cookie
                val rows = RelatedWorks.parse(
                    appApi.requestUrl(signed.url, null, headers, callTimeoutMs = CONTENT_CALL_TIMEOUT_MS),
                    id,
                )
                synchronized(relatedCache) {
                    if (relatedCache.size >= 8) relatedCache.remove(relatedCache.keys.first())
                    relatedCache[id] = rows
                }
                return rows
            } catch (problem: Exception) {
                if (Thread.currentThread().isInterrupted) throw problem
                lastFailure = problem
            }
        }
        throw IOException("相关剧集暂时无法加载，请重试", lastFailure)
    }

    /**
     * Automatic "next season" lookup with the same official-group authority the
     * season list uses, so the two can never disagree. The current series' own page
     * is read only when some row is genuinely ambiguous; a missing group anywhere
     * keeps the legacy tag/title answer.
     */
    fun nextSeason(current: Series): RelatedWork? {
        val rows = related(current.id)
        val currentGroup = resolveSeriesGroup(current, rows)
        return RelatedWorks.nextSeason(current, withSeriesGroups(current, rows), currentGroup)
    }


    // ---------- related series (season siblings, search-backed) ----------

    /**
     * Other seasons of the same series, for the detail page's bottom card row.
     * The detail endpoint itself carries no related-content field (recommendations
     * is always empty), so this walks the search chains with the season-stripped
     * title: website search + name-search merged, then keeps rows whose own
     * season-suffix base matches the current title's base (searchText-normalized,
     * so "持械入宋：第二季" and "持械入宋第二季" share the key "持械入宋").
     *
     * A title WITHOUT a 第N季/部 suffix is treated as its own series base: season 1
     * is often unmarked ("伪人降临" / "伪人降临第二季" / "伪人降临第三季"), so the
     * plain title must still find its marked siblings, and a sibling row whose own
     * title has no suffix matches when its full-title key equals the base key.
     * Rows are sorted by season (unmarked first = season 1), the current series
     * excluded by id.
     */
    fun relatedSeries(id: String, title: String): List<Series> {
        val base = RelatedWorks.displaySeason(title)?.first ?: title.trim()
        return searchSeasonSiblings(id, base)
    }

    private fun searchSeasonSiblings(id: String, base: String): List<Series> {
        val baseKey = SearchSuggest.searchText(base)
        if (baseKey.isBlank()) return emptyList()
        val pageResult = runCatching { search(base, 1) }.getOrDefault(CatalogPage(emptyList(), false))
        val names = runCatching { nameSearch(base) }.getOrDefault(emptyList())
        val merged = SearchSuggest.mergeDramas(pageResult.items, names)
        return merged.filter { other ->
            other.id != id && other.id.matches(Regex("[0-9]{1,30}")) &&
                SearchSuggest.searchText(RelatedWorks.currentDisplaySeason(other, emptyList())?.first ?: other.title) == baseKey
        }.sortedBy { RelatedWorks.currentDisplaySeason(it, emptyList())?.second ?: 1 }
    }

    fun seriesSeasons(current: Series, local: List<Series> = emptyList()): List<RelatedWork> {
        val official = try {
            related(current.id)
        } catch (problem: IOException) {
            if (Thread.currentThread().isInterrupted || problem.message == "请求已取消") throw problem
            emptyList()
        }
        val currentGroup = resolveSeriesGroup(current, official)
        val grouped = withSeriesGroups(current, official)
        val knownIds = official.mapTo(hashSetOf()) { it.series.id }
        val localRows = local.distinctBy { it.id }.filter { it.id !in knownIds }
            .map { RelatedWork(it, "", false) }
        val available = RelatedWorks.seasons(current, grouped + localRows, currentGroup = currentGroup)
        val resolved = if (official.size > 1 && available.size > 1) {
            available
        } else {
            val base = RelatedWorks.currentDisplaySeason(current, grouped)?.first ?: current.title.trim()
            val visited = knownIds + localRows.map { it.series.id }
            val searchRows = searchSeasonSiblings(current.id, base).filter { it.id !in visited }
                .map { RelatedWork(it, "", false) }
            RelatedWorks.seasons(current, grouped + localRows + searchRows, currentGroup = currentGroup)
        }
        return resolved.map { row ->
            if (row.series.contentType != null || current.contentType == null) row
            else row.copy(series = row.series.copy(contentType = current.contentType))
        }
    }

    // ---------- official series group (season_info.series_group_id) ----------

    /**
     * The only official series-level id the platform still serves is
     * `seriesDetail.season_info.series_group_id` on the website /detail page: the
     * App detail POST answers 200 + empty body for every identity (2026-12-19 probe)
     * and the 相关作品 cell carries no group field at all. That page is ~64 KB gzipped
     * and the CDN ignores Range, so it is read only for rows whose tag/title verdict
     * disagrees (see [RelatedWorks.ambiguousIds]) and never more than
     * [GROUP_PROBE_LIMIT] pages per call, all in parallel inside one bounded budget.
     *
     * Resolution is best-effort by design: upcoming seasons 404 on that page and any
     * timeout leaves the group empty, which keeps the pre-existing tag/title rules.
     */
    private val groupCache = linkedMapOf<String, String>()

    /**
     * The current series' own group, or "" when the website page cannot supply it.
     * A series with no ambiguous rows needs no sibling probe at all, and its own
     * page is then not worth a request either: with no sibling group to compare
     * against, the group could not change a single verdict. The 选季 row therefore
     * costs zero extra requests for every unambiguous series.
     */
    private fun resolveSeriesGroup(current: Series, rows: List<RelatedWork>): String =
        if (!current.id.matches(Regex("[0-9]{1,30}")) || RelatedWorks.ambiguousIds(current, rows).size <= 1) ""
        else seriesGroup(current.id)

    fun seriesGroup(id: String): String {
        require(id.matches(Regex("[0-9]{1,30}")))
        synchronized(groupCache) { groupCache[id]?.let { return it } }
        val group = try {
            webSeriesGroup(id)
        } catch (problem: Exception) {
            if (Thread.currentThread().isInterrupted) throw problem
            ""
        }
        synchronized(groupCache) {
            if (groupCache.size >= 64) groupCache.remove(groupCache.keys.first())
            groupCache[id] = group
        }
        return group
    }

    private fun withSeriesGroups(current: Series, rows: List<RelatedWork>): List<RelatedWork> {
        val pending = RelatedWorks.ambiguousIds(current, rows)
            .filter { it != current.id && synchronized(groupCache) { !groupCache.containsKey(it) } }
            .take(GROUP_PROBE_LIMIT)
        if (pending.isEmpty()) return rows.map { row -> row.copy(group = cachedGroup(row.series.id)) }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(GROUP_PROBE_BUDGET_MS)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(minOf(pending.size, 4))
        try {
            pending.map { id -> pool.submit { runCatching { seriesGroup(id) } } }
                .forEach { future ->
                    try {
                        val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                        if (remaining <= 0) throw java.util.concurrent.TimeoutException("group budget")
                        future.get(remaining, TimeUnit.MILLISECONDS)
                    } catch (problem: Exception) {
                        if (Thread.currentThread().isInterrupted) throw problem
                        future.cancel(true)
                    }
                }
        } finally {
            pool.shutdownNow()
        }
        return rows.map { row -> row.copy(group = cachedGroup(row.series.id)) }
    }

    private fun cachedGroup(id: String): String = synchronized(groupCache) { groupCache[id].orEmpty() }

    /**
     * One bounded /detail read, without the shared reader's 5x retry: an upcoming
     * season answers 404 there for good, and a probe must never spend five backoff
     * sleeps on a page whose group is simply not published yet.
     */
    private fun webSeriesGroup(id: String): String =
        extractRouter(textOnce("$site/detail?series_id=$id", mapOf(
            "User-Agent" to webUa, "Referer" to "$site/", "Accept-Language" to "zh-CN,zh;q=0.9"),
            CONTENT_CALL_TIMEOUT_MS))
            .optJSONObject("loaderData")
            ?.let { loader ->
                loader.keys().asSequence().mapNotNull { loader.optJSONObject(it) }
                    .firstOrNull { it.optJSONObject("seriesDetail") != null }
            }
            ?.optJSONObject("seriesDetail")
            ?.optJSONObject("season_info")
            ?.str("series_group_id")
            .orEmpty()

    // ---------- detail (website page) ----------

    fun detail(id: String, type: ContentType = ContentType.SHORT): Detail =
        resolveDetail(id, type, null)

    fun detail(series: Series, type: ContentType = series.contentType ?: ContentType.SHORT): Detail =
        resolveDetail(series.id, type, series)

    private fun resolveDetail(id: String, type: ContentType, card: Series?): Detail {
        require(id.matches(Regex("[0-9]{1,30}")))
        // The website page + App directory is the primary source: it does not
        // touch the playback identity and returns the complete ordered
        // directory. The App detail POST has answered 200 + empty for every
        // identity since 2026-12-03; keep it only as a fallback for the day it
        // recovers, and never rotate the shared playback identity here (the
        // registration churn was itself a risk-control signal for playback).
        var webFailure: Exception? = null
        try {
            return webDetail(id, type, card)
        } catch (problem: Exception) {
            if (Thread.currentThread().isInterrupted) throw problem
            webFailure = problem
        }
        try {
            return appDetail(id, type)
        } catch (problem: Exception) {
            if (Thread.currentThread().isInterrupted) throw problem
            throw IOException("剧集详情暂不可用", webFailure ?: problem)
        }
    }

    private fun webDetail(id: String, type: ContentType, card: Series?): Detail {
        // A script-only page has no metadata. The independent all-items directory
        // can still supply the ordered IDs for a card we already have.
        val o = try {
            webSeries(id)
        } catch (problem: Exception) {
            if (card == null || Thread.currentThread().isInterrupted) throw problem
            return Detail(card, directoryEpisodes(id, 0), type)
        }
        // The website now exposes only the first few episodes (and only as
        // opaque v1_ tokens). Fetch the complete ordered directory from the App
        // API; if that also fails, keep the playable website tokens so the page
        // still opens instead of ending on a dead error panel.
        val expectedCount = EpisodeDirectory.expectedCount(o)
        val episodes = EpisodeDirectory.fromWeb(o)
            ?: runCatching { directoryEpisodes(id, expectedCount) }.getOrNull()
            ?: EpisodeDirectory.playableFromWeb(o)
            ?: throw IOException("分集暂不可用")
        val count = o.optInt("episode_cnt", episodes.size)
        val tags = o.optJSONArray("tags") ?: JSONArray()
        val series = Series(
            id,
            o.str("series_name").ifEmpty { o.str("series_title") },
            cleanUrl(o.str("series_cover")),
            o.str("series_intro"),
            o.str("episode_right_text").ifEmpty { if(count>0) "全 $count 集" else "" },
            (0 until minOf(tags.length(),5)).joinToString(" · ") { tags.optJSONObject(it)?.str("name") ?: tags.optString(it) })
        return Detail(series, episodes, type)
    }

    private fun webSeries(id: String): JSONObject {
        val data = extractRouter(webTextBounded("$site/detail?series_id=$id"))
        val loader = data.optJSONObject("loaderData") ?: throw IOException("剧集详情暂不可用")
        val page = (loader.keys().asSequence().mapNotNull { loader.optJSONObject(it) }
            .firstOrNull { it.length() > 0 && it.optJSONObject("seriesDetail") != null })
            ?: throw IOException("剧集详情暂不可用")
        return page.optJSONObject("seriesDetail") ?: throw IOException("剧集详情暂不可用")
    }

    /**
     * Current App detail endpoint (upstream desktop v1.2.33 `SeriesDetails`). Same
     * signed v5 POST as the playback model channel: the website's /detail page
     * only lists the first episodes and, since 2026-11, only as opaque tokens.
     */
    private fun appDetail(id: String, type: ContentType): Detail {
        val now = clock()
        val profile = playbackSession.profile(http)
        val payload = JSONObject()
            .put("series_id", id)
            .put(
                "biz_param",
                JSONObject()
                    .put("caller_scene", "single_col")
                    .put("detail_page_version", 0)
                    .put("disable_digg_stat", false)
                    .put("disable_video_relate_book", false)
                    .put("need_all_video_definition", true)
                    .put("from_video_id", "")
                    .put("use_os_player", false)
                    .put("video_id_type", 0)
                    .put("need_mp4_align", false)
                    .put("use_server_dns", false)
                    .put("source", 0)
                    .put("screen_width_px", "1078"),
            )
        val gzip = gzip(payload.toString().toByteArray(Charsets.UTF_8))
        val signed = Signer.sharedV5 { clock() }.signPlayback(
            "$DETAIL_ENDPOINT",
            currentQuery(profile) + ("_rticket" to now.toString()),
            gzip,
            now,
        )
        val request = Request.Builder()
            .url(signed.url)
            .header("User-Agent", playbackUa())
            .header("Accept", "application/json")
            .header("Content-Encoding", "gzip")
            .header("x-ss-stub", md5(gzip))
            .apply { signed.headers.forEach { (key, value) -> header(key, value) } }
            .post(gzip.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val transport = http.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()
        val call = transport.newCall(request).apply {
            timeout().timeout(CONTENT_CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
        val root = RequestScope.execute(call) { response ->
            if (!response.isSuccessful) throw IOException("剧集详情请求失败（HTTP ${response.code}）")
            val text = response.body?.string()
            if (text.isNullOrBlank()) throw DetailIdentityShieldedException()
            JSONObject(text)
        }
        if (root.optInt("code", root.optInt("Code", -1)) != 0) throw IOException("剧集详情暂不可用")
        val data = root.optJSONObject("data") ?: throw IOException("剧集详情暂不可用")
        val entry = data.optJSONObject(id)
            ?: data.keys().asSequence().mapNotNull { data.optJSONObject(it) }
                .firstOrNull { it.optJSONObject("video_data") != null }
            ?: throw IOException("剧集详情暂不可用")
        val vd = entry.optJSONObject("video_data") ?: throw IOException("剧集详情暂不可用")
        val list = vd.optJSONArray("video_list") ?: throw IOException("分集暂不可用")
        val rows = (0 until list.length()).mapNotNull { list.optJSONObject(it) }
            .sortedBy { it.optInt("vid_index", 0) }
        val episodes = rows.map { it.str("vid") }
        if (episodes.isEmpty() || episodes.any { !it.matches(Regex("[0-9]{1,30}")) } ||
            episodes.distinct().size != episodes.size) throw IOException("分集数据异常")
        val count = vd.optInt("episode_cnt", episodes.size)
        val complete = if (episodes.size < count) {
            runCatching { directoryEpisodes(id, count) }.getOrNull() ?: episodes
        } else episodes
        val tagInfo = vd.optJSONObject("video_tag_info")
        val tags = listOfNotNull(tagInfo?.str("text")).filter { it.isNotBlank() }
        val series = Series(
            id,
            vd.str("series_title"),
            cleanUrl(vd.str("series_cover")),
            vd.str("series_intro"),
            vd.str("episode_right_text").ifEmpty { if (count > 0) "全 $count 集" else "" },
            tags.take(5).joinToString(" · "),
        )
        return Detail(series, complete, type)
    }

    /**
     * Full ordered episode directory. The website's `/detail` page now carries
     * only a few preview tokens, so this signed browsing GET is the only source
     * of every episode ID. Both hosts answer with the same `item_data_list`.
     */
    private fun directoryEpisodes(id: String, expectedCount: Int): List<String> {
        val transport = http.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
        var failure: IOException? = null
        for (host in listOf(
            "api5-normal-sinfonlinea.fqnovel.com",
            "api5-normal-sinfonlineb.fqnovel.com",
        )) {
            val signed = Signer.shared { clock() }.sign(
                "https://$host/reading/bookapi/directory/all_items/v/",
                VendorConstants.device + mapOf("book_id" to id, "need_version" to "true"),
            )
            try {
                val body = signedText(signed, transport)
                if (body.isBlank()) {
                    failure = IOException("完整分集接口暂无响应")
                    continue
                }
                return EpisodeDirectory.parse(body, expectedCount)
            } catch (problem: IOException) {
                if (Thread.currentThread().isInterrupted) throw problem
                failure = problem
            }
        }
        throw IOException("完整分集暂不可用，请稍后重试", failure)
    }

    private fun signedText(signed: Signer.Request, client: OkHttpClient): String {
        val builder = Request.Builder().url(signed.url)
        for ((key, value) in signed.headers) builder.header(key, value)
        signed.body?.let { builder.post(it.toRequestBody("application/json; charset=utf-8".toMediaType())) }
        return RequestScope.execute(client.newCall(builder.build())) { response ->
            if (!response.isSuccessful) throw IOException("完整分集请求失败（HTTP ${response.code}）")
            val body = response.body ?: throw IOException("完整分集响应为空")
            if (body.contentLength() > DIRECTORY_MAX_BYTES) throw IOException("完整分集响应过大")
            val source = body.source()
            source.request(DIRECTORY_MAX_BYTES + 1)
            if (source.buffer.size > DIRECTORY_MAX_BYTES) throw IOException("完整分集响应过大")
            source.readUtf8()
        }
    }

    private fun currentQuery(profile: PlaybackDeviceSession.Profile): LinkedHashMap<String, String> =
        linkedMapOf(
            "aid" to "8662",
            "app_name" to "novelread",
            "version_code" to "74532",
            "version_name" to "7.4.5.32",
            "update_version_code" to "74532",
            "manifest_version_code" to "74532",
            "os" to "android",
            "ssmix" to "a",
            "channel" to "update_64",
            "device_platform" to "android",
            "device_type" to "25053RT47C",
            "device_brand" to "Redmi",
            "os_version" to "16",
            "os_api" to "36",
            "ac" to "wifi",
            "language" to "zh",
            "host_abi" to "arm64-v8a",
            "iid" to profile.values.getValue("iid"),
            "cdid" to profile.values.getValue("cdid"),
            "device_id" to profile.values.getValue("device_id"),
        )

    private fun playbackUa(): String =
        System.getProperty("http.agent")?.takeIf { it.isNotBlank() } ?: "okhttp/4.12.0"

    private fun gzip(data: ByteArray): ByteArray =
        java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(data) }
        }.toByteArray()

    private fun md5(data: ByteArray): String =
        java.security.MessageDigest.getInstance("MD5").digest(data).joinToString("") { "%02X".format(it) }

    // ---------- stream: channel scheduler (App API first, public MP4 fallback) ----------

    fun stream(
        id: String,
        maxQuality: Int = 1080,
        type: ContentType = ContentType.SHORT,
        metadataAhead: List<String> = emptyList(),
        speculative: Boolean = false,
        seriesId: String = "",
    ): StreamInfo {
        require(EpisodeDirectory.isEpisodeId(id))
        require(metadataAhead.size <= 2 && metadataAhead.all(EpisodeDirectory::isEpisodeId))
        if (!EpisodeDirectory.isNumeric(id)) {
            return webFallback.stream(id, maxQuality, type, emptyList(), speculative, seriesId)
        }
        // Channels live in StreamSource implementations; when an endpoint changes,
        // fix the affected channel (or add a new one to StreamSource.default) - this
        // method and the app never change.
        return streams.stream(id, maxQuality, type, metadataAhead, speculative, seriesId)
    }

    /**
     * Every playable tier of one episode, TV-preference order (upstream streamLadder,
     * 2026-11-14 capability port). ONE playback-model request covers the whole ladder;
     * the app verifies each tier against the device's real decoder capabilities
     * (static probe + learned runtime failures) and plays the first one the box can
     * actually decode. This is the fix for "some episodes play only ~10 seconds":
     * boxes advertise AVC support they don't really have for portrait/oversized
     * renditions, so metadata alone is not enough - a failed tier is learned and
     * the next lower one is tried without re-requesting the model.
     */
    fun playbackTiers(
        id: String,
        maxQuality: Int = 1080,
        type: ContentType = ContentType.SHORT,
        metadataAhead: List<String> = emptyList(),
        speculative: Boolean = false,
        seriesId: String = "",
    ): List<StreamInfo> =
        playbackPlan(id, maxQuality, type, metadataAhead, speculative, seriesId).allTiers

    class PlaybackPlan internal constructor(
        val primary: List<StreamInfo>,
        loadAll: () -> List<StreamInfo> = { primary },
    ) {
        val allTiers by lazy(loadAll)
    }

    /** Probe the returned ladder before spending any time on optional web AVC. */
    fun playbackPlan(
        id: String,
        maxQuality: Int = 1080,
        type: ContentType = ContentType.SHORT,
        metadataAhead: List<String> = emptyList(),
        speculative: Boolean = false,
        seriesId: String = "",
    ): PlaybackPlan {
        require(EpisodeDirectory.isEpisodeId(id))
        require(metadataAhead.size <= 2 && metadataAhead.all(EpisodeDirectory::isEpisodeId))
        return PlaybackRequestBudget.run(if (speculative) 6_000 else 10_000) {
            if (!EpisodeDirectory.isNumeric(id)) {
                // 2026-12-18: background reads never serve the 360p website fallback.
                // Prefetching it made the recommendation feed silently play 360P
                // instead of failing over to the foreground HD signed path.
                if (speculative) throw IOException("speculative read not served by web-fallback")
                return@run PlaybackPlan(listOf(webFallback.stream(id, maxQuality, type, emptyList(), speculative, seriesId)))
            }
            val tiers = streams.ladder(id, maxQuality, type, metadataAhead, speculative, seriesId)
            logger.info("ladder $id: " + tiers.joinToString {
                "${it.quality}/${it.codec}/${it.width}x${it.height}/${it.bitrate}bps/${it.channel}"
            })
            if (tiers.isEmpty() || tiers.any { it.isAvc() || it.isFallback } || speculative)
                return@run PlaybackPlan(tiers)

            // Keep the original deadline even when probes consume part of the budget.
            val deadline = checkNotNull(PlaybackRequestBudget.deadlineNanos())
            PlaybackPlan(tiers) {
                val left = (deadline - System.nanoTime()) / 1_000_000L
                if (left <= 0 || Thread.currentThread().isInterrupted) tiers
                else PlaybackRequestBudget.run(left) {
                    runCatching {
                        tiers + webFallback.stream(id, maxQuality, type, metadataAhead, speculative, seriesId)
                    }.onFailure {
                        logger.warning("web fallback failed for $id: $it")
                    }.getOrDefault(tiers)
                }
            }
        }
    }

    private fun StreamInfo.isAvc() =
        codec.lowercase() in setOf("h264", "avc", "avc1", "avc3")

    companion object {
        private val logger = java.util.logging.Logger.getLogger("com.hongguotv.core.stream")
        /**
         * One attempt of a detail/related read. The shared client allows 45s per
         * call, and related() walks three hosts in sequence: a stalled route used
         * to keep the caller (detail page, next-season prefetch) waiting up to
         * 135s before it even tried the next host. 10s matches the directory
         * endpoint's own cap and is far above the observed healthy answers
         * (0.2-2s), so the success path is unchanged.
         */
        private const val CONTENT_CALL_TIMEOUT_MS = 10_000L
        /** One /detail page per ambiguous row, at most this many per season lookup. */
        private const val GROUP_PROBE_LIMIT = 4
        /** Whole group-resolution budget: a slow page must never hold the 选季 row. */
        private const val GROUP_PROBE_BUDGET_MS = 8_000L
        private val RELATED_HOSTS = listOf(
            "api5-normal-sinfonlinec.fqnovel.com",
            "api5-normal-hl.fqnovel.com",
            "api5-normal-lf.fqnovel.com",
        )
        private const val DETAIL_ENDPOINT =
            "https://reading.snssdk.com/novel/player/multi_video_detail/preload/v1"
        private const val DIRECTORY_MAX_BYTES = 4L * 1024 * 1024

        fun extractRouter(html: String): JSONObject {
            val marker=html.indexOf("_ROUTER_DATA"); if(marker<0) throw IOException("页面没有内容数据")
            val first=html.indexOf('{',marker); if(first<0) throw IOException("页面数据格式错误")
            var depth=0; var quoted=false; var escaped=false
            for(i in first until html.length) {
                val ch=html[i]
                if(quoted) { if(escaped) escaped=false else if(ch=='\\') escaped=true else if(ch=='"') quoted=false; continue }
                when(ch) { '"' -> quoted=true; '{','[' -> depth++; '}',']' -> { depth--; if(depth==0) return JSONObject(html.substring(first,i+1)) } }
            }
            throw IOException("页面数据不完整")
        }
    }
}
