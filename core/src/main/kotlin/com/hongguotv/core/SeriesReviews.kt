// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.roundToInt
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** One whole-series review ("剧评"), distinct from episode-timeline danmaku. */
data class SeriesReview(
    val id: String,
    val userName: String,
    val avatar: String,
    val text: String,
    val score: Double,
    val scoreNote: String,
    val diggCount: Long,
    val replyCount: Long,
    val createTimeSeconds: Long,
)

data class SeriesReviewPage(
    val items: List<SeriesReview>,
    val cursor: String,
    val hasMore: Boolean,
    val total: Long,
    val rating: Double,
    val ratingCount: Long,
)

/** Pure display helpers for the detail-page review section. */
object SeriesReviewFormat {
    fun formatCount(value: Long): String {
        val count = value.coerceAtLeast(0L)
        if (count < 10_000L) return count.toString()
        val tenths = ((count + 500L) / 1_000L).toInt()
        return if (tenths % 10 == 0) "${tenths / 10}万" else "${tenths / 10}.${tenths % 10}万"
    }

    fun scoreLabel(score: Double): String {
        if (!score.isFinite() || score <= 0.0 || score > 10.0) return ""
        val rounded = score.roundToInt()
        return if (abs(score - rounded) < 0.05) rounded.toString()
        else String.format(Locale.CHINA, "%.1f", score)
    }

    fun relativeTime(createTimeSeconds: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (createTimeSeconds <= 0L) return ""
        val diffMs = (nowMs - createTimeSeconds * 1000L).coerceAtLeast(0L)
        val minutes = diffMs / 60_000L
        val hours = diffMs / 3_600_000L
        val days = diffMs / 86_400_000L
        return when {
            minutes < 1L -> "刚刚"
            hours < 1L -> "${minutes}分钟前"
            days < 1L -> "${hours}小时前"
            days < 30L -> "${days}天前"
            else -> SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).format(Date(createTimeSeconds * 1000L))
        }
    }

    /**
     * Avatar URLs must use HTTPS (cleartext to fqnovelpic is blocked by networkSecurityConfig).
     * Signed HEIC URLs keep their extension because the signature covers it; unsigned byteimg
     * `.heic` templates are switched to JPEG `.image` so pre-API-28 TVs can decode them too.
     */
    fun avatarUrl(raw: String): String {
        val cleaned = cleanUrl(raw).trim()
        val https = when {
            cleaned.startsWith("http://", ignoreCase = true) -> "https://" + cleaned.substring(7)
            cleaned.startsWith("https://", ignoreCase = true) -> cleaned
            else -> return ""
        }
        val host = runCatching { java.net.URI(https).host.orEmpty() }.getOrDefault("")
        val withoutQuery = https.substringBefore('?')
        return if (
            host.endsWith("byteimg.com") &&
                !https.contains("x-signature=", ignoreCase = true) &&
                withoutQuery.endsWith(".heic", ignoreCase = true)
        ) {
            withoutQuery.dropLast(5) + ".image"
        } else https
    }
}

internal object SeriesReviewParser {
    private const val MAX_TEXT_CHARS = 2000
    private const val MAX_CURSOR_CHARS = 8192

