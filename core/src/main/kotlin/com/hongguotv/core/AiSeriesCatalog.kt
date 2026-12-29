// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * The page could not get a single answer about its candidates.
 *
 * This is deliberately NOT [NoNewRecommendationsException]: the catalog did not run
 * dry, the season probes simply failed (rate limit, timeout, a blocked identity). The
 * caller must show a retryable failure instead of telling the user there is nothing
 * to recommend.
 */
class AiSeriesProbeUnavailableException(val candidates: Int) :
    IOException("暂时无法确认剧集季数，请稍后重试")

/**
 * Candidate rows for the AI series page. The official recommendation feed is the
 * only source that carries orientation at all, so it is the only implementation.
 */
interface AiSeriesSource {
    /** Start a new server batch. */
    fun reset()

    /** Next page of landscape AI candidates; pages must be requested in order. */
    fun page(page: Int): CatalogPage
}

/** [AiSeriesSource] over the official recommendation feed (AI + landscape rows only). */
class RecommendationAiSeriesSource(
    private val http: OkHttpClient,
    /** Read per batch, so signing in later is picked up by the next refresh. */
    private val account: () -> AccountCredentials,
    private val pageTarget: Int = AiSeriesCatalog.CANDIDATES,
    private val maxRounds: Int = AiSeriesCatalog.MAX_ROUNDS,
    private val firstPageTarget: Int = AiSeriesCatalog.FIRST_PAGE_CANDIDATES,
    private val firstPageMaxRounds: Int = AiSeriesCatalog.FIRST_PAGE_MAX_ROUNDS,
) : AiSeriesSource {
    private var feed: RecommendationFeed? = null

    @Synchronized
    override fun reset() {
        feed = null
    }

    @Synchronized
    override fun page(page: Int): CatalogPage {
        val current = feed ?: RecommendationFeed(
            http,
            account(),
            pageTarget = pageTarget,
            maxRounds = maxRounds,
            playbackSession = PlaybackDeviceSession.shared,
        ).also { feed = it }
        return if (page <= 2) {
            current.page(page, minOf(firstPageTarget, pageTarget), minOf(firstPageMaxRounds, maxRounds))
        } else {
            current.page(page)
        }
    }
}

/**
 * Landscape AI series recommendations.
 *
 * Candidates come from the official recommendation feed, whose own filter already
 * answers "AI drama" (`ai_usage_type == 1`) and "landscape" (`vertical == false`).
 * No other source can answer either question: the website AI catalog serves 800
 * rows with no orientation field at all, and its covers are all 640x914 portrait
 * posters, so a cover ratio would be a guess.
 *
 * "Series" is the platform's own verdict, not a title guess: a row qualifies only
 * when its 相关作品 cell lists at least one officially tagged `第N季` sibling, or
 * when two rows share the same official `seriesDetail.season_info.series_group_id`
 * on the website /detail page. A single-season AI drama and a same-IP spin-off
 * never pass. Probes run in a bounded pool (4 workers, 10s batch budget) instead
 * of flooding the App API with 12 simultaneous requests, which starved every probe
 * on S621. Shared groups are decided without a related call; rows with a unique
 * or unavailable group still answer through the related cell.
 *
 * A page only returns rows it could prove. A candidate whose probe failed is left
 * out instead of being shown unverified, because an unverified row would break the
 * page's only promise.
 *
 * "Not proven" and "proven false" are different answers, and the page must not
 * confuse them. A probe that failed says nothing about the row, so a page whose
 * candidates all failed to answer is an honest failure ([AiSeriesProbeUnavailableException])
 * and never a "nothing to recommend" empty state — that is what turned a rate-limited
 * minute into a page that claimed the catalog was empty.
 */
