package com.hongguotv.core

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpisodeDirectoryTest {
    private val token = "v1_8NOVW1PQ_5fuTTSRPRL7NfPMt3w"

    @Test fun websitePreviewTokensArePlayableButNotACompleteDirectory() {
        val detail = JSONObject()
            .put("episode_cnt", 78)
            .put("vid_list", JSONArray(listOf(token, token + "b")))

        assertEquals(listOf(token, token + "b"), EpisodeDirectory.playableFromWeb(detail))
        assertNull(EpisodeDirectory.fromWeb(detail))
    }

    @Test fun completeNumericWebsiteListIsAccepted() {
        val detail = JSONObject()
            .put("episode_cnt", 2)
            .put("vid_list", JSONArray(listOf("7673864661873885193", "7673864661873885194")))

        assertEquals(detail.getJSONArray("vid_list").length(), EpisodeDirectory.fromWeb(detail)?.size)
        assertEquals(2, EpisodeDirectory.expectedCount(detail))
    }

    @Test fun directoryResponseParsesBothSuccessShapes() {
        val body = JSONObject()
            .put("code", 0)
            .put("data", JSONObject().put(
                "item_data_list",
                JSONArray(listOf(
                    JSONObject().put("item_id", "7673864661873885193"),
                    JSONObject().put("item_id", "7673864661873885194"),
                )),
            ))
            .toString()
        assertEquals(listOf("7673864661873885193", "7673864661873885194"),
            EpisodeDirectory.parse(body, 2))

        val messageOnly = JSONObject(body.toString()).apply { remove("code") }
            .put("message", "SUCCESS").toString()
        assertEquals(2, EpisodeDirectory.parse(messageOnly, 2).size)
    }

    @Test fun partialOrMalformedDirectoryIsRejected() {
        val partial = JSONObject()
            .put("code", 0)
            .put("data", JSONObject().put(
                "item_data_list",
                JSONArray(listOf(JSONObject().put("item_id", "7673864661873885193"))),
            ))
            .toString()
        assertTrue(runCatching { EpisodeDirectory.parse(partial, 2) }.isFailure)
        assertTrue(runCatching { EpisodeDirectory.parse("{bad", 2) }.isFailure)
    }

    @Test fun episodeIdAcceptsNumericAndWebTokensOnly() {
        assertTrue(EpisodeDirectory.isEpisodeId("7673864661873885193"))
        assertTrue(EpisodeDirectory.isEpisodeId(token))
        assertFalse(EpisodeDirectory.isEpisodeId("episode-1"))
        assertFalse(EpisodeDirectory.isEpisodeId("v1_"))
        assertFalse(EpisodeDirectory.isEpisodeId(""))
    }
}
