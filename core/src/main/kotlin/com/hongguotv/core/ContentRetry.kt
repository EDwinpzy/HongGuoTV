// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/**
 * Backoff for the content chains (detail page, next-season lookup) that are now
 * resolved silently in the background.
 *
 * These chains used to end on the first failed attempt, so one stalled route
 * turned into a visible "接口暂时没有响应，正在自动重试" page or a season that
 * never switched. A retry that starts within a second recovers the common case
 * (a single stalled host) before the user notices, and the cap keeps a truly
 * unreachable upstream from turning into a tight request loop.
 */
object ContentRetry {
    /** Delay before attempt number [attempt] (1 = the first retry). */
    fun delayMs(attempt: Int): Long = when {
        attempt <= 1 -> 1_000L
        attempt <= 2 -> 2_000L
        attempt <= 3 -> 4_000L
        attempt <= 5 -> 8_000L
        else -> 15_000L
    }
}
