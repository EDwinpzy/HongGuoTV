package com.hongguotv.core

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * JVM live probe: time each step of the detail chain that the TV's
 * "正在获取剧集…" retry page waits on. Run manually (hits the live API):
 *   gradlew :core:test --tests "com.hongguotv.core.DetailTimeoutProbeTest"
 */
class DetailTimeoutProbeTest {
    private fun step(name: String, action: () -> String) {
        val started = System.nanoTime()
        try {
            val note = action()
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            println("OK   $name ${ms}ms $note")
        } catch (problem: Exception) {
            val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            var cause: Throwable? = problem
            val chain = generateSequence { cause?.also { cause = it.cause } }
                .take(5)
                .joinToString(" <- ") { "${it.javaClass.simpleName}:${it.message?.take(80)}" }
            println("FAIL $name ${ms}ms $chain")
        }
    }

    @org.junit.Test
    fun probe() {
        val http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .build()
        val repo = ContentRepository(http)
        for (id in listOf("7697297370484050968", "7692703661939510334")) {
            println("=== series $id ===")
            step("detail") { val d = repo.detail(id); "episodes=${d.episodes.size} title=${d.series.title}" }
            step("related") { "rows=${repo.related(id).size}" }
            step("seriesSeasons") { "rows=${repo.seriesSeasons(Series(id, "probe")).size}" }
        }
    }
}
