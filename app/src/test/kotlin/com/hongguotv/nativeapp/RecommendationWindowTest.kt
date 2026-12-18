package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test

class RecommendationWindowTest {
    private val navigation = RecommendationNavigation()

    @Test fun nextReadyCandidateNeverComesFromEarlierHistory() {
        assertEquals(6, firstPreparedRecommendation(4, 40) { it in setOf(2, 6, 8) })
        assertEquals(4, firstPreparedRecommendation(4, 40) { it >= 4 })
        assertNull(firstPreparedRecommendation(4, 40) { it == 24 })
        assertNull(firstPreparedRecommendation(4, 4) { true })
    }

    @Test fun windowFillsBothDirectionsAndRespectsEdges() {
        for (count in 1..45) for (current in 0 until count) {
            val window = navigation.window(current, count)
            assertEquals(minOf(20, count - 1), window.size)
            assertEquals(window.size, window.distinct().size)
            assertTrue(window.all { it != current && it in 0 until count })
        }
        assertEquals(listOf(11, 9, 12, 8), navigation.window(10, 30).take(4))
        navigation.target(10, -1)
        assertEquals(listOf(9, 11, 8, 12), navigation.window(10, 30).take(4))
        assertTrue(navigation.window(-1, 30).isEmpty())
    }

    /**
     * 2026-12-18 (S621 measured): a BACKGROUND read may only prepare rows AHEAD of the
     * current one. Walking both directions made an already-played row a candidate
     * again once its prepared stream was consumed, so every pass burned a full
     * resolve on a drama nobody was going to see and cooled the signed routes.
     */
    @Test fun backgroundReadsOnlyPrepareRowsAhead() {
        for (count in 1..45) for (current in 0 until count) {
            val ahead = navigation.ahead(current, count)
            assertEquals(minOf(20, count - current - 1), ahead.size)
            assertEquals(ahead.size, ahead.distinct().size)
            assertTrue(ahead.all { it > current && it in 0 until count })
            assertEquals((current + 1 until count).take(20).toList(), ahead)
        }
        assertTrue(navigation.ahead(-1, 30).isEmpty())
        assertTrue(navigation.ahead(29, 30).isEmpty())
        assertEquals(listOf(11, 12, 13), navigation.ahead(10, 30).take(3))
    }

    @Test fun repeatedPressesAccumulateAndReverseInvalidatesStaleRequest() {
        val first = navigation.select(navigation.target(4, 1))
        assertEquals(5, first.index)
        assertEquals(6, navigation.select(navigation.target(4, 1)).index)
        val latest = navigation.select(navigation.target(4, -1))
        assertEquals(first.index, latest.index)
        assertNotSame(first, navigation.pending)
        assertEquals(4, navigation.target(4, -1))
        navigation.clear()
        assertNull(navigation.pending)
        assertEquals(3, navigation.target(4, -1))
    }

    @Test fun aPromotedRowKeepsTheQueuedRequestOnItsOwnDrama() {
        // move(9 -> 5): the promoted row lands on 5, rows 6..8 shift up by one.
        navigation.select(7)
        navigation.remap(9, 5)
        assertEquals(6, navigation.pending?.index)
        navigation.select(9)
        navigation.remap(9, 5)
        assertEquals(5, navigation.pending?.index)
        navigation.select(8)
        navigation.remap(9, 5)
        assertEquals(7, navigation.pending?.index)
        navigation.select(3)
        navigation.remap(9, 5)
        assertEquals(3, navigation.pending?.index)
        // move(5 -> 8): the promoted row lands on 8, rows 6..7 shift down by one.
        navigation.select(9)
        navigation.remap(5, 8)
        assertEquals(9, navigation.pending?.index)
        navigation.select(5)
        navigation.remap(5, 8)
        assertEquals(8, navigation.pending?.index)
        navigation.select(6)
        navigation.remap(5, 8)
        assertEquals(7, navigation.pending?.index)
        navigation.select(2)
        navigation.remap(5, 8)
        assertEquals(2, navigation.pending?.index)
    }

    @Test fun aSkippedRowShiftsTheQueuedRequestWithoutReplayingTheWrongDrama() {
        navigation.select(8)
        navigation.removeAt(5)
        assertEquals(7, navigation.pending?.index)
        navigation.select(4)
        navigation.removeAt(5)
        assertEquals(4, navigation.pending?.index)
        navigation.clear()
        navigation.removeAt(5)
        assertNull(navigation.pending)
    }

    /**
     * 2026-12-18: the switch latency is measured from the key press, so a queued
     * request must carry that uptime across every list mutation. Losing it made the
     * log report keyMs=-1 and hid the real switch time.
     */
    @Test fun aQueuedRequestKeepsItsKeyPressTimeAcrossRemapAndRemoval() {
        navigation.select(7, 12_345L)
        assertEquals(12_345L, navigation.pending?.keyTime)
        navigation.remap(9, 5)
        assertEquals(6, navigation.pending?.index)
        assertEquals(12_345L, navigation.pending?.keyTime)
        navigation.remap(5, 8)
        assertEquals(7, navigation.pending?.index)
        assertEquals(12_345L, navigation.pending?.keyTime)
        navigation.removeAt(3)
        assertEquals(6, navigation.pending?.index)
        assertEquals(12_345L, navigation.pending?.keyTime)
        navigation.select(2)
        assertEquals(0L, navigation.pending?.keyTime)
        navigation.clear()
        assertNull(navigation.pending)
    }
}
