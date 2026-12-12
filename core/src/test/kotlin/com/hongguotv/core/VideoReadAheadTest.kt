package com.hongguotv.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class VideoReadAheadTest {
    private val block = 256 * 1024
    private val content = ByteArray(4 * block) { (it xor (it shr 16)).toByte() }.also {
        (be32(8) + "ftyp".toByteArray() + be32(8) + "moov".toByteArray()).copyInto(it)
    }

    @Test
    fun consumesCachedTailWhileNextRangeIsBlockedAndResumesExactlyAtBoundary() {
        val started = CountDownLatch(1)
        val unstall = CountDownLatch(1)
        val start = (block - 32).toLong()
        val length = 80L
        try {
            withVideo(handler = { exchange, from, to ->
                if (from == block) {
                    started.countDown()
                    check(unstall.await(4, SECONDS))
                }
                send(exchange, from, to)
            }) { video ->
                VideoReadAhead(video).use { reader ->
                    assertArrayEquals(content.copyOfRange(block - 32, block), reader.read(start, length))
                    assertTrue(started.await(2, SECONDS))
                    unstall.countDown()
                    assertArrayEquals(content.copyOfRange(block, block + 48), reader.read(block.toLong(), 48))
                }
            }
        } finally {
            unstall.countDown()
        }
    }

    @Test
    fun seekCancelsOutstandingRangeAndReadsFromTheNewOffset() {
        val started = CountDownLatch(1)
        val canceled = CountDownLatch(1)
        val unstall = CountDownLatch(1)
        val http = OkHttpClient.Builder().eventListener(object : EventListener() {
            override fun canceled(call: Call) {
                if (call.request().header("Range")?.startsWith("bytes=$block-") == true) canceled.countDown()
            }
        }).build()
        try {
            withVideo(http, handler = { exchange, from, to ->
                if (from == block) {
                    started.countDown()
                    check(unstall.await(4, SECONDS))
                } else send(exchange, from, to)
            }) { video ->
                VideoReadAhead(video).use { reader ->
                    assertEquals(block, reader.read(0, content.size.toLong()).size)
                    assertTrue(started.await(2, SECONDS))
                    val seek = 3 * block + 123
                    assertArrayEquals(content.copyOfRange(seek, seek + 128), reader.read(seek.toLong(), 128))
                    assertTrue(canceled.await(2, SECONDS))
                    unstall.countDown()
                }
            }
        } finally {
            unstall.countDown()
        }
    }

    @Test
    fun shortResponseAndTransientHttpFailureDoNotLoseOrDuplicateBytes() {
        val failed = AtomicBoolean()
        withVideo(handler = { exchange, from, to ->
            when {
                from == block -> send(exchange, from, from + 63)
                from == block + 64 && failed.compareAndSet(false, true) -> exchange.sendResponseHeaders(503, -1)
                else -> send(exchange, from, to)
            }
        }) { video ->
            VideoReadAhead(video).use { reader ->
                assertArrayEquals(content.copyOfRange(block, block + 500), reader.read(block.toLong(), 500))
                assertTrue(failed.get())
            }
        }
    }

    private fun send(exchange: HttpExchange, from: Int, to: Int) {
        exchange.responseHeaders.set("Content-Range", "bytes $from-$to/${content.size}")
        exchange.sendResponseHeaders(206, (to - from + 1).toLong())
        exchange.responseBody.write(content, from, to - from + 1)
    }

    private fun withVideo(
        http: OkHttpClient = OkHttpClient(),
        handler: (HttpExchange, Int, Int) -> Unit,
        run: (RemoteVideo) -> Unit,
    ) {
        val executor = Executors.newCachedThreadPool()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = executor
        server.createContext("/stream") { exchange ->
            exchange.use {
                val (from, to) = exchange.requestHeaders.getFirst("Range").removePrefix("bytes=").split("-")
                handler(exchange, from.toInt(), to.toInt())
            }
        }
        server.start()
        try {
            val info = StreamInfo("http://127.0.0.1:${server.address.port}/stream", null, "720P", "h264", 1280, 720, 720)
            RemoteVideo(http, info).use { run(it.prepare()) }
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }
}
