package com.hongguotv.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class UpcomingModelCacheTest {
    @Test fun keepsTwentyModelsAcrossBatchesAndClaimsOnlyOnce() {
        val cache = UpcomingModelCache()
        for (index in 1..21) {
            val id = index.toString()
            cache.store(JSONObject().put(id, JSONObject().put("video_model", "stream")), listOf("playing", id))
        }
        assertNull(cache.claim("1"))
        for (index in 2..21) {
            assertNotNull(cache.claim(index.toString()))
            assertNull(cache.claim(index.toString()))
        }
    }
}
