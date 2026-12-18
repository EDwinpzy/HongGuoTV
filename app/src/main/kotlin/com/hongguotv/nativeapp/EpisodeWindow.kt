// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

internal class EpisodeHandoff<Result>(private val key: String) {
    private var receiver: ((Result?) -> Unit)? = null
    fun matches(selected: String) = selected == key
    fun claim(callback: (Result?) -> Unit) {
        check(receiver == null)
        receiver = callback
    }
    fun deliver(result: Result?): Boolean {
        val callback = receiver ?: return false
        receiver = null
        callback(result)
        return true
    }
}

/** Keep the same memory budget even when reserving one slot for going back. */
internal fun episodeWindow(ids: List<String>, current: Int, quality: Int, limit: Int): List<String> =
    buildList {
        fun addAt(index: Int) {
            if(size<limit && index in ids.indices) add("${ids[index]}:$quality")
        }
        addAt(current+1)
        addAt(current-1)
        for(offset in 2..limit) addAt(current+offset)
    }

internal fun nextEpisodeToPrepare(window: List<String>, ready: Set<String>, retries: Map<String,Long>, now: Long) =
    window.firstOrNull { it !in ready && now >= (retries[it] ?: 0L) }

internal class PrefetchBackoff {
    private var misses = 0
    private var retryAt = 0L

    fun allows(now: Long, urgent: Boolean) = urgent || now >= retryAt

    /** 2026-12-18: a new feed session must not inherit a 300s cooldown. */
    fun reset() {
        misses = 0
        retryAt = 0L
    }

    fun record(success: Boolean, now: Long): Long {
        if (success) {
            misses = 0
            retryAt = 0L
            return 0L
        }
        misses = (misses + 1).coerceAtMost(5)
        val delay = when (misses) {
            1 -> 0L
            2 -> 60_000L
            3 -> 120_000L
            4 -> 240_000L
            else -> 300_000L
        }
        retryAt = now + delay
        return delay
    }
}

/** Keep misses across switches, but allow only one normal playback lookup per next episode. */
internal class EpisodeRetries {
    val deadlines = mutableMapOf<String, Long>()
    private val promoted = mutableSetOf<String>()

    fun switchTo(window: List<String>, hasNext: Boolean = true) {
        deadlines.keys.retainAll(window.toSet())
        promoted.retainAll(deadlines.keys)
        if (hasNext) window.firstOrNull()?.let { if (needsRecovery(it)) deadlines[it] = 0L }
    }

    fun needsRecovery(key: String) = key in deadlines && key !in promoted

    fun recoverNext(key: String, next: String?) = key == next && needsRecovery(key)

    fun missed(key: String, next: String?, recovery: Boolean, now: Long) {
        if (recovery) promoted.add(key)
        val delay = when {
            key == next && key !in promoted -> 0L
            key in deadlines -> 45_000L
            else -> 15_000L
        }
        deadlines[key] = now + delay
    }

    fun forget(key: String) {
        deadlines.remove(key)
        promoted.remove(key)
    }
}

/** A distant download must never postpone an adjacent retry. */
internal fun episodePrefetchDelay(window: List<String>, ready: Set<String>, retries: Map<String,Long>,
                                  now: Long, nearCount: Int, cooldown: Long): Long =
    window.take(nearCount).filterNot { it in ready }
        .minOfOrNull { ((retries[it] ?: now)-now).coerceIn(0L,cooldown) } ?: cooldown
