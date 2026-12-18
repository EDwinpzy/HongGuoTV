// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import org.junit.Assert.*
import org.junit.Test

class EpisodeWindowTest {
    private val ids=(1..50).map { it.toString() }

    @Test fun consecutiveMissesPauseBackgroundWithoutBlockingTheNextEpisode() {
        val backoff = PrefetchBackoff()
        assertEquals(0L, backoff.record(false, 0))
        assertTrue(backoff.allows(1, false))
        assertEquals(60_000L, backoff.record(false, 1))
        assertFalse(backoff.allows(60_000, false))
        assertTrue(backoff.allows(2, true))
        assertTrue(backoff.allows(60_001, false))
        assertEquals(120_000L, backoff.record(false, 60_001))
        assertEquals(240_000L, backoff.record(false, 180_001))
        assertEquals(300_000L, backoff.record(false, 420_001))
        assertEquals(300_000L, backoff.record(false, 720_001))
        assertEquals(0L, backoff.record(true, 720_002))
        assertTrue(backoff.allows(720_003, false))
        assertEquals(0L, backoff.record(false, 720_004))
    }

    @Test fun onlyNextMissGetsOneNormalLookupAcrossSwitches() {
        val retries = EpisodeRetries()
        retries.missed("818", "817", false, 1000L)
        assertFalse(retries.recoverNext("818", "817"))
        assertEquals(16000L, retries.deadlines.getValue("818"))
        retries.switchTo(listOf("818", "816", "819"))
        assertEquals(0L, retries.deadlines.getValue("818"))
        assertTrue(retries.recoverNext("818", "818"))
        retries.missed("818", "818", true, 2000L)
        retries.switchTo(listOf("818", "816", "819"))
        assertFalse(retries.recoverNext("818", "818"))
        assertEquals(47000L, retries.deadlines.getValue("818"))
        retries.forget("818")
        assertTrue(retries.deadlines.isEmpty())
    }

    @Test fun firstMissRetriesSoonAndDistantMissesBackOff() {
        val retries = EpisodeRetries()
        retries.missed("2", "2", false, 1000L)
        retries.missed("5", "2", false, 1000L)
        assertEquals(1000L, retries.deadlines.getValue("2"))
        retries.missed("5", "2", false, 16000L)
        assertEquals(61000L, retries.deadlines.getValue("5"))
        retries.switchTo(emptyList())
        assertTrue(retries.deadlines.isEmpty())
    }

    @Test fun handoffRequiresMatchingEpisodeAndQualityAndDeliversOnce() {
        val pending=EpisodeHandoff<String>("2:1080")
        assertFalse(pending.matches("3:1080"))
        assertFalse(pending.matches("2:720"))
        assertTrue(pending.matches("2:1080"))
        assertFalse(pending.deliver("unclaimed"))
        val results=mutableListOf<String?>()
        pending.claim { results.add(it) }
        assertTrue(pending.deliver("video"))
        assertFalse(pending.deliver(null))
        assertEquals(listOf("video"),results)
    }

    @Test fun failedHandoffFallsBackOnce() {
        val pending=EpisodeHandoff<String>("2:720")
        var retries=0
        pending.claim { if(it==null) retries++ }
        assertTrue(pending.deliver(null))
        assertFalse(pending.deliver(null))
        assertEquals(1,retries)
    }

    @Test fun adjacentEpisodesComeFirstWithoutGrowingTheCache() {
        val window=episodeWindow(ids,10,1080,20)
        assertEquals(listOf("12:1080","10:1080","13:1080"),window.take(3))
        assertEquals(20,window.distinct().size)
        assertFalse("11:1080" in window)
        assertEquals("30:1080",window.last())
    }

    @Test fun forwardBackAndQualityChange() {
        val ready=episodeWindow(ids,0,720,20).toMutableSet()
        assertTrue(ready.remove("2:720"))
        ready.add("1:720")
        ready.retainAll(episodeWindow(ids,1,720,20).toSet())
        assertTrue(ready.remove("1:720"))
        assertEquals("2:1080",nextEpisodeToPrepare(episodeWindow(ids,0,1080,20),ready,emptyMap(),0))
        assertEquals(listOf("49:720"),episodeWindow(ids,49,720,20))
        assertTrue(episodeWindow(listOf("1"),0,720,20).isEmpty())
    }

    @Test fun oneSlowEpisodeDoesNotBlockTheOtherDirection() {
        val window=episodeWindow(ids,1,720,20)
        val retry=mapOf("3:720" to 15000L)
        assertEquals("1:720",nextEpisodeToPrepare(window,emptySet(),retry,14999))
        assertEquals("3:720",nextEpisodeToPrepare(window,emptySet(),retry,15000))
        assertNull(nextEpisodeToPrepare(window,window.toSet(),retry,15000))
    }

    @Test fun onlyDistantSlotsWaitForTheFullCooldown() {
        val window=episodeWindow(ids,1,720,20)
        fun delay(ready: Set<String>, retries: Map<String,Long> = emptyMap()) =
            episodePrefetchDelay(window,ready,retries,12000,3,8000)
        assertEquals(0L,delay(setOf("3:720")))
        assertEquals(0L,delay(setOf("3:720","1:720")))
        assertEquals(3000L,delay(setOf("1:720","4:720"),mapOf("3:720" to 15000L)))
        assertEquals(8000L,delay(window.take(3).toSet()))
    }
}
