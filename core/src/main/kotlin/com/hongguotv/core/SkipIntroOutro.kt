// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONObject

/** Intro / outro skip windows in milliseconds. Zero disables that end. */
data class SkipSegments(
    val introMs: Long = DEFAULT_INTRO_MS,
    val outroMs: Long = DEFAULT_OUTRO_MS,
) {
    companion object {
        const val DEFAULT_INTRO_MS = 15_000L
        const val DEFAULT_OUTRO_MS = 5_000L
        const val MAX_MS = 300_000L
        const val STEP_MS = 1_000L
        /** Leave at least this much real content, otherwise a skip would eat the episode. */
        const val MIN_CONTENT_MS = 10_000L
        val presets = listOf(0L, 5_000L, 10_000L, 15_000L, 30_000L, 45_000L, 60_000L, 90_000L)

        fun normalize(ms: Long) = ms.coerceIn(0L, MAX_MS)

        /** "00:15"; zero reads as 关闭 so the cards stay self-explanatory. */
        fun label(ms: Long): String {
            val seconds = normalize(ms) / 1000
            if (seconds <= 0L) return "关闭"
            return "%02d:%02d".format(seconds / 60, seconds % 60)
        }

        fun describe(ms: Long): String {
            val seconds = normalize(ms) / 1000
            return if (seconds <= 0L) "关闭" else "${seconds} 秒"
        }
    }
}

/** One series' effective skip configuration. */
data class SkipSettings(
    val enabled: Boolean = false,
    val introMs: Long = SkipSegments.DEFAULT_INTRO_MS,
    val outroMs: Long = SkipSegments.DEFAULT_OUTRO_MS,
) {
    fun segments() = SkipSegments(introMs, outroMs)

    fun normalized() = SkipSettings(
        enabled,
        SkipSegments.normalize(introMs),
        SkipSegments.normalize(outroMs),
    )

    fun json() = JSONObject()
        .put("on", enabled)
        .put("intro", SkipSegments.normalize(introMs))
        .put("outro", SkipSegments.normalize(outroMs))

    companion object {
        fun decode(raw: String?): SkipSettings? = runCatching {
            if (raw.isNullOrBlank()) return null
            val o = JSONObject(raw)
            SkipSettings(
                o.optBoolean("on", false),
                SkipSegments.normalize(o.optLong("intro", SkipSegments.DEFAULT_INTRO_MS)),
                SkipSegments.normalize(o.optLong("outro", SkipSegments.DEFAULT_OUTRO_MS)),
            )
        }.getOrNull()
    }
}

/**
 * Per-playback guard so each end is auto-skipped at most once. A manual rewind into
 * the intro therefore stays put instead of being pulled forward again.
 */
class EpisodeSkipGuard {
    private var introUsed = false
    private var outroUsed = false

    fun reset() {
        introUsed = false
        outroUsed = false
    }

    /** Target position when the intro should jump now, otherwise null. */
    fun introTarget(positionMs: Long, durationMs: Long, segments: SkipSegments): Long? {
        if (introUsed) return null
        val intro = SkipSegments.normalize(segments.introMs)
        if (intro <= 0L) return null
        if (positionMs < 0L || positionMs >= intro) return null
        // Duration is unknown until the source is ready; retry on the next tick.
        if (durationMs <= 0L) return null
        if (!roomFor(durationMs, intro, segments.outroMs)) {
            introUsed = true
            return null
        }
        introUsed = true
        return intro
    }

    /** True once the playhead entered the outro window and the episode should end. */
    fun outroDue(positionMs: Long, durationMs: Long, segments: SkipSegments): Boolean {
        if (outroUsed) return false
        val outro = SkipSegments.normalize(segments.outroMs)
        if (outro <= 0L || durationMs <= 0L) return false
        if (!roomFor(durationMs, segments.introMs, outro)) {
            outroUsed = true
            return false
        }
        if (positionMs < durationMs - outro) return false
        outroUsed = true
        return true
    }

    private fun roomFor(durationMs: Long, introMs: Long, outroMs: Long): Boolean {
        val head = SkipSegments.normalize(introMs)
        val tail = SkipSegments.normalize(outroMs)
        return durationMs - head - tail >= SkipSegments.MIN_CONTENT_MS
    }
}
