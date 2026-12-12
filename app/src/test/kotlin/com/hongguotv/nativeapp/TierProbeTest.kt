package com.hongguotv.nativeapp

import com.hongguotv.core.MediaRangeHttpException
import com.hongguotv.core.PlaybackBudget
import com.hongguotv.core.RemoteVideo
import com.hongguotv.core.StreamInfo
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class TierProbeTest {
    private val hd = StreamInfo("https://cdn/hd.mp4", null, "1080P", "h264", 1920, 1080, 1080)
    private val sd = StreamInfo("https://cdn/sd.mp4", null, "480P", "h264", 854, 480, 480)
    private val attempts = listOf(PlaybackAttempt(hd, false), PlaybackAttempt(sd, false))
    private val http = OkHttpClient()

    @Test
    fun returnsPreferredTierWhileLowerTierIsStillBlockedAndClosesLateResult() {
        val pool = Executors.newFixedThreadPool(2)
        val caller = Executors.newSingleThreadExecutor()
        val lowerStarted = CountDownLatch(1)
        val releaseLower = CountDownLatch(1)
        val preferred = RemoteVideo(http, hd)
        val abandoned = RemoteVideo(http, sd)
        try {
            val result = caller.submit<Map<StreamInfo, TierProbe>> {
                probeTiers(attempts, pool, accept = { _, _ -> true }) { tier ->
                    if (tier == sd) {
                        lowerStarted.countDown()
                        check(releaseLower.await(5, SECONDS))
                        TierProbe.Opened(abandoned, null)
                    } else {
                        check(lowerStarted.await(5, SECONDS))
                        TierProbe.Opened(preferred, null)
                    }
                }
            }
            val outcomes = result.get(2, SECONDS)
            assertEquals(setOf(hd), outcomes.keys)
            assertSame(preferred, (outcomes.getValue(hd) as TierProbe.Opened).video)
            assertEquals(0, preferred.read(0, 1).size)
            releaseLower.countDown()
            pool.shutdown()
            assertTrue(pool.awaitTermination(2, SECONDS))
            assertThrows(IOException::class.java) { abandoned.read(0, 1) }
        } finally {
            releaseLower.countDown()
            caller.shutdownNow()
            pool.shutdownNow()
            preferred.close()
            abandoned.close()
        }
    }

    @Test
    fun fallsThroughToCompatibleTierAndClosesRejectedTier() {
        val incompatible = RemoteVideo(http, hd)
        val compatible = RemoteVideo(http, sd)
        val outcomes = probeTiers(attempts, accept = { attempt, _ -> attempt.tier == sd }) { tier ->
            TierProbe.Opened(if (tier == hd) incompatible else compatible, null)
        }
        assertEquals(setOf(sd), outcomes.keys)
        assertThrows(IOException::class.java) { incompatible.read(0, 1) }
        compatible.close()
    }

    @Test
    fun probeInheritsDeadlineAndPreservesCompletedFallbackAfterTimeout() {
        val lowerFinished = CountDownLatch(1)
        val releasePreferred = CountDownLatch(1)
        val compatible = RemoteVideo(http, sd)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val outcomes = PlaybackBudget.run(500) {
                probeTiers(attempts, pool, accept = { _, _ -> true }) { tier ->
                    check((PlaybackBudget.remainingMillis() ?: 0L) in 1L..500L)
                    if (tier == hd) {
                        check(lowerFinished.await(2, SECONDS))
                        check(releasePreferred.await(2, SECONDS))
                        TierProbe.Failed(SocketTimeoutException())
                    } else {
                        lowerFinished.countDown()
                        TierProbe.Opened(compatible, null)
                    }
                }
            }
            assertTrue((outcomes.getValue(hd) as TierProbe.Failed).error is SocketTimeoutException)
            assertSame(compatible, (outcomes.getValue(sd) as TierProbe.Opened).video)
        } finally {
            releasePreferred.countDown()
            pool.shutdownNow()
            compatible.close()
        }
    }

    @Test
    fun cancelledProbeCancelsTheSelection() {
        assertThrows(InterruptedIOException::class.java) {
            probeTiers(attempts, accept = { _, _ -> true }) { tier ->
                if (tier == hd) TierProbe.Failed(InterruptedIOException("播放请求已取消"))
                else TierProbe.Opened(RemoteVideo(http, tier), null)
            }
        }
    }

    @Test
    fun expiredUrlIsRecognizedThroughThePlayerErrorCause() {
        assertTrue(needsFreshPlaybackUrl(IOException("source", MediaRangeHttpException(403))))
        assertFalse(needsFreshPlaybackUrl(IOException("source", SocketTimeoutException())))
        assertFalse(needsFreshPlaybackUrl(MediaRangeHttpException(400)))
    }
}
