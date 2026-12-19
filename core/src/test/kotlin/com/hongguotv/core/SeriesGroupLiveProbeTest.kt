package com.hongguotv.core

import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Live check of the official `series_group_id` season grouping against the real
 * platform. Opt-in only:
 *
 *   $env:HONGGUOTV_LIVE_PROBE="1"
 *   .\gradlew.bat :core:test --tests "com.hongguotv.core.SeriesGroupLiveProbeTest"
 */
class SeriesGroupLiveProbeTest {
    @Test fun probe() {
        assumeTrue(System.getenv("HONGGUOTV_LIVE_PROBE") == "1")
        val repo = ContentRepository()
        val targets = listOf(
            "7716712401663429694" to "化身黄毛，冰川校花赖上我第四季（改名季）",
            "7701272618401270809" to "穿成反派黄毛，冰川校花赖上我（第一季）",
            "7671966197985856536" to "持械入宋：第一季",
            "7503744492189535257" to "出租车诡事（无系列）",
        )
        for ((id, label) in targets) {
            val started = System.currentTimeMillis()
            val rows = try {
                repo.seriesSeasons(Series(id, label))
            } catch (problem: Exception) {
                println("======== $label ($id) FAILED: $problem")
                continue
            }
            val elapsed = System.currentTimeMillis() - started
            println("======== $label ($id) rows=${rows.size} elapsedMs=$elapsed")
            rows.forEach { row ->
                println(
                    "  ${row.season} id=${row.series.id} group=${row.group.ifBlank { "-" }} " +
                        "upcoming=${row.upcoming} title=${row.series.title}",
                )
            }
        }
    }
}
