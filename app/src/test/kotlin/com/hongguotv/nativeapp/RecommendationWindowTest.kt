package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test

class RecommendationWindowTest {
    private val navigation = RecommendationNavigation()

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
}
