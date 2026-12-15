package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContentRetryTest {
    @Test fun firstRetriesAreFastSoAStalledHostRecoversBeforeTheUserNotices() {
        assertEquals(1_000L, ContentRetry.delayMs(1))
        assertEquals(2_000L, ContentRetry.delayMs(2))
        assertEquals(4_000L, ContentRetry.delayMs(3))
    }

    @Test fun delaysNeverDecreaseAndStayBounded() {
        val delays = (1..40).map { ContentRetry.delayMs(it) }
        assertEquals(delays.sorted(), delays)
        assertTrue(delays.all { it in 1_000L..15_000L })
        assertEquals(15_000L, ContentRetry.delayMs(6))
        assertEquals(15_000L, ContentRetry.delayMs(40))
    }
}
