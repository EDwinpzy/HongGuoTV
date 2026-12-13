// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * Catalog content filter: hides portrait (vertical) videos and dramas whose theme
 * tags contain a blocked keyword.
 *
 * Orientation truth is only available on rows that carry the App feed's `vertical`
 * flag (see [ContentRepository.portraitFlag] / [RecommendationFeed]); the website
 * category, search, rank and detail payloads carry no orientation field at all.
 * Unknown orientation is therefore KEPT, never guessed: dropping unknown rows would
 * empty the website-sourced grids entirely.
 */
object ContentFilter {
    /** Theme keywords blocked when [BackupSettings.filterThemes] is on (substring match). */
    val blockedThemes = listOf("系统")

    /**
     * True when [series] must be hidden.
     *
     * - Portrait: only when the row's orientation is known and vertical.
     * - Theme: only when the filter is enabled and a tag contains a blocked keyword.
     */
    fun blocked(series: Series, filterPortrait: Boolean, filterThemes: Boolean): Boolean {
        if (filterPortrait && series.landscape == false) return true
        if (filterThemes && matchesBlockedTheme(series.tags)) return true
        return false
    }

    /**
     * Substring match against [blockedThemes]. [Series.tags] is a " · " joined string,
     * so a plain `contains` is the whole-tag check plus the documented substring rule
     * ("系统流" is blocked too).
     */
    fun matchesBlockedTheme(tags: String): Boolean {
        if (tags.isBlank()) return false
        return blockedThemes.any { tags.contains(it, ignoreCase = true) }
    }

    /**
     * Portrait check from the real coded size of a playback tier. The website
     * payloads carry no orientation field, but the playback model's `vwidth`/
     * `vheight` are the true pixel size, so the first playback of a series can
     * settle the question that the list sources cannot answer.
     */
    fun isPortrait(width: Int, height: Int): Boolean = width > 0 && height > width

    fun recommendationLandscape(trackWidth: Int, trackHeight: Int, width: Int, height: Int): Boolean? =
        when {
            trackWidth > 0 && trackHeight > 0 -> trackWidth > trackHeight
            width > 0 && height > 0 -> width > height
            else -> null
        }

    fun blocksRecommendationOrientation(
        filterPortrait: Boolean,
        trackWidth: Int,
        trackHeight: Int,
        width: Int,
        height: Int,
    ): Boolean = filterPortrait && recommendationLandscape(trackWidth, trackHeight, width, height) != true

    /** Keeps the rows this filter allows; order and duplicates are preserved. */
    fun apply(items: List<Series>, filterPortrait: Boolean, filterThemes: Boolean): List<Series> {
        if (!filterPortrait && !filterThemes) return items
        return items.filterNot { blocked(it, filterPortrait, filterThemes) }
    }
}
