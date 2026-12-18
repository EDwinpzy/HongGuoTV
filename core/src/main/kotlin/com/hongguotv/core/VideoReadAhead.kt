// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.Closeable
import java.io.InterruptedIOException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Hands the extractor one block at a time, with at most one sequential Range in flight. */
class VideoReadAhead(private val video: RemoteVideo) : Closeable {
    private data class Pending(val start: Long, val size: Int, val scope: RequestScope, val bytes: Future<ByteArray>)
    private var pending: Pending? = null

    /** Called serially by the loader. [remaining] is the current DataSpec boundary. */
    fun read(start: Long, remaining: Long): ByteArray {
        val size = minOf(BLOCK_BYTES, remaining).toInt()
        val next = pending
        val bytes = if (next != null && next.start == start && next.size == size) {
            try {
                next.bytes.get()
            } catch (error: InterruptedException) {
                close()
                Thread.currentThread().interrupt()
                throw InterruptedIOException("播放请求已取消").apply { initCause(error) }
            } catch (error: ExecutionException) {
                throw error.cause ?: error
            } finally {
                pending = null
            }
        } else {
            close()
            video.readBlock(start, size)
        }
        val left = remaining - bytes.size
        if (bytes.isNotEmpty() && left > 0) {
            val nextStart = start + bytes.size
            val nextSize = minOf(BLOCK_BYTES, left).toInt()
            val scope = RequestScope()
            pending = Pending(
                nextStart, nextSize, scope,
                executor.submit<ByteArray> { scope.run { video.readBlock(nextStart, nextSize) } },
            )
        }
        return bytes
    }

    override fun close() {
        pending?.let {
            it.scope.cancel()
            it.bytes.cancel(true)
        }
        pending = null
    }

    private companion object {
        const val BLOCK_BYTES = 256 * 1024L
        // 2026-12-18 (S621 measured): every live player owns one VideoDataSource, and each
        // of those keeps one block read-ahead in flight. A rapid recommendation press has
        // the active player, the parked previousPreview and the pre-decoding standby alive
        // at once, so two threads made a block wait for a full ~1.1 s block download
        // (hg_a3: "cached=true" yet "buffering ended stalledMs=1329"). Four threads keep
        // one block per player in flight.
        val executor = Executors.newFixedThreadPool(4) { runnable ->
            Thread(runnable, "hongguotv-video-read").apply { isDaemon = true }
        }
    }
}
