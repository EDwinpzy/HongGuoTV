package com.hongguotv.core

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Identity-blocklist self-healing (upstream b597f28) + bytevc2 compat model
 * (upstream 265472f) for MultiVideoModelStreamSource.
 *
 * A "round" is one stream() call: tab endpoint (empty = blocked identity) then
 * the old POST path with its 3-attempt retry. Two fully-empty rounds arm the
 * rotation; the third round rotates BEFORE its requests go out.
 */
class MultiVideoModelRotationTest {

    /** Always-blocked fixture: registration OK, tab + POST both empty forever. */
    private fun blockedHttp(): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            respond(request, "", setCookie = request.url.encodedPath == "/service/2/device_register/")
        }
        .callTimeout(5, TimeUnit.SECONDS)
        .build()

    private fun source(http: OkHttpClient, session: PlaybackDeviceSession) =
        MultiVideoModelStreamSource(AppApiTransport(http), http, session,
            routes = PlaybackRoutes { 0L }, sleep = {})

    @Test
    fun foregroundAndPrefetchUseTheCurrentPlaybackVersionWithoutChangingTheSession() {
        val session = PlaybackDeviceSession { DeviceRegister.Registered("333", "444") }
        val requests = mutableListOf<Request>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            respond(request, tabModel())
        }.build()
        val original = session.profile(http).values.toMap()
        for (speculative in listOf(false, true)) {
            val stream = source(http, session).stream("123", 1080, ContentType.SHORT, speculative = speculative)
            assertEquals("https://example.test/video", stream.url)
            val url = requests.single().url
            assertEquals(MultiVideoModelStreamSource.TAB_PATH, url.encodedPath)
            assertEquals("7.4.7.32", url.queryParameter("version_name"))
            for (key in listOf("version_code", "manifest_version_code", "update_version_code", "pv_player")) {
                assertEquals("74732", url.queryParameter(key))
            }
            assertEquals(original, session.profile(http).values)
            requests.clear()
        }
    }

    @Test
    fun twoConsecutiveEmptyRoundsRotateIdentityOnceAndTagSubsequentFailures() {
        val registrations = AtomicInteger()
        val session = PlaybackDeviceSession { registrations.incrementAndGet(); DeviceRegister.Registered("333", "444") }
        val http = blockedHttp()
        val source = source(http, session)

        // Round 1: tab empty + POST empty (3 attempts) drains the route map; the
        // MID-CALL rotation (upstream 0.1.26 refreshIdentity) fires INSIDE this
        // round (registrations=2), the fresh identity's tab call also comes back
        // empty, and the surfaced error is already tagged rotated=1.
        val first = assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertTrue(first.detail.orEmpty().contains("rotated=1"))
        assertEquals(2, registrations.get())
        // Rounds 2-3: this failure period already rotated - no second rotation.
        val second = assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertTrue(second.detail.orEmpty().contains("rotated=1"))
        assertEquals(2, registrations.get())
        val third = assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertTrue(third.detail.orEmpty().contains("rotated=1"))
        assertEquals(2, registrations.get())
    }

    @Test
    fun successfulPlaybackResetsIdentityRotationStateForTheNextIncident() {
        val registrations = AtomicInteger()
        val session = PlaybackDeviceSession { registrations.incrementAndGet(); DeviceRegister.Registered("333", "444") }
        // The tab endpoint serves the ROTATED identity once (registrations==2, first
        // tab call after rotation), then blocks again - modeling the upstream finding
        // that a fresh identity recovers instantly but can be re-blocked later.
        val recoveredOnce = AtomicBoolean(false)
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                when {
                    path == "/service/2/device_register/" ->
                        respond(request, """{"device_id":"333","install_id":"444"}""", setCookie = true)
                    path == MultiVideoModelStreamSource.TAB_PATH -> {
                        val fresh = registrations.get() == 2 && recoveredOnce.compareAndSet(false, true)
                        respond(request, if (fresh) tabModel() else "")
                    }
                    else -> respond(request, "")
                }
            }
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        val source = source(http, session)

        // Round 1: tab empty + POST empty drains the route map; the MID-CALL
        // rotation fires (fresh identity, registrations=2) and the tab call
        // succeeds on it - ONE call recovers. Success resets the healing state.
        val recovered = source.stream("123", 1080, ContentType.SHORT)
        assertEquals("https://example.test/video", recovered.url)
        assertEquals(2, registrations.get()) // rotation preceded the successful tab call
        // New incident counts fresh: the route map is exhausted again after round 2,
        // the mid-call rotation fires inside it (registrations=3), the new identity
        // is also blocked, and the error is tagged rotated=1.
        val second = assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertTrue(second.detail.orEmpty().contains("rotated=1"))
        assertEquals(3, registrations.get())
    }

    @Test
    fun rotateFailureStillCountsTheRoundAndNeverRetriesWithinThePeriod() {
        val calls = AtomicInteger()
        val session = PlaybackDeviceSession {
            if (calls.incrementAndGet() == 1) DeviceRegister.Registered("333", "444")
            else throw java.io.IOException("registration down")
        }
        val source = source(blockedHttp(), session)
        assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        // Round 3: rotation attempt fails (registration down) - the period is still marked
        // rotated: no retry, the old identity keeps serving (profile stays cached).
        val third = assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertTrue(third.detail.orEmpty().contains("rotated=1"))
        assertEquals(2, calls.get()) // 1 initial registration + 1 failed rotation attempt
        // Round 4: no further rotation attempts within this failure period.
        val fourth = assertThrows(EmptyPlaybackResponseException::class.java) { source.stream("123", 1080, ContentType.SHORT) }
        assertTrue(fourth.detail.orEmpty().contains("rotated=1"))
        assertEquals(2, calls.get())
    }

    @Test
    fun bytevc2OnlyFallbackRequestsHevcCompatModelAndPreservesOtherParameters() {
        val fallbackRequests = java.util.concurrent.CopyOnWriteArrayList<Request>()
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                when (request.url.encodedPath) {
                    "/service/2/device_register/" -> respond(request, """{"device_id":"333","install_id":"444"}""", setCookie = true)
                    MultiVideoModelStreamSource.TAB_PATH -> respond(request, "")
                    MultiVideoModelStreamSource.PATH -> respond(request, fallbackOnlyModel())
                    else -> {
                        fallbackRequests.add(request)
                        // Original fallback: all bytevc2. codec_type=3 exposes HEVC.
                        if (request.url.queryParameter("codec_type") == "3") respond(request, compatModel())
                        else respond(request, bytevc2Model())
                    }
                }
            }
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        val source = source(http, PlaybackDeviceSession())

        val info = source.stream("123", 1080, ContentType.SHORT)
        assertEquals("https://example.test/compat-video", info.url)
        assertEquals("720P", info.quality)
        assertEquals(2, fallbackRequests.size) // original + exactly one compat request
        // The compat request keeps the original URL's other parameters (token here).
        assertEquals("fixture", fallbackRequests.last().url.queryParameter("token"))
        assertEquals("3", fallbackRequests.last().url.queryParameter("codec_type"))
        assertFalse(fallbackRequests.last().url.queryParameterNames.contains("force_codec"))
    }

    @Test
    fun bytevc2OnlyFallbackTriesH265WhenByteVc1StillReturnsByteVc2() {
        val fallbackRequests = java.util.concurrent.CopyOnWriteArrayList<Request>()
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                when (request.url.encodedPath) {
                    "/service/2/device_register/" -> respond(request, """{"device_id":"333","install_id":"444"}""", setCookie = true)
                    MultiVideoModelStreamSource.TAB_PATH -> respond(request, "")
                    MultiVideoModelStreamSource.PATH -> respond(request, fallbackOnlyModel())
                    else -> {
                        fallbackRequests.add(request)
                        when (request.url.queryParameter("codec_type")) {
                            "3" -> respond(request, bytevc2Model())
                            "1" -> respond(request, h265CompatModel())
                            else -> respond(request, bytevc2Model())
                        }
                    }
                }
            }
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        val source = source(http, PlaybackDeviceSession())

        val info = source.stream("123", 1080, ContentType.SHORT)
        assertEquals("https://example.test/h265-video", info.url)
        assertEquals("720P", info.quality)
        assertEquals(
            listOf("4", "3", "1"),
            fallbackRequests.map { it.url.queryParameter("codec_type") },
        )
    }

    @Test
    fun schedulerUsesBatchedModelBeforeCallingTheNetwork() {
        val id = "7799000111222333444"
        val model = JSONObject(mixedModel()).getJSONObject("video_info").getJSONObject("data")
        val map = JSONObject().put(id, JSONObject().put("video_model", model))
        UpcomingModelCache.shared.store(map, listOf("123", id))
        val http = OkHttpClient.Builder().addInterceptor { throw AssertionError("Unexpected network request") }.build()
        val session = PlaybackDeviceSession { throw AssertionError("Unexpected registration") }
        val scheduler = StreamScheduler(listOf(MobilePlaybackStreamSource(http, session), source(http, session)))
        val tiers = scheduler.ladder(id, 1080, ContentType.SHORT)
        assertEquals("https://example.test/h265-video", tiers.single().url)
        assertEquals(null, UpcomingModelCache.shared.claim(id))
    }

    @Test
    fun mixedCodecsSkipTheCompatRequest() {
        val fallbackRequests = java.util.concurrent.CopyOnWriteArrayList<Request>()
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                when (request.url.encodedPath) {
                    "/service/2/device_register/" -> respond(request, """{"device_id":"333","install_id":"444"}""", setCookie = true)
                    MultiVideoModelStreamSource.TAB_PATH -> respond(request, "")
                    MultiVideoModelStreamSource.PATH -> respond(request, fallbackOnlyModel())
                    else -> {
                        fallbackRequests.add(request)
                        respond(request, mixedModel())
                    }
                }
            }
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        val source = source(http, PlaybackDeviceSession())

        val info = source.stream("123", 1080, ContentType.SHORT)
        assertEquals("https://example.test/h265-video", info.url)
        assertEquals(1, fallbackRequests.size) // h265 present - no compat request
    }

    /**
     * 2026-12-18 regression (S621): a BACKGROUND miss used to cool the shared GET
     * route for 30s, so the next FOREGROUND switch could not use the cheap tab path
     * and fell back to the slow signed POST ladder. A speculative miss must leave the
     * route map untouched.
     */
    @Test
    fun backgroundMissLeavesTheSharedRouteMapHealthy() {
        val routes = PlaybackRoutes { 0L }
        val source = MultiVideoModelStreamSource(
            AppApiTransport(blockedHttp()), blockedHttp(),
            PlaybackDeviceSession { DeviceRegister.Registered("333", "444") },
            routes = routes, sleep = {},
        )

        val miss = runCatching {
            source.ladder("123", 1080, ContentType.SHORT, speculative = true)
        }.exceptionOrNull()
        assertTrue("expected EmptyPlaybackResponseException, got $miss", miss is EmptyPlaybackResponseException)
        // The GET route still leads the foreground plan: nothing was cooled.
        assertTrue(routes.plan().first().get)
        assertFalse(routes.exhausted())
    }

    /**
     * 2026-12-18 regression (S621): with EVERY route cooling, plan() carries no GET
     * at all, so a background read issued NO request - the next press then waited on
     * a cold resolve. The background read must always spend exactly one tab GET, and
     * it must not rotate the identity (that budget belongs to the foreground).
     */
    @Test
    fun backgroundReadAlwaysProbesOneTabGetEvenWhenEveryRouteIsCooling() {
        val registrations = AtomicInteger()
        val session = PlaybackDeviceSession { registrations.incrementAndGet(); DeviceRegister.Registered("333", "444") }
        val requests = java.util.concurrent.CopyOnWriteArrayList<Request>()
        val http = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                requests.add(request)
                respond(
                    request, "",
                    setCookie = request.url.encodedPath == "/service/2/device_register/",
                )
            }
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
        val routes = PlaybackRoutes { 0L }
        // Drain the shared picture: every route answered empty and is cooling.
        routes.plan().forEach { routes.failed(it, emptyAnswer = true) }
        assertFalse(routes.plan().any { it.get })
        val source = MultiVideoModelStreamSource(AppApiTransport(http), http, session, routes = routes, sleep = {})

        val miss = runCatching {
            source.ladder("123", 1080, ContentType.SHORT, speculative = true)
        }.exceptionOrNull()
        assertTrue("expected EmptyPlaybackResponseException, got $miss", miss is EmptyPlaybackResponseException)
        val tabGets = requests.filter { it.url.encodedPath == MultiVideoModelStreamSource.TAB_PATH }
        // ONE route only (the v5 + Argus carrier pair of that one host), never a walk
        // over the remaining hosts and never the signed POST ladder.
        assertEquals(1, tabGets.map { it.url.host }.distinct().size)
        assertTrue(tabGets.all { it.method == "GET" })
        assertEquals(0, requests.count { it.method == "POST" })
        assertEquals(1, registrations.get()) // no identity rotation on the background path
    }

    // ---------- fixtures ----------

    private fun respond(request: Request, body: String, setCookie: Boolean = false): Response =
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            .code(200).message("fixture")
            .apply { if (setCookie) addHeader("Set-Cookie", "ttreq=test; Path=/") }
            .body(body.toResponseBody())
            .build()

    /** POST response whose model has only fallback_api (no inline video_list). */
    private fun fallbackOnlyModel() = JSONObject()
        .put("code", 0)
        .put("data", JSONObject().put("123", JSONObject()
            .put("video_model", JSONObject().put(
                "fallback_api",
                "https://api.fqnovel.com/fallback?token=fixture&codec_type=4",
            ))))
        .toString()

    /** Fallback body: every offered variant is bytevc2 (TV-unplayable). */
    private fun bytevc2Model() = JSONObject()
        .put("video_info", JSONObject().put("data", JSONObject().put("video_list", JSONObject()
            .put("0", JSONObject()
                .put("main_url", "https://example.test/bytevc2-video")
                .put("codec_type", "bytevc2")
                .put("video_meta", JSONObject().put("definition", "720p").put("codec_type", "bytevc2"))))))
        .toString()

    /** Compat body: the ByteVC1/HEVC variants exposed by codec_type=3. */
    private fun compatModel() = JSONObject()
        .put("video_info", JSONObject().put("data", JSONObject().put("video_list", JSONObject()
            .put("0", JSONObject()
                .put("main_url", "https://example.test/compat-video")
                .put("codec_type", "bytevc1")
                .put("video_meta", JSONObject().put("definition", "720p").put("codec_type", "bytevc1"))))))
        .toString()

    /** codec_type=1 body: the standard H.265 variants. */
    private fun h265CompatModel() = JSONObject()
        .put("video_info", JSONObject().put("data", JSONObject().put("video_list", JSONObject()
            .put("0", JSONObject()
                .put("main_url", "https://example.test/h265-video")
                .put("codec_type", "h265")
                .put("video_meta", JSONObject().put("definition", "720p").put("codec_type", "h265"))))))
        .toString()

    /** Fallback body: h265 + bytevc2 mix - compat request must NOT trigger. */
    private fun mixedModel() = JSONObject()
        .put("video_info", JSONObject().put("data", JSONObject().put("video_list", JSONObject()
            .put("0", JSONObject()
                .put("main_url", "https://example.test/h265-video")
                .put("codec_type", "h265")
                .put("video_meta", JSONObject().put("definition", "1080p").put("codec_type", "h265")))
            .put("1", JSONObject()
                .put("main_url", "https://example.test/bytevc2-video")
                .put("codec_type", "bytevc2")
                .put("video_meta", JSONObject().put("definition", "720p").put("codec_type", "bytevc2"))))))
        .toString()

    /** Tab-endpoint success body (identity works again). */
    private fun tabModel() = JSONObject()
        .put("code", 0)
        .put("data", JSONObject().put("video_model_data", JSONObject().put("123", JSONObject()
            .put("video_model", JSONObject().put("video_list", JSONObject()
                .put("0", JSONObject()
                    .put("main_url", "https://example.test/video")
                    .put("codec_type", "h264")
                    .put("video_meta", JSONObject().put("definition", "720p").put("codec_type", "h264"))))))))
        .toString()
}
