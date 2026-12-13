// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContentFilterTest {
    @Test fun recommendationOrientationFollowsOnlyThePortraitSwitch() {
        assertFalse(ContentFilter.blocksRecommendationOrientation(false,1080,1920,0,0))
        assertFalse(ContentFilter.blocksRecommendationOrientation(false,0,0,0,0))
        assertTrue(ContentFilter.blocksRecommendationOrientation(true,1080,1920,1920,1080))
        assertTrue(ContentFilter.blocksRecommendationOrientation(true,0,0,0,0))
        assertFalse(ContentFilter.blocksRecommendationOrientation(true,1920,1080,1080,1920))
    }

    @Test fun recommendationsPreferCompleteTrackDimensionsAndRequireLandscape() {
        assertEquals(false, ContentFilter.recommendationLandscape(720,1280,1920,1080))
        assertEquals(true, ContentFilter.recommendationLandscape(1920,1080,720,1280))
        assertEquals(true, ContentFilter.recommendationLandscape(720,0,1920,1080))
        assertEquals(false, ContentFilter.recommendationLandscape(0,0,720,1280))
        assertEquals(null, ContentFilter.recommendationLandscape(720,0,0,1080))
        assertEquals(false, ContentFilter.recommendationLandscape(720,720,0,0))
    }

    private fun series(id: String, tags: String = "", landscape: Boolean? = null) =
        Series(id, "剧$id", tags = tags, landscape = landscape)

    @Test fun bothSwitchesOffKeepsEverything() {
        val items = listOf(series("1", "系统", false), series("2", "爱情", true), series("3", "系统"))
        assertEquals(items, ContentFilter.apply(items, filterPortrait = false, filterThemes = false))
    }

    @Test fun portraitFilterDropsOnlyKnownVerticalRows() {
        val items = listOf(series("1", landscape = false), series("2", landscape = true), series("3"))
        val kept = ContentFilter.apply(items, filterPortrait = true, filterThemes = false)
        assertEquals(listOf("2", "3"), kept.map { it.id })
    }

    @Test fun unknownOrientationIsKept() {
        // The website category/search/rank/detail payloads carry no orientation field;
        // dropping unknown rows would empty those grids.
        assertFalse(ContentFilter.blocked(series("1"), filterPortrait = true, filterThemes = false))
    }

    @Test fun themeFilterMatchesSubstring() {
        assertTrue(ContentFilter.matchesBlockedTheme("奇幻 · 系统 · 大男主"))
        assertTrue(ContentFilter.matchesBlockedTheme("系统流"))
        assertTrue(ContentFilter.matchesBlockedTheme("都市系统"))
        assertFalse(ContentFilter.matchesBlockedTheme("爱情 · 都市爱情"))
        assertFalse(ContentFilter.matchesBlockedTheme(""))
    }

    @Test fun themeFilterUsesTheTagsField() {
        val items = listOf(series("1", "奇幻 · 系统"), series("2", "爱情"))
        val kept = ContentFilter.apply(items, filterPortrait = false, filterThemes = true)
        assertEquals(listOf("2"), kept.map { it.id })
    }

    @Test fun eitherReasonBlocks() {
        assertTrue(ContentFilter.blocked(series("1", landscape = false), filterPortrait = true, filterThemes = false))
        assertTrue(ContentFilter.blocked(series("1", "系统"), filterPortrait = false, filterThemes = true))
        // A landscape row with a blocked theme is still blocked.
        assertTrue(ContentFilter.blocked(series("1", "系统", true), filterPortrait = true, filterThemes = true))
        assertFalse(ContentFilter.blocked(series("1", "爱情", true), filterPortrait = true, filterThemes = true))
    }

    @Test fun applyPreservesOrderAndDuplicates() {
        val items = listOf(series("1", "爱情"), series("2", "系统"), series("1", "爱情"))
        val kept = ContentFilter.apply(items, filterPortrait = false, filterThemes = true)
        assertEquals(listOf("1", "1"), kept.map { it.id })
    }

    @Test fun codedSizeDecidesPortrait() {
        assertTrue(ContentFilter.isPortrait(1080, 1920))
        assertTrue(ContentFilter.isPortrait(720, 1280))
        assertFalse(ContentFilter.isPortrait(1278, 720))
        assertFalse(ContentFilter.isPortrait(1920, 1080))
        // Square is not vertical; unknown (0) must never block playback.
        assertFalse(ContentFilter.isPortrait(1080, 1080))
        assertFalse(ContentFilter.isPortrait(0, 0))
        assertFalse(ContentFilter.isPortrait(0, 1920))
    }
}
