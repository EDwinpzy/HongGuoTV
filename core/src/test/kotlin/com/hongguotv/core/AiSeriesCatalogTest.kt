// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AiSeriesCatalogTest {
    private fun work(id: String, title: String, season: String, official: Boolean = true) =
        RelatedWork(Series(id, title), season, upcoming = false, officialSeason = official)

    private val noGroups: (String) -> String = { "" }
    private val noRelated: (String) -> List<RelatedWork> = { emptyList() }

    private class FakeSource(private val pages: List<CatalogPage>) : AiSeriesSource {
        var resets = 0
        val requested = mutableListOf<Int>()
        override fun reset() { resets++ }
        override fun page(page: Int): CatalogPage {
            requested += page
            return pages.getOrElse(page - 1) { CatalogPage(emptyList(), false) }
        }
    }

    private fun series(id: String, title: String) =
        Series(id, title, landscape = true, contentType = ContentType.AI)

    @Test fun keepsOnlyRowsWithAnOfficialSeasonSibling() {
        val source = FakeSource(listOf(
            CatalogPage(listOf(series("1", "有季的剧"), series("2", "单季剧"), series("3", "同IP衍生")), true),
        ))
        val rows = mapOf(
            "1" to listOf(work("11", "有季的剧第二季", "第2季")),
            "2" to emptyList(),
            "3" to listOf(work("31", "别的剧", "同IP", official = false)),
        )
        val page = AiSeriesCatalog(source, noGroups, { rows[it].orEmpty() }).page(1)

        assertEquals(listOf("1"), page.items.map { it.id })
        assertTrue(page.hasMore)
        // Two seasons in total: the sibling plus the row itself.
        assertEquals("共 2 季 · 共 10 集".substringBefore(" · "), page.items.first().badge.substringBefore(" · "))
        // The count also rides its own field, so the feed's info panel can read it
        // after the queue and the detail fetch rebuilt the Series.
        assertEquals(2, page.items.first().seasons)
        assertEquals(ContentType.AI, page.items.first().contentType)
    }

    @Test fun aRowWhoseProbeFailedIsNeverShownUnverified() {
        val source = FakeSource(listOf(
            CatalogPage(listOf(series("1", "探测失败的剧"), series("2", "正常的剧")), true),
        ))
        val page = AiSeriesCatalog(source, noGroups, { id ->
            if (id == "1") throw IOException("相关作品超时") else listOf(work("21", "正常的剧第二季", "第2季"))
        }).page(1)

        assertEquals(listOf("2"), page.items.map { it.id })
    }

    @Test fun aPageWhoseProbesAllFailedIsNotReportedAsAnEmptyCatalog() {
        val source = FakeSource(listOf(CatalogPage(listOf(series("1", "被限流的剧")), true)))
        val failed = runCatching {
            AiSeriesCatalog(source, noGroups, { throw IOException("相关作品接口暂不可用") }).page(1)
        }.exceptionOrNull()

        // The catalog did not run dry: the probes never answered, so the caller must
        // be told to retry instead of showing "nothing to recommend".
        assertTrue("actual=${failed?.javaClass?.simpleName} ${failed?.message}", failed is AiSeriesProbeUnavailableException)
    }

    @Test fun aPageWhereEveryProbeAnsweredNoIsAnHonestEmptyCatalog() {
        val source = FakeSource(listOf(CatalogPage(listOf(series("1", "单季剧")), true)))
        val failed = runCatching { AiSeriesCatalog(source, noGroups, noRelated).page(1) }.exceptionOrNull()

        assertTrue(failed is NoNewRecommendationsException)
    }

    @Test fun oneFailedProbeDoesNotHideTheRowsThatDidAnswer() {
        val source = FakeSource(listOf(
            CatalogPage(listOf(series("1", "探测失败的剧"), series("2", "有季的剧")), true),
        ))
        val page = AiSeriesCatalog(source, noGroups, { id ->
            if (id == "1") throw IOException("超时") else listOf(work("21", "有季的剧第二季", "第2季"))
        }).page(1)

        assertEquals(listOf("2"), page.items.map { it.id })
    }

    @Test fun aProbeThatTimesOutIsNotCountedAsAnAnswer() {
        val source = FakeSource(listOf(CatalogPage(listOf(series("1", "卡住的剧")), true)))
        val catalog = AiSeriesCatalog(
            source,
            { Thread.sleep(5_000); "" },
            { Thread.sleep(5_000); emptyList() },
            probeWorkers = 1,
            probeTimeoutMs = 400L,
        )
        val started = System.currentTimeMillis()
        val failed = runCatching { catalog.page(1) }.exceptionOrNull()

        assertTrue("actual=${failed?.javaClass?.simpleName} ${failed?.message}", failed is AiSeriesProbeUnavailableException)
        assertTrue(System.currentTimeMillis() - started < 3_000)
    }

    @Test fun anUpcomingSeasonStillProvesTheRowIsASeries() {
        val source = FakeSource(listOf(
            CatalogPage(listOf(series("1", "新剧第一季")), true),
        ))
        val page = AiSeriesCatalog(source, noGroups, {
            listOf(RelatedWork(Series("11", "新剧第二季"), "第2季", upcoming = true, officialSeason = true))
        }).page(1)

        assertEquals(listOf("1"), page.items.map { it.id })
    }

    @Test fun firstPageWithNothingProvenThrowsInsteadOfShowingAnEmptyGrid() {
        val source = FakeSource(listOf(CatalogPage(listOf(series("1", "单季剧")), true)))
        val failed = runCatching { AiSeriesCatalog(source, noGroups, noRelated).page(1) }.exceptionOrNull()

        assertTrue(failed is NoNewRecommendationsException)
    }

    @Test fun aLaterPageWithNothingProvenEndsTheScroll() {
        val source = FakeSource(listOf(
            CatalogPage(listOf(series("1", "有季的剧")), true),
            CatalogPage(listOf(series("2", "单季剧")), true),
        ))
        val catalog = AiSeriesCatalog(source, noGroups, { id ->
            if (id == "1") listOf(work("11", "有季的剧第二季", "第2季")) else emptyList()
        })

        assertEquals(listOf("1"), catalog.page(1).items.map { it.id })
        val second = catalog.page(2)
        assertTrue(second.items.isEmpty())
        assertTrue(!second.hasMore)
    }

    @Test fun aBrokenLaterPageKeepsWhatTheGridAlreadyHas() {
        val source = object : AiSeriesSource {
            var resets = 0
            override fun reset() { resets++ }
            override fun page(page: Int): CatalogPage =
                if (page == 1) CatalogPage(listOf(series("1", "有季的剧")), true)
                else throw IOException("推荐续页失败")
        }
        val catalog = AiSeriesCatalog(source, noGroups, { listOf(work("11", "有季的剧第二季", "第2季")) })

        assertEquals(listOf("1"), catalog.page(1).items.map { it.id })
        val second = catalog.page(2)
        assertTrue(second.items.isEmpty())
        assertTrue(!second.hasMore)
        // The half-used server session is dropped, so a retry can start from page 1.
        assertTrue(source.resets >= 1)
    }

    @Test fun aRowAlreadyServedIsNotProbedOrOfferedTwice() {
        val source = FakeSource(listOf(
            CatalogPage(listOf(series("1", "有季的剧")), true),
            CatalogPage(listOf(series("1", "有季的剧"), series("2", "另一部")), true),
        ))
        val probed = mutableListOf<String>()
        val catalog = AiSeriesCatalog(source, noGroups, { id ->
            probed += id
            listOf(work(id + "1", "有季的剧第二季", "第2季"))
        })

        catalog.page(1)
        val second = catalog.page(2)
        assertEquals(listOf("2"), second.items.map { it.id })
        assertEquals(listOf("1", "2"), probed)
    }

    @Test fun aNewVisitStartsANewServerBatch() {
        val source = FakeSource(listOf(
            CatalogPage(listOf(series("1", "有季的剧")), true),
            CatalogPage(listOf(series("2", "另一部")), true),
        ))
        val catalog = AiSeriesCatalog(source, noGroups, { listOf(work(it + "1", "第二季", "第2季")) })

        catalog.page(1)
        catalog.page(2)
        assertEquals(listOf("1"), catalog.page(1).items.map { it.id })
        assertEquals(listOf(1, 2, 1), source.requested)
    }

    @Test fun aBlankTitleIsNeverOffered() {
        val source = FakeSource(listOf(
            CatalogPage(listOf(series("1", " "), series("2", "正常的剧")), true),
        ))
        val probed = mutableListOf<String>()
        val page = AiSeriesCatalog(source, noGroups, { id ->
            probed += id
            listOf(work(id + "1", "第二季", "第2季"))
        }).page(1)

        assertEquals(listOf("2"), page.items.map { it.id })
        assertEquals(listOf("2"), probed)
    }

    @Test fun everyCandidateIsProbedInParallelAndOrderIsKept() {
        val source = FakeSource(listOf(
            CatalogPage((1..8).map { series("$it", "剧目$it") }, true),
        ))
        val page = AiSeriesCatalog(source, noGroups, { id ->
            Thread.sleep(120)
            listOf(work(id + "9", "剧目${id}第二季", "第2季"))
        }, probeWorkers = 8).page(1)

        assertEquals((1..8).map { "$it" }, page.items.map { it.id })
    }

    @Test fun sharedOfficialSeriesGroupProvesRowsWithoutCallingRelated() {
        val source = FakeSource(listOf(CatalogPage(listOf(
            series("1", "剧第一季"),
            series("2", "剧第二季"),
            series("3", "单季剧"),
        ), true)))
        val groups = mapOf("1" to "g1", "2" to "g1", "3" to "g3")
        val probedRelated = mutableListOf<String>()
        val page = AiSeriesCatalog(source, { groups[it].orEmpty() }, { id ->
            probedRelated += id
            emptyList()
        }).page(1)

        assertEquals(listOf("1", "2"), page.items.map { it.id })
        assertEquals(listOf("3"), probedRelated)
        assertEquals(2, page.items.first().seasons)
        assertEquals(2, page.items[1].seasons)
    }

    @Test fun aUniqueGroupIsNotAProvenSeriesAndFallsBackOnlyThroughRelated() {
        val source = FakeSource(listOf(
            CatalogPage(listOf(series("1", "单季剧")), true),
            CatalogPage(listOf(series("2", "另一部单季剧"), series("3", "有季的剧")), true),
        ))
        val groups = mapOf("1" to "g1", "2" to "g2", "3" to "g3")
        val probedGroups = mutableListOf<String>()
        val probedRelated = mutableListOf<String>()
        val catalog = AiSeriesCatalog(source, { id ->
            probedGroups += id
            groups[id].orEmpty()
        }, { id ->
            probedRelated += id
            if (id == "3") listOf(work("31", "有季的剧第二季", "第2季")) else emptyList()
        }, probeWorkers = 1)

        val first = catalog.page(1)
        assertEquals(listOf("3"), first.items.map { it.id })
        assertEquals(listOf(1, 2), source.requested)
        assertEquals(listOf("1", "2", "3"), probedGroups)
        assertEquals("requested=${source.requested} related=$probedRelated", listOf("1", "2", "3"), probedRelated)
        assertEquals(listOf("3"), catalog.page(1).items.map { it.id })
    }

    @Test fun aBatchWithNoProvenSeriesTriesTheNextServerBatch() {
        val source = FakeSource(listOf(
            CatalogPage(listOf(series("1", "单季剧")), true),
            CatalogPage(listOf(series("2", "有季的剧第一季"), series("3", "有季的剧第二季")), true),
        ))
        val groups = mapOf("1" to "g1", "2" to "g2", "3" to "g2")
        val page = AiSeriesCatalog(source, { groups[it].orEmpty() }, noRelated, probeWorkers = 1).page(1)

        assertEquals("requested=${source.requested}", listOf(1, 2), source.requested)
        assertEquals(listOf("2", "3"), page.items.map { it.id })
    }

    @Test fun aGroupThatTimesOutDoesNotClaimTheCatalogIsEmptyWhenRelatedAnswers() {
        val source = FakeSource(listOf(CatalogPage(listOf(series("1", "缺组剧")), true)))
        val catalog = AiSeriesCatalog(
            source,
            { throw java.io.IOException("超时") },
            { listOf(work("11", "缺组剧第二季", "第2季")) },
            probeWorkers = 1,
            probeTimeoutMs = 400L,
        )
        val started = System.currentTimeMillis()

        assertEquals(listOf("1"), catalog.page(1).items.map { it.id })
        assertEquals(2, catalog.page(1).items.first().seasons)
        assertTrue(System.currentTimeMillis() - started < 3_000)
    }

}
