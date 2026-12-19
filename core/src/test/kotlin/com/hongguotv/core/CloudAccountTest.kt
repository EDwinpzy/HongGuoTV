// Adapted 2026-11-07 from tsukiyo-zero/hongguoTV 0.1.26 (GPL-3.0-only).
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CloudAccountTest {
    private val credentials =
        AccountCredentials("sessionid=test-only", "3012345678901234567", "3012345678901234568")

    private fun http(respond: (Request) -> String) =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(respond(chain.request()).toResponseBody())
                    .build()
            }
            .build()

    @Test
    fun accountSessionRoundTripsWithoutExposingCredentialsInToString() {
        assertEquals(credentials, AccountCredentials.fromJson(credentials.toJson()))
        assertFalse(credentials.toString().contains("test-only"))
    }

    @Test
    fun historyKeepsExactPositionAndNormalizesTimestamp() {
        val rows =
            JSONArray(
                """[{"series_id":"123","vid":"456","vid_index":3,"current_play_time":43210,"current_total_time":90000,"last_watch_time":1792500000}]"""
            )
        val result = CloudAccountClient.parseProgress(rows).single()
        assertEquals(2, result.episodeIndex)
        assertEquals(43210L, result.position)
        assertEquals(90000L, result.duration)
        assertEquals(1792500000000L, result.updatedAt)
    }

    @Test
    fun historyParsesOfficialHistoryShapeAndCover() {
        val rows =
            JSONArray(
                """[{"book_id_str":"123","book_name":"手机看过","thumb_url":"https://example.com/a.jpg","vid":"456","vid_index":4,"current_play_position":32100,"duration":90000,"read_timestamp_ms":1792500000123,"episode_cnt":20}]"""
            )
        val result = CloudAccountClient.parseHistory(rows).single()
        assertEquals("手机看过", result.series.title)
        assertEquals("https://example.com/a.jpg", result.series.cover)
        assertEquals("全 20 集", result.series.badge)
        assertEquals(3, result.episodeIndex)
        assertEquals(32100L, result.position)
        assertEquals(20, result.episodeCount)
        assertEquals(1792500000123L, result.updatedAt)
    }

    @Test
    fun accountProfileRejectsAnonymousFallbackInsteadOfPretendingLoginSucceeded() {
        val client =
            CloudAccountClient(
                http { """{"code":0,"data":{"user_name":"用户12345678","has_set_username":false}}""" }
            )
        assertThrows(IOException::class.java) { client.profile(credentials) }
    }

    @Test
    fun emptyResponseIsAnAccountError() {
        val client = CloudAccountClient(http { "" })
        val failure = assertThrows(IOException::class.java) { client.profile(credentials) }
        assertTrue(failure.message.orEmpty().contains("空响应"))
    }

    @Test
    fun historyEmptyResponsesIdentifyTheFailingStageWithoutLeakingIdentity() {
        for (failureStage in listOf("read_history", "multi-detail")) {
            val client = CloudAccountClient(http { request ->
                when {
                    request.url.encodedPath.contains(failureStage) -> ""
                    request.url.encodedPath.contains("read_history") ->
                        """{"code":0,"data":{"data_list":[{"book_id_str":"123","vid":"456","vid_index":2,"read_timestamp_ms":1792500000000}],"has_more":false}}"""
                    request.url.encodedPath.contains("read_progress") ->
                        """{"code":0,"video_data":[]}"""
                    else -> """{"code":0,"data":[{"book_id":"123","book_name":"剧名"}]}"""
                }
            })
            val error = assertThrows(IOException::class.java) { client.history(credentials) }
            val message = error.message.orEmpty()
            assertTrue(message.contains(if (failureStage == "read_history") "云端观看历史" else "云端剧集资料"))
            assertTrue(message.contains("HTTP 200/0B/h1"))
            assertFalse(message.contains(credentials.cookie))
            assertFalse(message.contains(credentials.deviceId))
            assertFalse(message.contains("https://"))
        }
    }

    @Test
    fun historyLoadsMetadataWithoutLosingPlaybackPosition() {
        val paths = mutableListOf<String>()
        val client =
            CloudAccountClient(
                http { request ->
                    paths += request.url.encodedPath
                    assertEquals("sessionid=test-only", request.header("Cookie"))
                    assertEquals(credentials.deviceId, request.url.queryParameter("device_id"))
                    when {
                        request.url.encodedPath.contains("read_history") ->
                            """{"code":0,"data":{"data_list":[{"book_id_str":"123","book_name":"云端测试剧","thumb_url":"https://example.com/a.jpg","vid":"456","vid_index":2,"current_play_position":12000,"read_timestamp_ms":1792500000000}],"has_more":false}}"""
                        request.url.encodedPath.contains("read_progress") ->
                            """{"code":0,"video_data":[]}"""
                        else -> """{"code":0,"data":[{"book_id":"123","book_name":"云端测试剧"}]}"""
                    }
                }
            )
        val row = client.history(credentials).single()
        assertEquals("云端测试剧", row.series.title)
        assertEquals(12000L, row.position)
        assertEquals("/reading/bookapi/read_history/list/v", paths.first())
        assertTrue(paths.any { it == "/reading/bookapi/read_progress/list/v1/" })
    }

    @Test
    fun historyPagesUntilTheLocalShelfIsCovered() {
        val offsets = mutableListOf<String>()
        val client =
            CloudAccountClient(
                http { request ->
                    if (request.url.encodedPath.contains("read_progress")) {
                        """{"code":0,"video_data":[]}"""
                    } else {
                        offsets += request.url.queryParameter("offset").orEmpty()
                        if (request.url.queryParameter("offset") == "0") {
                            """{"code":0,"data":{"data_list":[
                                {"book_id_str":"1","book_name":"一","thumb_url":"https://example.com/1.jpg","vid":"11","vid_index":1,"current_play_position":1000,"duration":9000,"read_timestamp_ms":1792500000000},
                                {"book_id_str":"2","book_name":"二","thumb_url":"https://example.com/2.jpg","vid":"22","vid_index":1,"current_play_position":2000,"duration":9000,"read_timestamp_ms":1792500001000}
                            ],"has_more":true,"next_offset":2}}"""
                        } else {
                            """{"code":0,"data":{"data_list":[
                                {"book_id_str":"3","book_name":"三","thumb_url":"https://example.com/3.jpg","vid":"33","vid_index":1,"current_play_position":3000,"duration":9000,"read_timestamp_ms":1792500002000}
                            ],"has_more":false}}"""
                        }
                    }
                }
            )
        val rows = client.history(credentials)
        assertEquals(listOf("0", "2"), offsets)
        assertEquals(listOf("3", "2", "1"), rows.map { it.series.id })
    }

    @Test
    fun newerProgressKeepsHistoryMetadata() {
        val client =
            CloudAccountClient(
                http { request ->
                    when {
                        request.url.encodedPath.contains("read_history") ->
                            """{"code":0,"data":{"data_list":[
                                {"book_id_str":"123","book_name":"历史剧名","thumb_url":"https://example.com/a.jpg","vid":"456","vid_index":2,"current_play_position":1000,"duration":90000,"read_timestamp_ms":1792500000000}
                            ],"has_more":false}}"""
                        request.url.encodedPath.contains("read_progress") ->
                            """{"code":0,"video_data":[
                                {"series_id":"123","vid":"789","vid_index":4,"current_play_time":40000,"current_total_time":90000,"read_timestamp_ms":1792500009000}
                            ]}"""
                        else -> error("unexpected metadata request")
                    }
                }
            )
        val row = client.history(credentials).single()
        assertEquals("历史剧名", row.series.title)
        assertEquals("https://example.com/a.jpg", row.series.cover)
        assertEquals("789", row.episodeId)
        assertEquals(3, row.episodeIndex)
        assertEquals(40000L, row.position)
        assertEquals(1792500009000L, row.updatedAt)
    }

    @Test
    fun uploadingProgressUsesCurrentSessionAndOneBasedEpisodeIndex() {
        val paths = mutableListOf<String>()
        val client =
            CloudAccountClient(
                http { request ->
                    paths += request.url.encodedPath
                    assertEquals("api5-normal-sinfonlinea.fqnovel.com", request.url.host)
                    assertEquals("sessionid=test-only", request.header("Cookie"))
                    assertEquals(credentials.deviceId, request.url.queryParameter("device_id"))
                    val buffer = okio.Buffer()
                    request.body!!.writeTo(buffer)
                    val body = JSONObject(buffer.readUtf8())
                    when (request.url.encodedPath) {
                        "/reading/bookapi/read_history/update/v" -> {
                            val history = body.getJSONArray("update_datas").getJSONObject(0)
                            assertEquals(123L, history.getLong("book_id"))
                            assertEquals(456L, history.getLong("vid"))
                            assertEquals(3, history.getInt("vid_index"))
                            assertEquals(43210L, history.getLong("current_play_position"))
                            assertEquals(90000L, history.getLong("duration"))
                            assertEquals(8, history.getInt("episode_cnt"))
                            assertEquals(0, history.getInt("is_multi_season"))
                            assertTrue(history.getBoolean("user_digg") == false)
                            assertTrue(history.getBoolean("meet_guide_comment_tag") == false)
                            assertTrue(history.getBoolean("user_playlet_comment_flag") == false)
                        }
                        "/reading/bookapi/read_progress/upload/v1/" -> {
                            val book = body.getJSONArray("books").getJSONObject(0)
                            assertEquals(1, body.getInt("write_mode"))
                            assertEquals(3, book.getInt("vid_index"))
                            assertEquals(43210L, book.getLong("current_play_time"))
                            assertEquals("456", book.getString("item_id"))
                            assertTrue(book.getBoolean("check_timestamp") == false)
                        }
                        else -> fail("unexpected upload path ${request.url.encodedPath}")
                    }
                    """{"code":0}"""
                }
            )
        client.upload(
            credentials,
            CloudProgress(Series("123", "测试"), "456", 2, 43210, 90000, 1792500000000),
            8,
        )
        assertEquals(
            listOf(
                "/reading/bookapi/read_history/update/v",
                "/reading/bookapi/read_progress/upload/v1/",
            ),
            paths,
        )
    }

    @Test
    fun rejectedUploadNeverReportsSuccess() {
        val client = CloudAccountClient(http { """{"code":100103}""" })
        assertThrows(IOException::class.java) {
            client.upload(credentials, CloudProgress(Series("123", "测试"), "456", 0, 0, 0, 1), 1)
        }
    }

    @Test
    fun deletingHistoryMarksTheRowDeletedAndReadsItBack() {
        val paths = mutableListOf<String>()
        val client =
            CloudAccountClient(
                http { request ->
                    paths += request.url.encodedPath
                    when {
                        request.url.encodedPath == "/reading/bookapi/read_history/update/v" -> {
                            val buffer = okio.Buffer()
                            request.body!!.writeTo(buffer)
                            val entry =
                                JSONObject(buffer.readUtf8())
                                    .getJSONArray("update_datas")
                                    .getJSONObject(0)
                            assertEquals(123L, entry.getLong("book_id"))
                            assertEquals(2, entry.getInt("book_type"))
                            assertTrue(entry.getBoolean("is_delete"))
                            // A soft-deleted row would still read back as present.
                            assertFalse(entry.getBoolean("use_soft_delete"))
                            """{"code":0,"data":{}}"""
                        }
                        request.url.encodedPath == "/reading/bookapi/read_history/list/v" ->
                            """{"code":0,"data":{"data_list":[],"has_more":false}}"""
                        else -> throw AssertionError("unexpected path ${request.url.encodedPath}")
                    }
                }
            )

        client.deleteHistory(credentials, "123")

        assertEquals(
            listOf(
                "/reading/bookapi/read_history/update/v",
                "/reading/bookapi/read_history/list/v",
            ),
            paths,
        )
    }

    @Test
    fun deletingHistoryFailsWhenTheServerRejectsTheRow() {
        val client =
            CloudAccountClient(
                http { """{"code":0,"data":{"update_fail_datas":[{"book_id":123}]}}""" }
            )
        val failure = assertThrows(IOException::class.java) { client.deleteHistory(credentials, "123") }
        assertTrue(failure.message.orEmpty().contains("被拒绝"))
    }

    @Test
    fun deletingHistoryFailsWhileTheRowIsStillListed() {
        // The row carries no vid, so the parsed shape would drop it and a verification
        // built on parseHistory would wrongly conclude the delete landed.
        val client =
            CloudAccountClient(
                http { request ->
                    when {
                        request.url.encodedPath == "/reading/bookapi/read_history/update/v" ->
                            """{"code":0,"data":{}}"""
                        else ->
                            """{"code":0,"data":{"data_list":[{"book_id_str":"123"}],"has_more":false}}"""
                    }
                }
            )
        val failure = assertThrows(IOException::class.java) { client.deleteHistory(credentials, "123") }
        assertTrue(failure.message.orEmpty().contains("未生效"))
    }

    @Test
    fun phoneLoginStopsOnIncorrectVerificationCodeWithoutRetryingOtherEndpoints() {
        var calls = 0
        val login =
            PhoneLogin(
                http {
                    calls++
                    """{"message":"error","data":{"error_code":1102,"description":"验证码错误"}}"""
                }
            )
        login.deviceId = credentials.deviceId
        login.installId = credentials.installId
        login.mobile = "13800138000"
        assertThrows(PhoneLogin.Failure::class.java) { login.verify("123456") }
        assertEquals(1, calls)
        assertTrue(login.trace.isEmpty())
    }

    /**
     * `error_code 1` 是端点不适用（validate_code 对未登录会话固定回它），要继续试后续端点，
     * 且不能把会话标记成不可再用——否则用户换一个验证码也没机会。
     */
    @Test
    fun sessionExpiredErrorIsTreatedAsEndpointMismatch() {
        var calls = 0
        val login =
            PhoneLogin(
                http {
                    calls++
                    """{"message":"error","data":{"error_code":1,"description":"会话过期，请重新登录"}}"""
                }
            )
        login.deviceId = credentials.deviceId
        login.installId = credentials.installId
        login.cookies["temporary"] = "test-session"
        login.ticket = "test-ticket"
        val first = assertThrows(PhoneLogin.Failure::class.java) { login.verify("123456") }
        assertEquals(1, first.errorCode)
        assertFalse(first.canRetryCode)
        assertEquals(5, calls)
        assertEquals("test-ticket", login.ticket)
        assertTrue(login.cookies.isNotEmpty())
    }

    /** 会话有效但业务账号未建立时给出可操作的提示，而不是笼统的“重新登录”。 */
    @Test
    fun sessionWithoutBusinessAccountReportsProvisioningHint() {
        val client = CloudAccountClient(http { """{"code":0,"data":{"biz_user_id":"","user_name":""}}""" })
        try {
            client.profile(credentials)
            fail("expected provisioning failure")
        } catch (problem: AccountNotProvisionedException) {
            assertTrue(problem.message.orEmpty().contains("官方红果 App"))
        }
    }
}
