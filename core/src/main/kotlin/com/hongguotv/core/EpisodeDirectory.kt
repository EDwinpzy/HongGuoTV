// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * Complete episode directory, independent of the website's preview list.
 *
 * Since 2026-11-27 the public detail page only carries a handful of opaque
 * `v1_` tokens while the App directory endpoint still returns the full,
 * ordered numeric list. Keep the upstream order: sorting or dropping IDs
 * would change saved episode indexes.
 */
internal object EpisodeDirectory {
    private val numericId = Regex("[0-9]{1,30}")
    private val webToken = Regex("v1_[A-Za-z0-9_-]{1,80}")

    fun expectedCount(detail: JSONObject): Int = maxOf(
        0,
        detail.optInt("episode_cnt", 0),
        detail.optJSONObject("series_episode_info")?.optInt("episode_cnt", 0) ?: 0,
    )

    /** The website list only when it is already the complete numeric directory. */
    fun fromWeb(detail: JSONObject): List<String>? {
        val ids = webIds(detail)
        return ids.takeIf { completeNumeric(it, expectedCount(detail)) }
    }

    /**
     * Whatever the website can play right now, including `v1_` preview tokens.
     * Used only when the complete directory cannot be reached: a short list is
     * far better than a dead detail page, and these tokens are directly
     * playable through the protected fallback endpoint.
     */
    fun playableFromWeb(detail: JSONObject): List<String>? {
        val ids = webIds(detail)
        return ids.takeIf {
            it.isNotEmpty() && it.distinct().size == it.size && it.all(::isEpisodeId)
        }
    }

    fun parse(body: String, expectedCount: Int): List<String> {
        val root = try {
            JSONObject(body)
        } catch (_: org.json.JSONException) {
            throw IOException("完整分集响应格式异常")
        }
        val success = when {
            root.has("code") -> root.optInt("code", -1) == 0
            root.has("Code") -> root.optInt("Code", -1) == 0
            else -> root.optString("message").equals("SUCCESS", ignoreCase = true)
        }
        if (!success) throw IOException("完整分集接口暂不可用")
        val rows = root.optJSONObject("data")?.optJSONArray("item_data_list") ?: JSONArray()
        val ids = (0 until rows.length()).map { rows.optJSONObject(it)?.optString("item_id").orEmpty() }
        if (!completeNumeric(ids, expectedCount)) throw IOException("完整分集数据缺失或异常")
        return ids
    }

    fun isNumeric(id: String): Boolean = numericId.matches(id)

    fun isEpisodeId(id: String): Boolean = numericId.matches(id) || webToken.matches(id)

    private fun webIds(detail: JSONObject): List<String> {
        val raw = detail.optJSONArray("vid_list") ?: return emptyList()
        return (0 until raw.length()).map { raw.optString(it) }
    }

    private fun completeNumeric(ids: List<String>, expectedCount: Int): Boolean =
        ids.isNotEmpty() && ids.size >= expectedCount &&
            ids.all(::isNumeric) && ids.distinct().size == ids.size
}
