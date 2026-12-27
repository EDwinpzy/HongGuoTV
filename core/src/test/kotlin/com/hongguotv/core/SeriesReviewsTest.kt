package com.hongguotv.core

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SeriesReviewsTest {
    private fun reviewJson(
        id: String,
        text: String = "很好看",
        groupId: String = "7677801492920667198",
        status: Any? = 1,
        score: Any = "10",
        digg: Long = 12,
        reply: Long = 3,
        ts: Long = 1_788_627_365L,
        avatar: String = "http://p3-reading-sign.fqnovelpic.com/avatar.jpeg?x-signature=abc",
    ): JSONObject {
        val common = JSONObject()
            .put("group_id", groupId)
            .put("create_timestamp", ts)
            .put("content", JSONObject().put("text", text))
            .put(
                "user_info",
                JSONObject().put(
                    "base_info",
                    JSONObject().put("user_name", "用户昵称$id").put("user_avatar", avatar),
                ),
            )
        if (status != null) common.put("status", status)
        return JSONObject().put("data_type", 4).put(
            "comment",
            JSONObject()
                .put("comment_id", id)
                .put("common", common)
                .put("stat", JSONObject().put("digg_count", digg).put("reply_count", reply))
                .put(
                    "expand",
                    JSONObject().put("score", score).put("score_suffix_text", "观看26分钟后点评"),
                ),
        )
    }

    private fun envelope(
        rows: JSONArray,
        cursor: String = """{"session_id":"s1","offset":20}""",
        hasMore: Boolean = true,
        total: Long = 5334,
        code: Int = 0,
    ) = JSONObject()
        .put("code", code)
        .put(
            "data",
            JSONObject()
                .put("data_list", rows)
                .put(
                    "common_list_info",
                    JSONObject().put("cursor", cursor).put("has_more", hasMore).put("total", total),
                )
                .put("extra", JSONObject().put("credibility_score", 9.5).put("credibility_score_count", 30743)),
        )

    @Test
    fun `parses reviews with score likes replies author and meta`() {
        val rows = JSONArray().put(reviewJson("r1"))
        val page = SeriesReviewParser.parse(envelope(rows), "7677801492920667198", "")

        assertEquals(1, page.items.size)
        val item = page.items.single()
        assertEquals("r1", item.id)
        assertEquals("用户昵称r1", item.userName)
        assertEquals("很好看", item.text)
        assertEquals(10.0, item.score, 0.001)
        assertEquals("观看26分钟后点评", item.scoreNote)
        assertEquals(12L, item.diggCount)
        assertEquals(3L, item.replyCount)
        assertEquals(1_788_627_365L, item.createTimeSeconds)
        assertEquals("https://p3-reading-sign.fqnovelpic.com/avatar.jpeg?x-signature=abc", item.avatar)
        assertEquals(5334L, page.total)
        assertEquals(9.5, page.rating, 0.001)
        assertEquals(30743L, page.ratingCount)
        assertTrue(page.hasMore)
        assertEquals("""{"session_id":"s1","offset":20}""", page.cursor)
    }

    @Test
    fun `filters mismatched groups non-visible status duplicates and blank text`() {
        val rows = JSONArray()
            .put(reviewJson("dup", "第一条"))
            .put(reviewJson("dup", "重复id"))
            .put(reviewJson("other-group", "别的剧", groupId = "9999999999999999999"))
            .put(reviewJson("hidden", "已下架", status = 2))
            .put(reviewJson("blank", "   \n  "))
            .put(reviewJson("ok", "保留我", status = null))
        val page = SeriesReviewParser.parse(envelope(rows), "7677801492920667198", "")

        assertEquals(listOf("dup", "ok"), page.items.map { it.id })
        assertEquals(listOf("第一条", "保留我"), page.items.map { it.text })
    }

    @Test
    fun `cursor must advance and hasMore false ends paging`() {
        val sameCursor = """{"session_id":"s1","offset":20}"""
        val stalled = SeriesReviewParser.parse(
            envelope(JSONArray().put(reviewJson("r1")), cursor = sameCursor, hasMore = true),
            "7677801492920667198",
            requestedCursor = sameCursor,
        )
        assertFalse(stalled.hasMore)

        val last = SeriesReviewParser.parse(
            envelope(JSONArray().put(reviewJson("r1")), cursor = "next", hasMore = false),
            "7677801492920667198",
            requestedCursor = "",
        )
        assertFalse(last.hasMore)
    }

    @Test
    fun `non-zero business code throws IOException`() {
        assertThrows(IOException::class.java) {
            SeriesReviewParser.parse(JSONObject().put("code", 103001).put("message", "参数错误"), "123456", "")
        }
    }

    @Test
    fun `emoticons and control characters are cleaned`() {
        val text = "好看[爱心]\u0000\u2028第二行\n\n\n\n第三行"
        val page = SeriesReviewParser.parse(
            envelope(JSONArray().put(reviewJson("r1", text))),
            "7677801492920667198",
            "",
        )
        assertEquals("好看❤️\n第二行\n\n第三行", page.items.single().text)
    }

    @Test
    fun `unsigned byteimg heic avatar becomes jpeg while signed heic is untouched`() {
        assertEquals(
            "https://p3-novel.byteimg.com/img/novel-static/abc~tplv-obj.image",
            SeriesReviewFormat.avatarUrl("http://p3-novel.byteimg.com/img/novel-static/abc~tplv-obj.heic"),
        )
        val signed = "https://p3-reading-sign.fqnovelpic.com/novel-pic/abc~tplv-obj.heic?x-signature=xyz"
        assertEquals(signed, SeriesReviewFormat.avatarUrl(signed))
        assertEquals("", SeriesReviewFormat.avatarUrl("ftp://bad/avatar"))
    }

    @Test
    fun `count score and relative time labels`() {
        assertEquals("0", SeriesReviewFormat.formatCount(0))
        assertEquals("5334", SeriesReviewFormat.formatCount(5334))
        assertEquals("1.2万", SeriesReviewFormat.formatCount(12_345))
        assertEquals("1万", SeriesReviewFormat.formatCount(10_000))
        assertEquals("12.3万", SeriesReviewFormat.formatCount(123_456))
        assertEquals("533.4万", SeriesReviewFormat.formatCount(5_334_000))
        assertEquals("9.5", SeriesReviewFormat.scoreLabel(9.5))
        assertEquals("10", SeriesReviewFormat.scoreLabel(10.0))
        assertEquals("", SeriesReviewFormat.scoreLabel(0.0))

        val now = 1_788_627_365_000L
        assertEquals("刚刚", SeriesReviewFormat.relativeTime(1_788_627_360L, now))
        assertEquals("5分钟前", SeriesReviewFormat.relativeTime(1_788_627_365L - 300, now))
        assertEquals("2小时前", SeriesReviewFormat.relativeTime(1_788_627_365L - 7_200, now))
        assertEquals("3天前", SeriesReviewFormat.relativeTime(1_788_627_365L - 259_200, now))
    }
}
