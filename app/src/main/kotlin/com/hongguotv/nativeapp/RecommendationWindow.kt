package com.hongguotv.nativeapp

internal const val VIDEO_CACHE_LIMIT = 20

internal fun firstPreparedRecommendation(start: Int, count: Int, prepared: (Int) -> Boolean): Int? =
    (start until minOf(count, start + VIDEO_CACHE_LIMIT)).firstOrNull(prepared)

internal class RecommendationNavigation {
    /**
     * 2026-12-18: [keyTime] is the uptime the user pressed the key that produced this
     * request. The switch latency log measured from the first frame back to that press,
     * so a queued (not yet delivered) request must carry it across remap/removeAt.
     */
    class Request(val index: Int, val keyTime: Long = 0L)

    var pending: Request? = null
        private set
    var direction = 1
        private set

    fun target(current: Int, step: Int): Int {
        direction = step
        return (pending?.index ?: current) + step
    }

    fun select(index: Int, keyTime: Long = 0L) = Request(index, keyTime).also { pending = it }

    /**
     * 2026-12-18: a prepared row is moved from [from] to [to] inside the feed list.
     * The pending request stores an index, so it must follow the same move or the
     * next press lands on a different drama than the one the user asked for.
     */
    fun remap(from: Int, to: Int) {
        val current = pending ?: return
        pending = Request(
            when {
                current.index == from -> to
                current.index in (to + 1)..from -> current.index - 1
                current.index in from until to -> current.index + 1
                else -> current.index
            },
            current.keyTime,
        )
    }

    /** 2026-12-18: a skipped row is deleted from the feed list; shift a queued request. */
    fun removeAt(index: Int) {
        val current = pending ?: return
        pending = Request(
            if (current.index > index) current.index - 1 else current.index,
            current.keyTime,
        )
    }

    fun clear() {
        pending = null
    }

    /**
     * Rows a BACKGROUND read may prepare. Measured on S621 (v1.1.58): the window
     * walked BOTH directions, so a row the user had already played became a
     * candidate again as soon as its prepared stream was consumed and every pass
     * burned a full resolve on a drama nobody was going to see - the misses then
     * cooled the signed routes and the next press paid a cold switch. A background
     * read only ever prepares what is AHEAD of the current row; going back is
     * served by the stream `playEpisode` parks in the cache on the way forward.
     */
    fun ahead(current: Int, count: Int): List<Int> = buildList {
        if (current !in 0 until count) return@buildList
        for (index in (current + 1) until count) {
            add(index)
            if (size == VIDEO_CACHE_LIMIT) return@buildList
        }
    }

    fun window(current: Int, count: Int): List<Int> = buildList {
        if (current !in 0 until count) return@buildList
        for (distance in 1..VIDEO_CACHE_LIMIT) {
            for (step in listOf(direction, -direction)) {
                val index = current + distance * step
                if (index in 0 until count) add(index)
                if (this.size == VIDEO_CACHE_LIMIT) return@buildList
            }
        }
    }
}
