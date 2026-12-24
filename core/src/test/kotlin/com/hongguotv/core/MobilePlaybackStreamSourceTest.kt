package com.hongguotv.core

import java.util.zip.GZIPInputStream
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobilePlaybackStreamSourceTest {
    private val now = 1_800_000_000_000L
    private val episode = "7704127035085425726"
    private val session = PlaybackDeviceSession {
        DeviceRegister.Registered("123456", "654321")
    }
    private val signer = Signer(
        { now }, random = { 0.5 }, processNonce = "synthetic", mobileV5 = true,
    )

    @Test
    fun primaryEmptyFallsBackToSameIdentityVideoTab() {
        val requests = mutableListOf<Request>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val body = when (request.url.encodedPath) {
                "/novel/player/multi_video_model/preload/v1" -> ""
                "/reading/bookapi/video_tab/multi_video_model/v1/" -> tabResponse()
                else -> error("unexpected request ${request.url}")
            }
            response(request, body)
        }.build()
        val source = MobilePlaybackStreamSource(http, session, { now }, signer)

        val tiers = source.ladder(episode, 1080, ContentType.SHORT)

        assertEquals(1, tiers.size)
        assertEquals("h264", tiers.single().codec)
        assertEquals(2, requests.size)
        val post = requests[0]
        val get = requests[1]
        assertEquals("reading.snssdk.com", post.url.host)
        assertEquals("/novel/player/multi_video_model/preload/v1", post.url.encodedPath)
        for (request in requests) {
            assertEquals("7.4.7.32", request.url.queryParameter("version_name"))
            for (key in listOf("version_code", "update_version_code", "manifest_version_code")) {
                assertEquals("74732", request.url.queryParameter(key))
            }
        }
        assertEquals("25053RT47C", post.url.queryParameter("device_type"))
        assertEquals("update_64", post.url.queryParameter("channel"))
        val gzip = Buffer().also { post.body!!.writeTo(it) }.readByteArray()
        val payload = JSONObject(GZIPInputStream(gzip.inputStream()).reader().readText())
        assertEquals("preload", payload.getString("dr_scene"))
        assertEquals(2, payload.getJSONObject("biz_param").getInt("device_level"))
        assertNotNull(post.header("x-ss-stub"))
        assertNull(post.header("Cookie"))

        assertEquals("api5-normal-sinfonlineb.fqnovel.com", get.url.host)
        assertEquals(post.url.queryParameter("device_id"), get.url.queryParameter("device_id"))
        assertEquals(post.url.queryParameter("iid"), get.url.queryParameter("iid"))
        assertEquals(post.url.queryParameter("cdid"), get.url.queryParameter("cdid"))
        assertEquals(episode, get.url.queryParameter("video_id"))
        assertNull(get.header("x-ss-stub"))
        assertNull(get.header("Content-Type"))
        assertNull(get.header("Content-Encoding"))
        assertNull(get.header("Cookie"))
        assertNull(get.body)
    }

    @Test
    fun bytevc2OnlyModelUsesAppFallbackCodecWithoutWebsite() {
        val requests = mutableListOf<Request>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val body = when (request.url.encodedPath) {
                "/novel/player/multi_video_model/preload/v1" ->
                    JSONObject()
                        .put("code", 0)
                        .put(
                            "data",
                            JSONObject().put(
                                "1004",
                                JSONObject().put(
                                    episode,
                                    JSONObject().put(
                                        "video_model",
                                        model("https://cdn.example/unsupported", "bytevc2")
                                            .put(
                                                "fallback_api",
                                                JSONObject().put(
                                                    "fallback_api",
                                                    "https://vas.example.org/video/fplay?codec_type=4",
                                                ),
                                            ),
                                    ),
                                ),
                            ),
                        )
                        .toString()
                "/video/fplay" -> {
                    assertEquals("1", request.url.queryParameter("codec_type"))
                    assertNull(request.header("Cookie"))
                    JSONObject()
                        .put(
                            "video_info",
                            JSONObject().put(
                                "data",
                                model("https://cdn.example/hevc.mp4", "h265"),
                            ),
                        )
                        .toString()
                }
                else -> error("unexpected request ${request.url}")
            }
            response(request, body)
        }.build()
        val source = MobilePlaybackStreamSource(http, session, { now }, signer)

        val tiers = source.ladder(episode, 1080, ContentType.SHORT)

        assertEquals("h265", tiers.single().codec)
        assertEquals("https://cdn.example/hevc.mp4", tiers.single().url)
        assertEquals(2, requests.size)
        assertEquals("vas.example.org", requests[1].url.host)
    }

    @Test
    fun productionChainStartsWithTheServedChannel() {
        val http = OkHttpClient()
        val names = StreamSource.default(
            AppApiTransport(http), http, "UA", "https://example.test",
        ).map { it.name }
        // 2026-12-18 (v1.1.58, S621 measured): mobile-v5's preload POST answered EMPTY on
        // every measured log (0 served ladders) while multi-video-model served 15, so the
        // served channel leads and mobile-v5 stays as the recovery path.
        assertEquals("multi-video-model", names.first())
        assertEquals(
            listOf("multi-video-model", "mobile-v5", "app-api", "web-fallback", "public-mp4"),
            names,
        )
    }

    /**
     * Upstream v1.2.33 `SpareDevice`: when the main identity's tab GET answers
     * empty on every host, the read moves to a pre-registered spare identity
     * instead of failing the whole episode switch.
     */
    @Test
    fun emptyMainTabAnswersAreRetriedOnASpareIdentity() {
        val requests = mutableListOf<Request>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val isSpare = request.url.queryParameter("device_id") == "999999"
            val body = when {
                isSpare -> tabResponse()
                else -> ""
            }
            response(request, body)
        }.build()
        // The session registers the main identity first and the spare second.
        var registrations = 0
        val session = PlaybackDeviceSession {
            registrations++
            if (registrations == 1) DeviceRegister.Registered("123456", "654321")
            else DeviceRegister.Registered("999999", "888888")
        }
        val source = MobilePlaybackStreamSource(http, session, { now }, signer)

        val tiers = source.ladder(episode, 1080, ContentType.SHORT)

        assertEquals("1080P", tiers.single().quality)
        assertTrue(tiers.single().url.contains("ep4.mp4"))
        // The spare identity is used only when the main identity's tab fails.
        val spareUsed = requests.any { it.url.queryParameter("device_id") == "999999" }
        assertTrue(spareUsed)
    }

    /**
     * 2026-12-18 (S621 measured): the `video_tab` GET answers HTTP 200 + 0 bytes for
     * every identity on this channel, so a background read costs exactly ONE request -
     * the preload POST on the main identity, the same request the foreground is served
     * by. Probing the tab route on the spare identity only burned its quota and turned
     * every prefetch into a miss.
     */
    @Test
    fun speculativeMissCostsExactlyThePreloadPost() {
        val requests = java.util.Collections.synchronizedList(mutableListOf<Request>())
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            response(request, "")
        }.build()
        var registrations = 0
        val identities = PlaybackDeviceSession {
            registrations++
            if (registrations == 1) DeviceRegister.Registered("123456", "654321")
            else DeviceRegister.Registered("999999", "888888")
        }
        identities.profile(http)
        val source = MobilePlaybackStreamSource(http, identities, { now }, signer)

        val failure = runCatching { source.ladder(episode, 1080, ContentType.SHORT, speculative = true) }

        assertTrue(failure.exceptionOrNull() is EmptyPlaybackResponseException)
        assertEquals(1, requests.size)
        val post = requests.first()
        assertEquals("POST", post.method)
        assertEquals("/novel/player/multi_video_model/preload/v1", post.url.encodedPath)
        // The main identity serves it; the spare identity stays reserved for the
        // foreground tab recovery.
        assertEquals("123456", post.url.queryParameter("device_id"))
        assertEquals(1, registrations)
    }

    @Test
    fun recentTabSuccessAvoidsEmptyPostUntilExpiry() {
        val methods = java.util.concurrent.CopyOnWriteArrayList<String>()
        var time = now
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            methods.add(request.method)
            response(request, if (request.method == "GET") tabResponse() else "")
        }.build()
        val source = MobilePlaybackStreamSource(http, session, { time }, signer)
        repeat(2) { source.ladder(episode, 1080, ContentType.SHORT) }
        assertEquals(listOf("POST", "GET", "GET"), methods)
        time += 60_001
        source.ladder(episode, 1080, ContentType.SHORT)
        assertEquals(listOf("POST", "GET"), methods.takeLast(2))
    }

    private fun tabResponse(): String = JSONObject()
        .put("code", 0)
        .put(
            "data",
            JSONObject().put(
                "video_model_data",
                JSONObject().put(episode, JSONObject().put("video_model", model("https://cdn.example/ep4.mp4"))),
            ),
        )
        .toString()

    private fun model(url: String, codec: String = "h264"): JSONObject = JSONObject().put(
        "video_list",
        JSONArray().put(
            JSONObject()
                .put(
                    "video_meta",
                    JSONObject()
                        .put("codec_type", codec)
                        .put("vwidth", 1920)
                        .put("vheight", 1080)
                        .put("definition", "1080p"),
                )
                .put("main_url", url),
        ),
    )

    private fun response(request: Request, body: String) = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(200)
        .message("OK")
        .body(body.toResponseBody())
        .build()
}
