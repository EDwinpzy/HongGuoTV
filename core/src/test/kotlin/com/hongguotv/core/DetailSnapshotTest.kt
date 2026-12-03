package com.hongguotv.core

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DetailSnapshotTest {
    private val detail = Detail(
        Series("7673855639302442008", "满院亲戚全是上古大妖", cover = "https://img/c.jpg",
            description = "介绍", badge = "全63集", tags = "玄幻 · 穿越", landscape = false),
        listOf("7673864661873885193", "7673864661873885194"),
        ContentType.SHORT,
    )

    @Test fun encodeDecodeRoundTripsEveryField() {
        val decoded = DetailSnapshot.decode(DetailSnapshot.encode(detail))
        assertEquals(detail, decoded)
        assertEquals(ContentType.SHORT, decoded!!.contentType)
        assertEquals(false, decoded.series.landscape)
    }

    @Test fun unknownTypeFallsBackToComicButStillDecodes() {
        val raw = JSONObject(DetailSnapshot.encode(detail)).put("type", "mystery").toString()
        assertEquals(ContentType.COMIC, DetailSnapshot.decode(raw)!!.contentType)
    }

    @Test fun corruptOrNonPlayableSnapshotsDecodeToNull() {
        assertNull(DetailSnapshot.decode(null))
        assertNull(DetailSnapshot.decode(""))
        assertNull(DetailSnapshot.decode("   "))
        assertNull(DetailSnapshot.decode("{bad json"))
        assertNull(DetailSnapshot.decode(JSONObject().put("v", 2).toString()))

        val emptyEpisodes = JSONObject(DetailSnapshot.encode(detail)).put("episodes", org.json.JSONArray()).toString()
        assertNull(DetailSnapshot.decode(emptyEpisodes))

        val webToken = JSONObject(DetailSnapshot.encode(detail))
            .put("episodes", org.json.JSONArray(listOf("v1_8NOVW1PQ_5fuTTSRPRL7NfPMt3w"))).toString()
        assertEquals("v1_8NOVW1PQ_5fuTTSRPRL7NfPMt3w",
            DetailSnapshot.decode(webToken)!!.episodes.single())

        val invalidVid = JSONObject(DetailSnapshot.encode(detail))
            .put("episodes", org.json.JSONArray(listOf("episode-1"))).toString()
        assertNull(DetailSnapshot.decode(invalidVid))

        val missingSeries = JSONObject(DetailSnapshot.encode(detail)).apply { remove("series") }.toString()
        assertNull(DetailSnapshot.decode(missingSeries))
    }
}
