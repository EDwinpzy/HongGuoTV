// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AppSearchTest {
    @Test fun liveSearchReturnsDistinctPagesAndEnhancedResults() {
        org.junit.Assume.assumeTrue(System.getenv("HONGGUOTV_LIVE_PROBE") == "1")
        val repo = ContentRepository()
        val firstPage = repo.search("总裁")
        assertTrue(firstPage.hasMore)
        val secondPage = repo.search("总裁", 2)
        val ids = firstPage.items.map { it.id }.toSet()
        val extra = secondPage.items.count { it.id !in ids }
        val enhanced = repo.searchEnhanced("满院亲戚全是上古大妖")
        println("SEARCH first=${ids.size} second=${secondPage.items.size} new=$extra enhanced=${enhanced.items.size}")
        assertTrue(extra > 0)
        assertTrue(enhanced.items.any { it.title.contains("满院亲戚全是上古大妖") })
    }

    private var now = 1_800_000_000_000L
    private val requests = mutableListOf<Request>()

    private fun repository(reply: (Request) -> Pair<Int, String>): ContentRepository {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val (code, body) = reply(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code)
                .message("fixture").body(body.toResponseBody()).build()
        }.build()
        return ContentRepository(client, { now }, PlaybackDeviceSession { DeviceRegister.Registered("123", "456") })
    }

    private val first = """{"code":0,"data":{"search_tabs":[
        {"tab_type":19,"data":[]},
        {"tab_type":11,"search_id":"s1","passback":"abc+/=","next_offset":17,"has_more":1,"data":[
            {"video_data":[{"series_id":"11","series_name":"<em>星河</em>第一季","episode_cnt":30},
                           {"series_id":"22","series_name":"星河第二季"}]},
            {"lynx_data":{"cell_data":[{"video_data":{"series_id":"11","title":"重复"}}]}}
        ]}]}}"""

    @Test fun web444FallsBackOnceAndKeepsSeasonsAndServerCursor() {
        val nested = JSONObject.quote("""{"cell_data":[{"book_id":"33","video_data":{"title":"星河第三季"}}]}""")
        val repo = repository { request ->
            if (request.url.encodedPath == "/api/search/result") 444 to ""
            else if (request.url.queryParameter("offset") == "0") 200 to first
            else 200 to """{"code":0,"search_tabs":[{"tab_type":11,"has_more":false,"data":[{"lynx_data":$nested}]}]}"""
        }
        val page = repo.search("星河")
        assertEquals(listOf("星河第一季", "星河第二季"), page.items.map { it.title })
        assertEquals("全 30 集", page.items.first().badge)
        assertTrue(page.hasMore)
        val second = repo.search("星河", 2)
        assertEquals("33", second.items.single().id)
        assertFalse(second.hasMore)
        assertEquals(3, requests.size)
        val url = requests.last().url
        assertEquals("/reading/bookapi/search/tab/v", url.encodedPath)
        assertEquals("星河", url.queryParameter("query"))
        assertEquals("s1", url.queryParameter("search_id"))
        assertEquals("abc+/=", url.queryParameter("passback"))
        assertEquals("17", url.queryParameter("offset"))
        assertTrue(repo.search("星河", 3).items.isEmpty())
        assertEquals(3, requests.size)
    }

    @Test fun expiredCursorIsNotReusedAndNewWebSearchClearsIt() {
        var healthy = false
        val repo = repository {
            if (healthy) 200 to """{"searchList":[{"series_id":"99","title":"新版"}]}"""
            else if (it.url.encodedPath == "/api/search/result") 444 to ""
            else 200 to first
        }
        repo.search("星河")
        now += 300_001
        assertThrows(SearchSessionExpiredException::class.java) { repo.search("星河", 2) }
        healthy = true
        assertEquals("99", repo.search("星河").items.single().id)
        assertEquals("99", repo.search("星河", 2).items.single().id)
        assertEquals("/api/search/result", requests.last().url.encodedPath)
    }

    @Test fun missingTabFailsInsteadOfShowingUnrelatedContent() {
        val repo = repository {
            if (it.url.encodedPath == "/api/search/result") 444 to ""
            else 200 to """{"code":0,"search_tabs":[{"tab_type":11,"data":[]}]}"""
        }
        assertThrows(IOException::class.java) { repo.search("星河", type = ContentType.COMIC) }
        assertEquals("19", requests.last().url.queryParameter("tab_type"))
    }
}
