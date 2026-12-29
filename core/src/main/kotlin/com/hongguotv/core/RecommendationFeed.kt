// Adapted from tsukiyo-zero/hongguoTV kotlin-tv (GPL-3.0-only).
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.io.InterruptedIOException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** Per-account recommendation session. Pagination is driven by the server cursor, not the page number. */
class RecommendationCursor internal constructor(
    @Volatile internal var session: String = "",
    @Volatile internal var offset: Int = 0,
) {
    internal val seen = linkedSetOf<String>()
    internal val seenFamilies = linkedSetOf<String>()
    internal var expectedPage = 1
    internal var lastPage = 0
    internal var lastResult: CatalogPage? = null
    @Volatile internal var cellFlow: CellFlow? = null
    @Volatile internal var unsignedFallback = false

    internal data class CellFlow(val cellId: String, val planId: String, val versionTag: String)

    internal fun restartServer() {
        session = ""
        offset = 0
        cellFlow = null
    }

    internal fun remember(ids: Collection<String>) {
        synchronized(seen) {
            seen.addAll(ids)
            while (seen.size > 540) seen.remove(seen.first())
        }
    }

    internal fun rememberFamilies(keys: Collection<String>) {
        synchronized(seenFamilies) {
            seenFamilies.addAll(keys)
            while (seenFamilies.size > 540) seenFamilies.remove(seenFamilies.first())
        }
    }

    internal fun seenIds(): Set<String> = synchronized(seen) { seen.toSet() }

    internal fun seenFamilyKeys(): Set<String> = synchronized(seenFamilies) { seenFamilies.toSet() }

    internal fun snapshot() = RecommendationSeen(seenIds(), seenFamilyKeys())

    fun markSeen(id: String) {
        if (id.isBlank() || id.length > 32) return
        remember(listOf(id))
    }
}

class NoNewRecommendationsException(val rememberedCount: Int = 0) :
    IOException("暂时没有新的推荐，请稍后再试")

data class RecommendationSeen(
    val ids: Set<String> = emptySet(),
    val families: Set<String> = emptySet(),
)

/**
 * Ranking for a freshly fetched recommendation batch.
 *
 * A drama that already has watch history is not hidden: it stays playable, but it
 * moves behind every unseen row in the same batch. The first few feed positions are
 * the ones a TV user actually reaches before pressing DOWN, so demoting instead of
 * dropping keeps the batch useful while making "already watched" rows unlikely to
 * lead the tab. History is matched by series id and by the season-insensitive family
 * key, because the feed may expose another season under a different id.
 */
object RecommendationRanking {
    /**
     * 2026-12-19: the feed must never queue a drama the user already has watch history
     * for, and [RecommendationHistoryGate] is what enforces it. Matched by series id and
     * by the season-insensitive family key, because the catalog may expose another season
     * of the same drama under a different id.
     */
    fun isWatchedSeries(series: Series, watched: RecommendationSeen): Boolean =
        isWatched(series.id, recommendationFamilyKey(series.title), watched.ids, watched.families)

    fun demoteWatched(
        items: List<Series>,
        watchedIds: Set<String>,
        watchedFamilies: Set<String>,
    ): List<Series> {
        if (items.isEmpty() || (watchedIds.isEmpty() && watchedFamilies.isEmpty())) return items
        val (fresh, watched) = items.partition { series ->
            !isWatched(series.id, recommendationFamilyKey(series.title), watchedIds, watchedFamilies)
        }
        return fresh + watched
    }

    internal fun isWatched(id: String, family: String, watchedIds: Set<String>, watchedFamilies: Set<String>): Boolean =
        id in watchedIds || family in watchedFamilies

    /** History rows as the two keys the feed can match: series ids and title families. */
    fun fromHistory(history: List<BackupProgress>): RecommendationSeen {
        if (history.isEmpty()) return RecommendationSeen()
        return RecommendationSeen(
            ids = history.mapTo(linkedSetOf()) { it.series.id },
            families = history.mapTo(linkedSetOf()) { recommendationFamilyKey(it.series.title) }
                .filterTo(linkedSetOf()) { it.isNotBlank() },
        )
    }
}

