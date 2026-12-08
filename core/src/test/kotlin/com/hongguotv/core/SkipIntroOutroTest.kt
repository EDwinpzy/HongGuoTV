// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkipIntroOutroTest {
    private val segments = SkipSegments(15_000L, 5_000L)

    @Test fun `labels render clock time and zero as off`() {
        assertEquals("00:15", SkipSegments.label(15_000L))
        assertEquals("01:30", SkipSegments.label(90_000L))
        assertEquals("关闭", SkipSegments.label(0L))
        assertEquals("15 秒", SkipSegments.describe(15_000L))
    }

    @Test fun `settings normalize out-of-range values and round trip through json`() {
        val clamped = SkipSettings(true, 999_999L, -5L).normalized()
        assertEquals(SkipSegments.MAX_MS, clamped.introMs)
        assertEquals(0L, clamped.outroMs)
        assertEquals(clamped, SkipSettings.decode(clamped.json().toString()))
        assertFalse(SkipSettings().enabled)
        assertFalse(SkipSettings.decode("{}")!!.enabled)
        assertNull(SkipSettings.decode(null))
        assertNull(SkipSettings.decode("not json"))
    }

    @Test fun `intro skips once and a manual rewind is left alone`() {
        val guard = EpisodeSkipGuard()
        assertEquals(15_000L, guard.introTarget(2_000L, 100_000L, segments))
        assertNull("second tick inside the intro must not jump again", guard.introTarget(3_000L, 100_000L, segments))
        // User rewound deliberately: no more pulling forward.
        assertNull(guard.introTarget(1_000L, 100_000L, segments))
    }

    @Test fun `intro waits for a known duration then fires`() {
        val guard = EpisodeSkipGuard()
        assertNull(guard.introTarget(1_000L, 0L, segments))
        assertEquals(15_000L, guard.introTarget(1_500L, 100_000L, segments))
    }

    @Test fun `outro fires at the window and only once`() {
        val guard = EpisodeSkipGuard()
        assertFalse(guard.outroDue(90_000L, 100_000L, segments))
        assertTrue(guard.outroDue(95_000L, 100_000L, segments))
        assertFalse(guard.outroDue(96_000L, 100_000L, segments))
    }

    @Test fun `disabled or impossible windows never fire`() {
        val guard = EpisodeSkipGuard()
        assertNull(guard.introTarget(1_000L, 100_000L, SkipSegments(0L, 5_000L)))
        assertFalse(guard.outroDue(99_000L, 100_000L, SkipSegments(15_000L, 0L)))
        // 20s episode cannot hold 15s intro + 5s outro + 10s of content.
        assertNull(guard.introTarget(1_000L, 20_000L, segments))
        assertFalse(guard.outroDue(19_000L, 20_000L, segments))
    }

    @Test fun `reset re-arms both ends for the next episode`() {
        val guard = EpisodeSkipGuard()
        assertEquals(15_000L, guard.introTarget(1_000L, 100_000L, segments))
        assertTrue(guard.outroDue(96_000L, 100_000L, segments))
        guard.reset()
        assertEquals(15_000L, guard.introTarget(1_000L, 100_000L, segments))
        assertTrue(guard.outroDue(96_000L, 100_000L, segments))
    }
}
