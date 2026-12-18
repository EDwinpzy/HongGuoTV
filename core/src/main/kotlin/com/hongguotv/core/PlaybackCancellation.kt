// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.SocketTimeoutException

/**
 * 2026-12-18 (S621 measured, v1.1.58): one cancellation verdict for the whole
 * playback chain.
 *
 * `RequestScope.cancel()` only calls `Call.cancel()`, and OkHttp reports that as
 * a PLAIN `java.io.IOException("Canceled")` on the reading thread. The chain used
 * to see it as a channel failure: the scheduler counted it as a failed route,
 * marked the identity recoverable and rotated EVERY channel identity, and the
 * background prefetch logged "speculative miss" / "channel ladder failed" for
 * work the app itself had cancelled. That turned one rapid key press into an
 * identity storm plus a 15s prefetch cooldown - the measured cause of the slow
 * recommendation switch.
 *
 * A cancelled read must therefore be re-thrown immediately: no route health
 * penalty, no retry sleep, no identity rotation.
 */
object PlaybackCancellation {
    private val words = listOf("cancel", "取消")

    /** True when [error] (or any cause) means "this read was cancelled", not "the channel failed". */
    fun isCancelled(error: Throwable?): Boolean {
        if (error == null) return false
        if (Thread.currentThread().isInterrupted) return true
        // The scope that owns this thread already told the read to stop; whatever
        // OkHttp/IO surfaces afterwards is a consequence, not a channel failure.
        if (RequestScope.currentCancelled()) return true
        return generateSequence(error) { it.cause }.take(8).any { link ->
            when {
                // A budget deadline is a TIMEOUT, never a cancellation.
                link is SocketTimeoutException -> false
                link is InterruptedIOException ->
                    link.message?.contains("timeout", ignoreCase = true) != true
                link is SocketException -> mentions(link)
                link is IOException -> mentions(link)
                else -> false
            }
        }
    }

    /** True when the current thread must stop right now (budget, scope or interrupt). */
    fun isCancelledNow(): Boolean = Thread.currentThread().isInterrupted

    private fun mentions(error: IOException): Boolean {
        val message = error.message ?: return false
        // OkHttp: IOException("Canceled"). RequestScope: InterruptedIOException("请求已取消").
        return message.equals("Canceled", ignoreCase = true) ||
            words.any { message.contains(it, ignoreCase = true) }
    }
}