/**
 * Excludes every drama the history menu shows, and only falls back to those dramas when
 * the catalog has nothing else left ("除非没视频了").
 *
 * Hard-dropping watched rows used to let the feed run dry: once every row of the finite
 * catalog had been watched, the tab only showed "暂时没有可播放的推荐". The gate keeps
 * the dropped rows of the current visit and hands them back through [release] when the
 * caller has proven the catalog is exhausted, so the exclusion can never starve the tab.
 *
 * Rules:
 *  - [unseen] drops a watched row before it ever reaches the queue, so it costs no
 *    resolve, no prefetch slot and no auto-advance.
 *  - [release] is the only way a watched row comes back, and the caller may only call it
 *    after the server ran out of pages or a long run of pages produced nothing unseen.
 *  - a released row stays released for the rest of the visit, so the fallback cannot
 *    loop: a drama is offered at most once per session.
 */
class RecommendationHistoryGate {
    private val deferred = linkedMapOf<String, Series>()
    private val released = linkedSetOf<String>()

    /** Rows the history menu already shows, split from the ones the feed may play. */
    fun unseen(candidates: List<Series>, watched: RecommendationSeen): List<Series> {
        if (candidates.isEmpty()) return candidates
        return candidates.filter { series ->
            when {
                // Already handed back this visit: dropping it here (instead of deferring
                // it again) is what stops the fallback from looping on one drama.
                released.contains(series.id) -> false
                RecommendationRanking.isWatchedSeries(series, watched) -> {
                    deferred.putIfAbsent(series.id, series)
                    false
                }
                else -> true
            }
        }
    }

    /** How many watched rows are being held back right now. */
    val deferredCount: Int get() = deferred.size

    /** Hand the held-back rows back once, in the order the catalog offered them. */
    fun release(): List<Series> {
        if (deferred.isEmpty()) return emptyList()
        val rows = deferred.values.toList()
        released.addAll(rows.map { it.id })
        deferred.clear()
        return rows
    }
}

/**
 * Feed de-duplication for the recommendation tab.
 *
 * The tab reads a finite website catalog (24 rows per channel page, three channels
 * interleaved), so a permanent blacklist can only starve it. The previous round
 * persisted every shown row into `shownRecommendations` and hard-dropped all of them
 * together with the watch history: 259 entries had accumulated on the test device and
 * every page came back `fresh=0`, which also kept the 20-row prefetch window empty and
 * made every switch wait for a network resolve.
 *
 * Rules:
 *  - hard drop: a row already offered in this feed session (id or family) and a row the
 *    feed had to skip this session (orientation, unplayable). That is what removes the
 *    visible duplicates - the three channels carry the same drama under one id.
 *  - soft demote: rows shown recently (persisted window) sink behind the unseen rows of
 *    the same batch but are never dropped, so a page cannot come back empty just because
 *    the user has already been through the catalog. Watch history is NOT demoted here:
 *    [RecommendationHistoryGate] owns that decision.
 */
class RecommendationQueue(recent: String = "") {
    private val shown = recent.lineSequence().filter { ':' in it }.take(RECENT_LIMIT).toMutableList()
    private val recentIds = shown.mapTo(mutableSetOf()) { it.substringBefore(':') }
    private val recentFamilies = shown.mapTo(mutableSetOf()) { it.substringAfter(':') }
    private val sessionIds = mutableSetOf<String>()
    private val sessionFamilies = mutableSetOf<String>()

    /** Rows of the last [offer] that were neither shown recently nor watched before. */
    var lastNovelCount: Int = 0
        private set

    fun recordShown(item: Series): String {
        val family = recommendationFamilyKey(item.title)
        sessionIds += item.id
        if (family.isNotBlank()) sessionFamilies += family
        recentIds += item.id
        if (family.isNotBlank()) recentFamilies += family
        val key = item.id + ":" + family
        shown.remove(key)
        shown.add(0, key)
        while (shown.size > RECENT_LIMIT) shown.removeLast()
        return shown.joinToString("\n")
    }

