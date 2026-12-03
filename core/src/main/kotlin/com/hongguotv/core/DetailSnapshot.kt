// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * On-disk shape of one series detail. Details rarely change, so the snapshot
 * carries no TTL: when the upstream detail endpoints answer empty, a cached
 * detail lets the TV keep browsing and resuming instead of a dead error panel.
 */
object DetailSnapshot {
    private val numericVid = Regex("[0-9]{1,30}")

    fun encode(detail: Detail): String =
        JSONObject()
            .put("v", 1)
            .put("type", detail.contentType.storedValue)
            .put("series", detail.series.toJson())
            .put("episodes", JSONArray(detail.episodes))
            .toString()

    /** null when the raw value is corrupt or does not describe a playable detail. */
    fun decode(raw: String?): Detail? {
        if (raw.isNullOrBlank()) return null
        return try {
            val root = JSONObject(raw)
            if (root.optInt("v", 0) != 1) return null
            val series = Series.fromJson(root.getJSONObject("series"))
            val array = root.getJSONArray("episodes")
            val episodes = (0 until array.length()).map { array.getString(it) }
            if (series.id.isBlank() || episodes.isEmpty() || episodes.any { !numericVid.matches(it) }) return null
            Detail(series, episodes, ContentType.fromStored(root.optString("type")))
        } catch (_: Exception) {
            null
        }
    }
}
