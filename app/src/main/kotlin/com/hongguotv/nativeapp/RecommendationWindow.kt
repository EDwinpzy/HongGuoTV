package com.hongguotv.nativeapp

internal const val VIDEO_CACHE_LIMIT = 20

internal class RecommendationNavigation {
    class Request(val index: Int)

    var pending: Request? = null
        private set
    var direction = 1
        private set

    fun target(current: Int, step: Int): Int {
        direction = step
        return (pending?.index ?: current) + step
    }

    fun select(index: Int) = Request(index).also { pending = it }

    fun clear() {
        pending = null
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