    /**
     * 2026-12-18: a row the feed had to drop (vertical video, no episodes, unplayable)
     * must not come back on a later page of the same visit.
     *
     * The returned snapshot is what the caller must persist: without it the demotion
     * only lived in memory, so re-entering the tab led with the same row again.
     */
    fun markUnavailable(item: Series): String = recordShown(item)

    /**
     * Accept the batch first, then consume the keys: filtering while mutating made a
     * rejected sibling of the same family permanently disappear from every later page.
     */
    fun offer(items: List<Series>, watched: RecommendationSeen = RecommendationSeen()): List<Series> {
        val accepted = items.filter { item ->
            val family = recommendationFamilyKey(item.title)
            item.id !in sessionIds && (family.isBlank() || family !in sessionFamilies)
        }
        val batchIds = mutableSetOf<String>()
        val batchFamilies = mutableSetOf<String>()
        val unique = accepted.filter { item ->
            val family = recommendationFamilyKey(item.title)
            batchIds.add(item.id) && (family.isBlank() || batchFamilies.add(family))
        }
        sessionIds += unique.map { it.id }
        sessionFamilies += unique.mapNotNull { recommendationFamilyKey(it.title).takeIf(String::isNotBlank) }
        val (novel, repeat) = unique.partition { item ->
            val family = recommendationFamilyKey(item.title)
            item.id !in recentIds && item.id !in watched.ids &&
                (family.isBlank() || (family !in recentFamilies && family !in watched.families))
        }
        lastNovelCount = novel.size
        return novel + repeat
    }

    companion object {
        /**
         * Persisted demotion window. Large enough that re-entering the tab leads with
         * rows the user has not just seen, small enough that the catalog still has
         * unseen rows left in front of them.
         */
        private const val RECENT_LIMIT = 40
    }
}

interface RecommendationSeenStore {
    fun load(): RecommendationSeen = RecommendationSeen()
    fun save(seen: RecommendationSeen) {}
}

internal object IgnoreRecommendationSeenStore : RecommendationSeenStore

/**
 * Recommendations can expose the same drama as different series ids, especially
 * across seasons. Group those rows by a season- and punctuation-insensitive title.
 */
internal fun recommendationFamilyKey(title: String): String {
    val compact = title.trim().lowercase()
        .replace(Regex("\\s+"), "")
        .replace(Regex("[，。！？、；：:·•“”‘’\"'（）()\\[\\]【】《》<>—–_\\-]"), "")
    val withoutSeason = compact
        .replace(Regex("第[0-9零〇一二三四五六七八九十百千万两]+[季部期篇卷]"), "")
        .replace(Regex("(番外篇|番外|前传|后传|续集|特别篇|特别版|完整版|合集)"), "")
        .ifBlank { compact }
    // Some feeds append a bare season number ("母凭子贵后被皇家宠上天3"); a digit
    // preceded by a digit (years such as 1983) stays part of the title.
    return withoutSeason.replace(Regex("([\\u4e00-\\u9fff])[0-9０-９]{1,2}$"), "$1")
}

internal data class RecommendationPage(
    val items: List<Series>,
    val session: String,
    val seenIds: List<String>,
    val seenFamilies: List<String>,
)

/**
 * Official App recommendation feed. Account cookies stay on official fqnovel hosts;
 * the no-redirect client prevents credentials from being forwarded elsewhere.
 */