    fun parse(root: JSONObject, seriesId: String, requestedCursor: String): SeriesReviewPage {
        val code = root.optInt("code", root.optInt("Code", -1))
        if (code != 0) throw IOException("剧评接口暂不可用（$code）")
        val data = root.optJSONObject("data") ?: throw IOException("剧评响应缺少数据")
        val info = data.optJSONObject("common_list_info")
        val rows = data.optJSONArray("data_list") ?: JSONArray()
        val items = ArrayList<SeriesReview>()
        val seen = HashSet<String>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val comment = row.optJSONObject("comment") ?: continue
            val common = comment.optJSONObject("common") ?: continue
            if (statusOf(common, "status") != 1 || statusOf(comment, "status") != 1) continue
            val groupId = common.str("group_id")
            if (groupId.isNotEmpty() && groupId != seriesId) continue
            val id = comment.str("comment_id").ifEmpty { common.str("comment_id") }
            if (id.isEmpty() || id.length > 120 || !seen.add(id)) continue
            val rawText = common.optJSONObject("content")?.str("text").orEmpty()
            val text = cleanReviewText(rawText)
            if (text.isEmpty()) continue
            val base = common.optJSONObject("user_info")?.optJSONObject("base_info")
            val avatar = SeriesReviewFormat.avatarUrl(
                base?.str("expand_user_avatar").orEmpty().ifEmpty { base?.str("user_avatar").orEmpty() }
            )
            val expand = comment.optJSONObject("expand")
            val score = expand?.optDouble("score", 0.0) ?: 0.0
            val stat = comment.optJSONObject("stat")
            val rawTime = common.optLong("create_timestamp", 0L)
            items.add(
                SeriesReview(
                    id = id,
                    userName = base?.str("user_name").orEmpty().take(60).ifEmpty { "红果用户" },
                    avatar = avatar,
                    text = text,
                    score = if (score.isFinite() && score in 0.0..10.0) score else 0.0,
                    scoreNote = expand?.str("score_suffix_text").orEmpty().take(60),
                    diggCount = stat?.optLong("digg_count", 0L)?.coerceAtLeast(0L) ?: 0L,
                    replyCount = stat?.optLong("reply_count", 0L)?.coerceAtLeast(0L) ?: 0L,
                    createTimeSeconds = (if (rawTime > 10_000_000_000L) rawTime / 1000L else rawTime).coerceAtLeast(0L),
                )
            )
        }
        val nextCursor = info?.str("cursor").orEmpty().let { if (it.length <= MAX_CURSOR_CHARS) it else "" }
        val extra = data.optJSONObject("extra")
        val rating = extra?.optDouble("credibility_score", 0.0) ?: 0.0
        return SeriesReviewPage(
            items = items,
            cursor = nextCursor,
            hasMore = info?.optBoolean("has_more", false) == true &&
                nextCursor.isNotBlank() && nextCursor != requestedCursor,
            total = info?.optLong("total", 0L)?.coerceAtLeast(0L) ?: 0L,
            rating = if (rating.isFinite() && rating in 0.0..10.0) rating else 0.0,
            ratingCount = extra?.optLong("credibility_score_count", 0L)?.coerceAtLeast(0L) ?: 0L,
        )
    }

    private fun statusOf(obj: JSONObject, key: String): Int {
        if (!obj.has(key) || obj.isNull(key)) return 1
        val raw = obj.opt(key)
        return (raw as? Number)?.toInt() ?: raw?.toString()?.toIntOrNull() ?: 1
    }

    private fun cleanReviewText(raw: String): String {
        val normalized = buildString(raw.length) {
            for (ch in raw) {
                when {
                    ch == '\r' || ch == '\u2028' || ch == '\u2029' -> append('\n')
                    ch == '\n' || ch == '\t' || !ch.isISOControl() -> append(ch)
                    else -> append(' ')
                }
            }
        }.trim()
        val collapsed = normalized
            .replace(Regex(" *\\n *"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
        val mapped = DanmakuRepository.mapEmoticons(collapsed)
        return if (mapped.length > MAX_TEXT_CHARS) mapped.take(MAX_TEXT_CHARS) + "…" else mapped
    }
}

/**
 * Whole-series review list client ("剧评"):
 * POST /novel/commentapi/comment/list/{seriesID}/v1/ with the comment signature chain.
 * Official parameters verified live: comment_source=1, server_channel=34, group_type=1,
 * comment_type=2, sort=1. Never accepts account credentials or writes comments.
 */
internal class SeriesReviewRepository(
    private val http: OkHttpClient,
    private val transport: AppApiTransport,
    private val signer: DanmakuSigner = DanmakuSigner(),
) {
    fun page(seriesId: String, cursor: String = ""): SeriesReviewPage {
        require(seriesId.matches(Regex("[0-9]{1,30}")) && seriesId.any { it != '0' }) { "剧集编号无效" }
        require(cursor.length <= 8192 && !cursor.any { it == '\r' || it == '\n' || it == '\u0000' }) { "剧评游标无效" }
        val payload = JSONObject()
            .put("comment_source", 1).put("server_channel", 34)
            .put("group_id", seriesId).put("group_type", 1)
            .put("comment_type", 2).put("sort", 1).put("count", 20)
            .put("cursor", cursor).put("aid", 8662).put("compliance_status", 0)
            .put(
                "business_param",
                JSONObject().put("book_id", seriesId).put("need_count", cursor.isEmpty()),
            )
        val body = payload.toString().toByteArray(Charsets.UTF_8)
        val query = transport.encodeQuery(transport.queryProfile())
        val signed = signer.sign(query)
        val builder = Request.Builder()
            .url("${AppApiTransport.APP_BASE}/novel/commentapi/comment/list/$seriesId/v1/?$query")
            .header("User-Agent", transport.userAgent)
            .header("Accept", "application/json")
            .header("X-XS-From-Web", "0").header("Sdk-Version", "2")
            .header("Comment-Source", "1").header("Server-Channel", "34")
            .header("X-SS-STUB", "")
        for ((key, value) in signed.headers) builder.header(key, value)
        builder.post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        val call = http.newCall(builder.build()).apply {
            timeout().timeout(10, TimeUnit.SECONDS)
        }
        return RequestScope.execute(call) { response ->
            if (!response.isSuccessful) throw IOException("剧评接口请求失败（HTTP ${response.code}）")
            val text = response.body?.string() ?: throw IOException("剧评接口响应为空")
            if (text.isBlank()) throw IOException("剧评接口返回空数据")
            val root = try {
                JSONObject(text)
            } catch (error: Exception) {
                throw IOException("剧评接口返回格式异常", error)
            }
            SeriesReviewParser.parse(root, seriesId, cursor)
        }
    }
}
