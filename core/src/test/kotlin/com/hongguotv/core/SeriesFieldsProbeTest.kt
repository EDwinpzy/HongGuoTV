package com.hongguotv.core

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * JVM live probe: does the official App payload actually carry the series-level
 * fields the reverse-engineered 7.3.9.32 client reads (`is_multi_season`,
 * `season_index`, `related_album_id`, `video_detail_list`)?
 *
 * Two channels are dumped raw (no repository parsing in between):
 *  - the App detail POST `/novel/player/multi_video_detail/preload/v1` (v5 signature)
 *  - the plan cell this repository parses for seasons (`show_type=547` 相关作品)
 *
 * Run manually (hits the live API):
 *   .\gradlew.bat :core:test --tests "com.hongguotv.core.SeriesFieldsProbeTest"
 */
class SeriesFieldsProbeTest {
    private val detailPath = "/novel/player/multi_video_detail/preload/v1"
    private val planHosts = listOf(
        "api5-normal-sinfonlinec.fqnovel.com",
        "api5-normal-hl.fqnovel.com",
        "api5-normal-lf.fqnovel.com",
    )
    private val interesting = Regex("season|album|multi|series_group|related|tag", RegexOption.IGNORE_CASE)

    private fun gzip(data: ByteArray): ByteArray =
        java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.GZIPOutputStream(out).use { it.write(data) }
        }.toByteArray()

    private fun md5(data: ByteArray): String =
        java.security.MessageDigest.getInstance("MD5").digest(data).joinToString("") { "%02X".format(it) }

    /** Same query profile ContentRepository.appDetail sends. */
    private fun query(profile: PlaybackDeviceSession.Profile): LinkedHashMap<String, String> = linkedMapOf(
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

    private fun send(http: OkHttpClient, url: String, headers: Map<String, String>, body: ByteArray?): String {
        val builder = Request.Builder().url(url)
        for ((key, value) in headers) builder.header(key, value)
        if (body != null) builder.post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        http.newCall(builder.build()).execute().use { response ->
            val bytes = response.body?.bytes() ?: ByteArray(0)
            val text = String(bytes, Charsets.UTF_8)
            println("  HTTP ${response.code} bytes=${bytes.size} content-type=${response.header("Content-Type")}")
            return text
        }
    }

    private fun probeDetail(
        http: OkHttpClient,
        profile: PlaybackDeviceSession.Profile,
        id: String,
        base: String,
        ua: String,
    ): String {
        val now = System.currentTimeMillis()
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
        val gz = gzip(payload.toString().toByteArray(Charsets.UTF_8))
        val signed = Signer.sharedV5 { System.currentTimeMillis() }
            .signPlayback("$base$detailPath", query(profile) + ("_rticket" to now.toString()), gz, now)
        val headers = signed.headers.toMutableMap().apply {
            put("User-Agent", ua)
            put("Accept", "application/json")
            put("Content-Encoding", "gzip")
            put("x-ss-stub", md5(gz))
        }
        println("DETAIL $id host=$base ua=${ua.take(26)}")
        return send(http, signed.url, headers, gz)
    }

    private fun reportDetail(id: String, text: String) {
        if (text.isBlank()) {
            println("  EMPTY BODY")
            return
        }
        val root = runCatching { JSONObject(text) }.getOrNull()
        if (root == null) {
            println("  NON-JSON head=${text.take(200).replace("\n", " ")}")
            return
        }
        println("  root keys=${root.keys().asSequence().toList()}")
        println("  code=${root.optInt("code", root.optInt("Code", -1))} message=${root.optString("message", "")}")
        val data = root.optJSONObject("data")
        if (data == null) {
            println("  no data object")
            return
        }
        println("  data keys=${data.keys().asSequence().toList().take(12)}")
        val entry = data.optJSONObject(id)
            ?: data.keys().asSequence().mapNotNull { data.optJSONObject(it) }.firstOrNull()
        if (entry == null) {
            println("  no entry object")
            return
        }
        println("  entry keys=${entry.keys().asSequence().toList()}")
        val vd = entry.optJSONObject("video_data")
        if (vd == null) {
            println("  no video_data")
            return
        }
        println("  video_data keys=${vd.keys().asSequence().toList()}")
        for (key in listOf(
            "series_id", "series_title", "episode_cnt", "is_multi_season",
            "season_index", "related_album_id", "content_type", "video_platform",
        )) {
            println("    $key = ${vd.opt(key)?.toString()?.take(90)}")
        }
        println("    video_tag_info = ${vd.optJSONObject("video_tag_info")?.toString()?.take(240)}")
        val seasons = vd.optJSONArray("video_detail_list")
        if (seasons == null) {
            println("    video_detail_list = ABSENT")
        } else {
            println("    video_detail_list size=${seasons.length()}")
            for (index in 0 until minOf(seasons.length(), 12)) {
                val row = seasons.optJSONObject(index) ?: continue
                println("      [$index] keys=${row.keys().asSequence().toList()}")
                println(
                    "          series_id=${row.opt("series_id")} title=${row.opt("series_title")} " +
                        "season_index=${row.opt("season_index")} is_multi_season=${row.opt("is_multi_season")} " +
                        "related_album_id=${row.opt("related_album_id")} episode_cnt=${row.opt("episode_cnt")} " +
                        "content_type=${row.opt("content_type")}",
                )
            }
        }
        scan(vd, "video_data", 0)
    }

    /** Prints every scalar whose key mentions season/album/multi/related/tag. */
    private fun scan(node: Any?, path: String, depth: Int) {
        if (depth > 6) return
        when (node) {
            is JSONObject -> node.keys().asSequence().toList().forEach { key ->
                val value = node.opt(key)
                val child = "$path.$key"
                if (interesting.containsMatchIn(key) && value !is JSONObject && value !is JSONArray) {
                    println("    HIT $child = ${value?.toString()?.take(80)}")
                }
                scan(value, child, depth + 1)
            }
            is JSONArray -> for (index in 0 until minOf(node.length(), 5)) {
                scan(node.opt(index), "$path[$index]", depth + 1)
            }
        }
    }

    private fun probePlan(
        http: OkHttpClient,
        appApi: AppApiTransport,
        profile: PlaybackDeviceSession.Profile,
        id: String,
    ) {
        val values = profile.values.toMutableMap().apply {
            putAll(
                mapOf(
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
                    "ts" to (System.currentTimeMillis() / 1000).toString(),
                ),
            )
        }
        for (host in planHosts) {
            val signed = appApi.sign(
                "https://$host/reading/bookapi/plan/v:version/",
                values,
                null,
                VendorConstants.APP_UA,
                versionCode = "72232",
                versionName = "7.2.2.32",
            )
            val headers = signed.headers.toMutableMap()
            if (profile.cookie.isNotBlank()) headers["Cookie"] = profile.cookie
            println("PLAN $id host=$host")
            val text = send(http, signed.url, headers, null)
            if (text.isBlank()) continue
            val root = runCatching { JSONObject(text) }.getOrNull()
            if (root == null) {
                println("  NON-JSON head=${text.take(200).replace("\n", " ")}")
                continue
            }
            if (root.optInt("code", -1) != 0) {
                println("  code=${root.optInt("code", -1)} message=${root.optString("message", "")}")
                continue
            }
            val cells = root.optJSONArray("data") ?: continue
            println("  ROOT interesting-key scan:")
            scan(root, "root", 0)
            for (cellIndex in 0 until cells.length()) {
                val cell = cells.optJSONObject(cellIndex) ?: continue
                println(
                    "  cell[$cellIndex] show_type=${cell.opt("show_type")} cell_name=${cell.opt("cell_name")} " +
                        "keys=${cell.keys().asSequence().toList()}",
                )
                val rows = cell.optJSONArray("video_data") ?: continue
                for (rowIndex in 0 until rows.length()) {
                    val row = rows.optJSONObject(rowIndex) ?: continue
                    println(
                        "    row[$rowIndex] title=${row.opt("title")} series_id=${row.opt("series_id")} " +
                            "season_index=${row.opt("season_index")} content_type=${row.opt("content_type")} " +
                            "episode_cnt=${row.opt("episode_cnt")} disable_play=${row.opt("disable_play")}",
                    )
                    if (rowIndex == 0) {
                        println("      row keys=${row.keys().asSequence().toList()}")
                    }
                    row.optJSONObject("tag_info")?.let {
                        println("      tag_info=${it.toString().take(200)}")
                    }
                    row.optJSONObject("video_detail")?.let { detail ->
                        println("      video_detail keys=${detail.keys().asSequence().toList()}")
                        for (key in detail.keys().asSequence().toList()) {
                            val value = detail.opt(key)
                            if (value !is JSONObject && value !is JSONArray) {
                                println("        video_detail.$key = ${value?.toString()?.take(80)}")
                            }
                        }
                    }
                    row.optJSONObject("subscribe_item")?.let { item ->
                        println("      subscribe_item=${item.toString().take(300)}")
                    }
                    row.optString("recommend_reason_list", "").takeIf { it.isNotBlank() }?.let {
                        println("      recommend_reason_list=${it.take(200)}")
                    }
                }
            }
            return
        }
    }

    /** Website /detail page: does the public router payload carry any season field? */
    private fun probeWeb(http: OkHttpClient, id: String) {
        val request = Request.Builder()
            .url("https://hongguoduanju.com/detail?series_id=$id")
            .header(
                "User-Agent",
                "Mozilla/5.0 (iPhone; CPU iPhone OS 18_7 like Mac OS X) AppleWebKit/605.1.15 " +
                    "(KHTML, like Gecko) Version/26.6 Mobile/15E148 Safari/604.1",
            )
            .header("Referer", "https://hongguoduanju.com/")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .get()
            .build()
        println("WEB $id")
        val html = http.newCall(request).execute().use { response ->
            println("  HTTP ${response.code}")
            response.body?.string().orEmpty()
        }
        val router = runCatching { ContentRepository.extractRouter(html) }.getOrNull()
        if (router == null) {
            println("  no _ROUTER_DATA (bytes=${html.length})")
            return
        }
        val loader = router.optJSONObject("loaderData")
        val page = loader?.keys()?.asSequence()?.mapNotNull { loader.optJSONObject(it) }
            ?.firstOrNull { it.optJSONObject("seriesDetail") != null }
        val detail = page?.optJSONObject("seriesDetail")
        if (detail == null) {
            println("  no seriesDetail")
            return
        }
        println("  seriesDetail keys=${detail.keys().asSequence().toList()}")
        for (key in listOf(
            "series_id", "series_name", "episode_cnt", "is_multi_season",
            "season_index", "related_album_id", "video_tag_info",
        )) {
            println("    $key = ${detail.opt(key)?.toString()?.take(120)}")
        }
        detail.optJSONObject("season_info")?.let { season ->
            println("    season_info = ${season.toString().take(600)}")
        }
        println("  WEB interesting-key scan:")
        scan(router, "router", 0)
    }

    @org.junit.Test
    fun probe() {
        // Live network probe: opt-in only, so `:core:test` never depends on the API.
        org.junit.Assume.assumeTrue(System.getenv("HONGGUOTV_LIVE_PROBE") == "1")
        val http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
        val session = PlaybackDeviceSession()
        val appApi = AppApiTransport(http)
        val profile = session.profile(http)
        println("identity device_id=${profile.values["device_id"]} iid=${profile.values["iid"]}")
        val targets = listOf(
            "7676706788724460568" to "持械入宋：第二季",
            "7701272618401270809" to "穿成反派黄毛，冰川校花赖上我",
            "7689458194980015128" to "伪人降临！我是全场唯一预言家",
            "7503744492189535257" to "出租车诡事",
        )
        // Same-series siblings discovered in the live plan cell above: the
        // series_group_id must be identical across seasons if it is the series key.
        val siblings = listOf(
            "7671966197985856536" to "持械入宋：第一季",
            "7678620970638134334" to "持械入宋：第三季",
            "7720663010133412888" to "持械入宋：第十三季(待上线)",
            "7707216986828196888" to "穿成反派黄毛…第二季",
            "7719415206639569944" to "穿成反派黄毛…第五季(待上线)",
            "7692740758347975705" to "伪人降临…第二季",
            "7715455782216551486" to "伪人降临…第八季(待上线)",
            "7697461280164039704" to "我带特种兵持械入宋(同IP)",
            "7709111180001807422" to "晨晚之间(同IP)",
        )
        for ((id, label) in targets + siblings) {
            println("======== $label ($id) ========")
            if (id in targets.map { it.first }) {
                for ((base, ua) in listOf(
                    "https://reading.snssdk.com" to VendorConstants.VIDEO_UA,
                    "https://api5-normal-sinfonlineb.fqnovel.com" to VendorConstants.PLAYER_UA,
                )) {
                    val text = probeDetail(http, profile, id, base, ua)
                    reportDetail(id, text)
                    if (text.isNotBlank()) break
                }
                probePlan(http, appApi, profile, id)
            }
            probeWeb(http, id)
        }
    }
}