class RecommendationFeed(
    private val http: OkHttpClient,
    private val account: AccountCredentials,
    private val pageTarget: Int = PAGE_TARGET,
    private val maxRounds: Int = MAX_ROUNDS,
    internal val cursor: RecommendationCursor = RecommendationCursor(),
    private val playbackSession: PlaybackDeviceSession = PlaybackDeviceSession.shared,
    private val clock: () -> Long = System::currentTimeMillis,
    private val seenStore: RecommendationSeenStore = IgnoreRecommendationSeenStore,
    private val history: () -> RecommendationSeen = { RecommendationSeen() },
) {
    private val accountHttp = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    /** Current-batch pages only; [reset] drops them when the tab is entered again. */
    private val pageCache = linkedMapOf<Int, CatalogPage>()

    init {
        runCatching { seenStore.load() }.getOrNull()?.let { remembered ->
            cursor.remember(remembered.ids)
            cursor.rememberFamilies(remembered.families)
        }
    }

    /** Start a new server batch. Already seen ids stay excluded so the tab does not replay old rows. */
    fun reset() = synchronized(cursor) {
        cursor.restartServer()
        cursor.expectedPage = 1
        cursor.lastPage = 0
        cursor.lastResult = null
        pageCache.clear()
        cursor.unsignedFallback = false
    }

    fun page(page: Int): CatalogPage = page(page, pageTarget, maxRounds)

    fun page(page: Int, target: Int, roundsLimit: Int = maxRounds): CatalogPage = synchronized(cursor) {
        require(page in 1..100)
        pageCache[page]?.let { return@synchronized it }
        if (page == cursor.lastPage) return@synchronized checkNotNull(cursor.lastResult)
        if (page != cursor.expectedPage) throw IOException("推荐已刷新，请重新获取")

        val watched = runCatching { history() }.getOrDefault(RecommendationSeen())
        val collected = linkedMapOf<String, Series>()
        var rounds = 0
        while (collected.size < target && rounds < roundsLimit) {
            rounds++
            var roundComplete = false
            var lastProblem: IOException? = null
            for (attempt in 0 until 3) {
                val signed = !cursor.unsignedFallback
                val identity = if (signed) {
                    playbackSession.profile(accountHttp)
                } else {
                    null
                }
                val request = buildRequest(attempt, identity)
                val result = try {
                    RequestScope.execute(accountHttp.newCall(request)) { response ->
                        JSONObject(feedResponse(response))
                    }
                } catch (problem: IOException) {
                    lastProblem = problem
                    if (problem is InterruptedIOException) throw problem
                    continue
                }
                val parsed = try {
                    if (cursor.cellFlow != null && !cursor.unsignedFallback) parseCell(result) else parse(result)
                } catch (problem: IOException) {
                    lastProblem = problem
                    val code = result.optInt("code", -1)
                    if (signed && code == 110) {
                        cursor.unsignedFallback = true
                        cursor.restartServer()
                        continue
                    }
                    if (code != 0 && cursor.session.isNotEmpty()) {
                        cursor.restartServer()
                        continue
                    }
                    if (collected.isNotEmpty()) break
                    throw problem
                }

                val nextSession = parsed.session.ifBlank { cursor.session }
                val discoveredFlow =
                    if (!cursor.unsignedFallback && cursor.cellFlow == null) cellFlow(result) else null
                cursor.offset = when {
                    cursor.cellFlow != null && !cursor.unsignedFallback -> {
                        val next = result.getJSONObject("data").optLong("next_offset", -1)
                        if (next <= cursor.offset || next > 1_000_000)
                            throw IOException("推荐续页游标未前进，请重新获取")
                        next.toInt()
                    }
                    discoveredFlow != null -> 0
                    else -> cursor.offset + maxOf(1, rawVideoCount(result))
                }
                cursor.session = nextSession
                if (discoveredFlow != null) cursor.cellFlow = discoveredFlow

                val seen = cursor.seenIds()
                val seenFamilies = cursor.seenFamilyKeys()
                val fresh = parsed.items.filterNot {
                    it.id in seen || recommendationFamilyKey(it.title) in seenFamilies
                }
                cursor.remember(parsed.seenIds)
                cursor.rememberFamilies(parsed.seenFamilies)
                fresh.forEach { item ->
                    cursor.markSeen(item.id)
                    collected.putIfAbsent(item.id, item)
                }
                runCatching { seenStore.save(cursor.snapshot()) }
                roundComplete = true
                break
            }
            if (!roundComplete) {
                if (collected.isNotEmpty()) break
                throw lastProblem ?: IOException("推荐加载失败，请稍后重试")
            }
            // First entry only needs one fresh row to start playing. Stop after the
            // first round that already produced an unseen item instead of spending
            // another 2s server round just to fill PAGE_TARGET. If the round only
            // produced already-watched rows, keep going so the demotion still has a
            // fresh row to put in front.
            if (page == 1 && target <= 2 && collected.isNotEmpty() &&
                collected.values.none { it.isWatched(watched) }) break
        }
        if (collected.isEmpty()) throw NoNewRecommendationsException(cursor.seenIds().size)
        val result = CatalogPage(
            RecommendationRanking.demoteWatched(
                collected.values.toList(),
                watched.ids,
                watched.families,
            ),
            true,
        )
        cursor.expectedPage = page + 1
        cursor.lastPage = page
        cursor.lastResult = result
        pageCache[page] = result
        result
    }

    private fun Series.isWatched(watched: RecommendationSeen): Boolean =
        id in watched.ids || recommendationFamilyKey(title) in watched.families

    private fun buildRequest(
        attempt: Int,
        identity: PlaybackDeviceSession.Profile?,
    ): Request {
        val signed = identity != null
        val flow = if (signed) cursor.cellFlow else null
        val host = FEED_HOSTS[attempt % FEED_HOSTS.size]
        val path = if (flow == null) "/reading/bookapi/bookmall/tab/v1/"
        else "/reading/bookapi/bookmall/cell/change/v1/"
        val version = if (signed) "74332" else "73532"
        val params = linkedMapOf(
            "aid" to "8662",
            "app_name" to "novelread",
            "channel" to "update_64",
            "device_platform" to "android",
            "os" to "android",
            "ssmix" to "a",
            "device_type" to "25053RT47C",
            "device_brand" to "Redmi",
            "language" to "zh",
            "os_api" to "36",
            "os_version" to "16",
            "resolution" to "1280*2772",
            "dpi" to "520",
            "ac" to "wifi",
        ).apply {
            val allowed = setOf(
                "channel", "device_platform", "os", "ssmix", "device_type", "device_brand",
                "language", "os_api", "os_version", "resolution", "dpi", "ac",
            )
            putAll(account.device.filterKeys { it in allowed })
            put("version_code", version)
            put("version_name", if (signed) "7.4.3.32" else "7.3.5.32")
            put("manifest_version_code", version)
            put("update_version_code", version)
            put("tab_type", "16")
            put("bottom_tab_type", "7")
            put("landing_bottom_tab_type", "7")
            put("offset", cursor.offset.toString())
            put("client_req_type", if (cursor.offset == 0) "1" else "2")
            put("_rticket", clock().toString())
            if (cursor.session.isNotEmpty()) put("session_id", cursor.session)
            if (flow != null) {
                put("cell_id", flow.cellId)
                put("plan_id", flow.planId)
                put("version_tag", flow.versionTag)
                put("client_template", "7")
                put("change_type", "0")
                put("client_req_type", "2")
                put("filter_ids", cursor.seenIds().joinToString(","))
            }
        }

        if (identity != null) {
            val base = "$host$path"
            val values = identity.values + params + mapOf("pv_player" to "74332")
            val signature = identity.recommendationSigner(clock, values)
                .signPlayback(base, values, null, FEED_UA)
            val query = signature.url.substringAfter('?', "")
            val ticket = query.split('&')
                .firstOrNull { it.startsWith("_rticket=") }
                ?.substringAfter('=')
                ?.toLongOrNull()
            val headers = linkedMapOf(
                "User-Agent" to FEED_UA,
                "Accept" to "application/json",
                "X-XS-From-Web" to "0",
                "Sdk-Version" to "2",
            )
            headers.putAll(
                if (ticket != null) PlayerSigner.headers(query, null, ts = ticket / 1000, ticket = ticket)
                else PlayerSigner.headers(query, null)
            )
            headers["Cookie"] = account.cookie.ifBlank { identity.cookie }
            return Request.Builder().url(signature.url).apply {
                headers.forEach { (key, value) -> header(key, value) }
            }.build()
        }

        val url = "$host$path".toHttpUrl().newBuilder().apply {
            params.forEach { (key, value) -> addQueryParameter(key, value) }
        }.build()
        return Request.Builder().url(url)
            .header("User-Agent", LEGACY_UA)
            .header("Accept", "application/json")
            .header("X-XS-From-Web", "0")
            .header("Sdk-Version", "2")
            .header("Cookie", account.cookie)
            .build()
    }

    companion object {
        // The TV feed only needs a couple of entries to start playing. With the
        // landscape-AI filter one 6-row server round usually yields 2-4 eligible
        // items, so a target of 4 meant 3-4 serial rounds (11s on S621) before
        // the first frame; 2 plays after one round and the next page fills in.
        private const val PAGE_TARGET = 2
        private const val MAX_ROUNDS = 4
        private const val FEED_UA =
            "com.phoenix.read/74332 (Linux; U; Android 16; zh_CN; 25053RT47C; Build/BP2A.250605.031.A3)"
        private const val LEGACY_UA =
            "com.dragon.read/73532 (Linux; U; Android 16; zh_CN; 25053RT47C)"
        private const val FEED_RESPONSE_LIMIT = 16 * 1024 * 1024L
        private val FEED_HOSTS = listOf(
            "https://api5-normal-sinfonlinea.fqnovel.com",
            "https://api5-normal-hl.fqnovel.com",
            "https://api5-normal-lf.fqnovel.com",
        )

        internal fun feedResponse(response: okhttp3.Response): String {
            if (!response.isSuccessful) throw IOException("推荐请求失败（HTTP ${response.code}）")
            val body = response.body ?: throw IOException("推荐接口响应为空")
            if (body.contentLength() > FEED_RESPONSE_LIMIT) throw IOException("推荐接口响应过大")
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            body.byteStream().use { input ->
                while (out.size() <= FEED_RESPONSE_LIMIT) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                }
            }
            val text = out.toByteArray().toString(Charsets.UTF_8)
            if (text.isBlank()) throw IOException("推荐接口返回空响应，请稍后重试")
            return text
        }

        private fun cellFlow(result: JSONObject): RecommendationCursor.CellFlow? {
            val tab = result.optJSONObject("data")?.optJSONArray("tab_item")?.objects()
                ?.firstOrNull { it.str("tab_type") == "16" } ?: return null
            if (!tab.optBoolean("bottom_unlimited") || tab.optInt("client_template", -1) != 7) return null
            val cellId = tab.optJSONArray("cell_data")?.optJSONObject(0)?.let {
                it.str("cell_id_str").ifBlank { it.str("cell_id") }
            }.orEmpty()
            val planId = tab.str("bookstore_id")
            val version = tab.str("version_tag")
            if (!cellId.matches(Regex("[1-9][0-9]{0,29}")) ||
                !planId.matches(Regex("[1-9][0-9]{0,29}")) ||
                version.length > 4096 ||
                version.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
            return RecommendationCursor.CellFlow(cellId, planId, version)
        }

        internal fun parseCell(result: JSONObject): RecommendationPage {
            if (result.optInt("code", -1) != 0)
                throw IOException("推荐续刷暂不可用（错误码 ${result.optInt("code", -1)}）")
            val data = result.optJSONObject("data") ?: throw IOException("推荐续刷数据格式已变化")
            val view = data.optJSONObject("cell_view") ?: throw IOException("推荐续刷单元缺失")
            val cell = if (view.has("cell_data")) view else JSONObject().put("cell_data", JSONArray().put(view))
            val tab = JSONObject().put("tab_type", 16).put("session_id", data.str("session_id"))
                .put("cell_data", JSONArray().put(cell))
            val normalized = JSONObject().put("code", 0)
                .put("data", JSONObject().put("tab_item", JSONArray().put(tab)))
            return parse(normalized)
        }

        internal fun rawVideoCount(result: JSONObject): Int {
            val tab = result.optJSONObject("data")?.optJSONArray("tab_item")?.objects()
                ?.firstOrNull { it.str("tab_type") == "16" } ?: return 0
            val cells = tab.optJSONArray("cell_data") ?: return 0
            var count = 0
            for (index in 0 until cells.length()) {
                val inner = cells.optJSONObject(index)?.optJSONArray("cell_data") ?: continue
                for (row in 0 until inner.length()) {
                    count += inner.optJSONObject(row)?.optJSONArray("video_data")?.length() ?: 0
                }
            }
            return count
        }

        internal fun parse(result: JSONObject): RecommendationPage {
            if (result.optInt("code", -1) != 0)
                throw IOException("推荐暂不可用（错误码 ${result.optInt("code", -1)}），请稍后刷新")
            val tab = result.optJSONObject("data")?.optJSONArray("tab_item")?.objects()
                ?.firstOrNull { it.str("tab_type") == "16" }
                ?: throw IOException("推荐数据格式已变化")
            val session = tab.str("session_id")
            if (session.length > 4096 || session.any { it == '\r' || it == '\n' || it == '\u0000' })
                throw IOException("推荐分页标记无效")
            val rows = tab.optJSONArray("cell_data")?.objects().orEmpty().flatMap { cell ->
                cell.optJSONArray("cell_data")?.objects().orEmpty().flatMap { card ->
                    card.optJSONArray("video_data")?.objects().orEmpty().map {
                        it.optJSONObject("video_detail") ?: it
                    }
                }
            }
            val entries = rows.mapNotNull { row ->
                val id = row.str("series_id").ifBlank { row.str("book_id") }
                val title = row.str("series_title")
                    .ifBlank { row.str("book_name") }
                    .ifBlank { row.str("title") }
                if (!id.matches(Regex("[0-9]{1,30}")) || title.isBlank()) null
                else {
                    val count = row.optInt("episode_cnt")
                    row to Series(
                        id,
                        title,
                        coverUrl(row.str("series_cover").ifBlank { row.str("cover") }),
                        row.str("series_intro").ifBlank { row.str("video_desc") },
                        if (count > 0) "共 $count 集" else "",
                        landscape = vertical(row)?.let { !it },
                    )
                }
            }.distinctBy { it.second.id }
            if (entries.isEmpty()) throw IOException("推荐未返回可播放的剧集，请刷新重试")
            return RecommendationPage(
                // TV feed = landscape AI dramas only: ai_usage_type==1 is the
                // server's own flag (real dramas answer 0, novels answer null);
                // vertical==true is dropped and unknown orientation is dropped
                // too, because a portrait row without the flag must not leak in.
                items = entries.filter { (row, series) -> aiDrama(row) && series.landscape == true }.map { it.second },
                session = session,
                seenIds = entries.map { it.second.id },
                seenFamilies = entries.map { recommendationFamilyKey(it.second.title) }
                    .filter { it.isNotBlank() }
                    .distinct(),
            )
        }

        /** `ai_usage_type==1` marks an AI drama; 0 is a live-action drama. */
        private fun aiDrama(row: JSONObject): Boolean = when (val value = row.opt("ai_usage_type")) {
            is Number -> value.toInt() == 1
            is String -> value.trim() == "1"
            else -> false
        }

        /**
         * The account feed marks each series' orientation on its first video. Missing
         * metadata stays eligible: several server variants omit the flag, while a
         * TV-only feed must not become empty because of an unknown value.
         */
        private fun vertical(row: JSONObject): Boolean? {
            val videos = row.optJSONArray("video_list")?.objects().orEmpty()
            for (video in videos) {
                flag(video.opt("vertical"))?.let { return it }
            }
            return flag(row.opt("vertical"))
        }

        private fun flag(value: Any?): Boolean? = when (value) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> when (value.trim().lowercase()) {
                "true", "1", "vertical", "portrait" -> true
                "false", "0", "horizontal", "landscape" -> false
                else -> null
            }
            else -> null
        }
    }
}
