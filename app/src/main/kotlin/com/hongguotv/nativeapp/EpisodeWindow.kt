// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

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

/** A distant download must never postpone an adjacent retry. */
internal fun episodePrefetchDelay(window: List<String>, ready: Set<String>, retries: Map<String,Long>,
                                  now: Long, nearCount: Int, cooldown: Long): Long =
    window.take(nearCount).filterNot { it in ready }
        .minOfOrNull { ((retries[it] ?: now)-now).coerceIn(0L,cooldown) } ?: cooldown