class AiSeriesCatalog(
    private val source: AiSeriesSource,
    private val seriesGroup: (String) -> String,
    private val related: (String) -> List<RelatedWork>,
    private val probeWorkers: Int = PROBE_WORKERS,
    private val probeTimeoutMs: Long = PROBE_TIMEOUT_MS,
) {
    private val served = linkedSetOf<String>()
    private val singleSeason = linkedSetOf<String>()
    private val verifiedSeries = linkedMapOf<String, Int>()
    private val groups = linkedMapOf<String, String>()
    private var sourcePage = 0

    /** Start a new server batch; rows already offered stay out of the next page. */
    @Synchronized
    fun reset() {
        served.clear()
        singleSeason.clear()
        verifiedSeries.clear()
        groups.clear()
        sourcePage = 0
        source.reset()
    }

    @Synchronized
    fun page(page: Int): CatalogPage {
        require(page in 1..MAX_PAGE)
        if (page == 1) reset()
        var candidates = try {
            source.page(sourcePage + 1).items.filterNot {
                it.id in served || it.id in singleSeason || it.id in verifiedSeries || it.title.isBlank()
            }
        } catch (problem: IOException) {
            // Drop a half-used server session so a retry can start from page 1 again.
            sourcePage = 0
            source.reset()
            if (page > 1) return CatalogPage(emptyList(), false)
            throw problem
        }
        sourcePage++
        val proven = mutableListOf<Series>()
        var batch = 0
        while (candidates.isNotEmpty()) {
            val verdict = probe(candidates)
            verdict.proven.forEach { row ->
                served += row.id
                proven += row
            }
            verdict.singleSeason.forEach { singleSeason += it }
            if (verdict.answered == 0) throw AiSeriesProbeUnavailableException(candidates.size)
            if (proven.isNotEmpty() || page > 1 || batch >= MAX_SERVER_BATCHES) break
            val next = try {
                source.page(sourcePage + 1).items.filterNot {
                    it.id in served || it.id in singleSeason || it.id in verifiedSeries || it.title.isBlank()
                }
            } catch (_: IOException) {
                emptyList()
            }
            if (next.isEmpty() || next == candidates) break
            sourcePage++
            batch++
            candidates = next
        }
        if (proven.isEmpty()) {
            if (page > 1) return CatalogPage(emptyList(), false)
            throw NoNewRecommendationsException(served.size)
        }
        return CatalogPage(proven, true)
    }

    /**
     * Official same-series verdict for one batch. Shared `series_group_id` values
     * prove seasons without a related call; candidates with a unique or missing
     * group must prove an officially tagged `第N季` sibling in their related cell.
     * A candidate whose group and related cell both fail is unanswered, never "empty".
     */
    private fun probe(candidates: List<Series>): Verdict {
        if (candidates.isEmpty()) return Verdict(emptyList(), emptyList(), 0)
        val pool = Executors.newFixedThreadPool(minOf(probeWorkers, candidates.size).coerceAtLeast(1))
        try {
            val start = System.nanoTime()
            val deadline = start + TimeUnit.MILLISECONDS.toNanos(probeTimeoutMs)
            fun <T> submit(task: () -> T): Future<T> = pool.submit(Callable {
                try {
                    task()
                } catch (problem: Exception) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedException()
                    throw problem
                }
            })
            fun <T> await(future: Future<T>, cutoff: Long = deadline): T? {
                try {
                    return future.get((cutoff - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
                } catch (problem: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw java.io.InterruptedIOException("请求已取消")
                } catch (problem: Exception) {
                    future.cancel(true)
                    return null
                }
            }
            val groupFutures = candidates.map { series ->
                val cached = synchronized(groups) { groups[series.id] }
                if (cached != null) null else submit { seriesGroup(series.id).ifBlank { "" } }
            }
            val groupNames = groupFutures.map { future ->
                if (future == null) "" else await(future, start + (deadline - start) / 2).orEmpty()
            }
            val cachedGroups = synchronized(groups) { groups.toMap() }
            val resolvedGroups = candidates.mapIndexed { index, series ->
                val name = groupNames[index]
                if (name.isNotBlank()) synchronized(groups) { groups[series.id] = name }
                name.ifBlank { cachedGroups[series.id].orEmpty() }
            }
            val groupCounts = resolvedGroups.filter { it.isNotBlank() }.groupingBy { it }.eachCount()
            val proven = mutableListOf<Series>()
            val singleSeasonIds = mutableListOf<String>()
            val relatedCandidates = mutableListOf<Series>()
            var answered = 0
            candidates.forEachIndexed { index, series ->
                val cached = synchronized(verifiedSeries) { verifiedSeries[series.id] }
                if (cached != null) {
                    answered++
                    proven += withSeasonBadge(series, cached)
                    return@forEachIndexed
                }
                val group = resolvedGroups[index]
                val seasons = groupCounts[group] ?: 0
                if (group.isNotBlank() && seasons > 1) {
                    answered++
                    synchronized(verifiedSeries) { verifiedSeries[series.id] = seasons }
                    proven += withSeasonBadge(series, seasons)
                } else {
                    relatedCandidates += series
                }
            }
            val relatedOutcomes = relatedCandidates.map { series -> submit {
                val rows = related(series.id)
                val siblings = rows.count { it.officialSeason && it.series.id != series.id }
                if (siblings > 0) siblings + 1 else 0
            } }.map { future -> await(future) }
            relatedCandidates.forEachIndexed { index, series ->
                when (val seasons = relatedOutcomes[index]) {
                    null -> Unit
                    0 -> {
                        answered++
                        singleSeasonIds += series.id
                    }
                    else -> {
                        answered++
                        synchronized(verifiedSeries) { verifiedSeries[series.id] = seasons }
                        proven += withSeasonBadge(series, seasons)
                    }
                }
            }
            singleSeasonIds.forEach { singleSeason += it }
            val byId = proven.associateBy { it.id }
            return Verdict(candidates.mapNotNull { byId[it.id] }, emptyList(), answered)
        } finally {
            pool.shutdownNow()
        }
    }

    private data class Verdict(val proven: List<Series>, val singleSeason: List<String>, val answered: Int)

    private fun withSeasonBadge(series: Series, seasons: Int): Series = series.copy(
        contentType = ContentType.AI,
        seasons = seasons,
        badge = listOf("共 $seasons 季", series.badge).filter { it.isNotBlank() }.joinToString(" · "),
    )

    companion object {
        /**
         * Rows asked from the feed per batch. A batch of 12 gives the shared-group
         * verdict enough siblings while keeping the first page responsive on S621.
         */
        const val CANDIDATES = 12
        /** Small first batch so cold/refresh entry proves and plays after 1-2 rounds. */
        const val FIRST_PAGE_CANDIDATES = 2
        /** Max server rounds for the fast first page before falling through to batch 2. */
        const val FIRST_PAGE_MAX_ROUNDS = 2
        /** Server rounds one batch may spend collecting [CANDIDATES] rows (~2s each). */
        const val MAX_ROUNDS = 6
        /** Parallel website detail reads; measured 0.5-0.8s each. */
        const val PROBE_WORKERS = 4
        /** Budget for all group and related probes in one batch. */
        const val PROBE_TIMEOUT_MS = 10_000L
        /** Extra server batches to inspect when the first batch proves no series. */
        const val MAX_SERVER_BATCHES = 2
        const val MAX_PAGE = 100
    }
}
