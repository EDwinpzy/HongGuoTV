// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.io.InterruptedIOException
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
) : AiSeriesSource {
    private var feed: RecommendationFeed? = null

    @Synchronized
    override fun reset() {
        feed = null
    }

    @Synchronized
    override fun page(page: Int): CatalogPage =
        (feed ?: RecommendationFeed(
            http,
            account(),
            pageTarget = pageTarget,
            maxRounds = maxRounds,
            playbackSession = PlaybackDeviceSession.shared,
        ).also { feed = it }).page(page)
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
 * when its 相关作品 cell lists at least one officially tagged `第N季` sibling, so a
 * single-season AI drama and a same-IP spin-off never pass. That cell costs one
 * unsigned read per candidate, so a page probes its candidates in parallel.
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
    private val related: (String) -> List<RelatedWork>,
    private val probeWorkers: Int = PROBE_WORKERS,
    private val probeTimeoutMs: Long = PROBE_TIMEOUT_MS,
) {
    private val served = linkedSetOf<String>()

    /** Start a new server batch; rows already offered stay out of the next page. */
    @Synchronized
    fun reset() {
        served.clear()
        source.reset()
    }

    /**
     * One page of landscape AI series, in feed order.
     *
     * A first page that proves nothing throws, so the caller can show an honest
     * state instead of an empty grid; a later page that proves nothing returns an
     * empty page, which is what stops the grid from paging forever.
     */
    @Synchronized
    fun page(page: Int): CatalogPage {
        require(page in 1..MAX_PAGE)
        if (page == 1) reset()
        val candidates = try {
            source.page(page).items.filterNot { it.id in served || it.title.isBlank() }
        } catch (problem: IOException) {
            // A broken batch must not leave a half-used server session behind: the
            // next attempt has to be able to start from page 1 again.
            source.reset()
            if (page > 1) return CatalogPage(emptyList(), false)
            throw problem
        }
        if (candidates.isEmpty()) {
            if (page > 1) return CatalogPage(emptyList(), false)
            throw NoNewRecommendationsException(served.size)
        }
        val verdict = probe(candidates)
        val proven = verdict.proven
        proven.forEach { served += it.id }
        if (proven.isEmpty()) {
            // Every candidate answered and none is a series: the catalog really has
            // nothing for this page. A page where the probes could not answer at all
            // is a different story and must not pretend the catalog ran dry.
            if (verdict.answered == 0) throw AiSeriesProbeUnavailableException(candidates.size)
            if (page > 1) return CatalogPage(emptyList(), false)
            throw NoNewRecommendationsException(served.size)
        }
        return CatalogPage(proven, true)
    }

    /**
     * Keep the rows the platform itself tags as a season of a series.
     *
     * Every candidate is probed once, in parallel. A row whose probe failed is
     * dropped rather than shown unverified, and [Verdict.answered] keeps the two
     * reasons apart: an answered "no season" is a fact, a failed probe is not.
     */
    private fun probe(candidates: List<Series>): Verdict {
        if (candidates.isEmpty()) return Verdict(emptyList(), 0)
        val pool = Executors.newFixedThreadPool(minOf(probeWorkers, candidates.size).coerceAtLeast(1))
        try {
            // Each future carries its own verdict, so a probe that finishes after its
            // timeout can never be counted as answered by the page that dropped it.
            val outcomes = candidates.map { series ->
                pool.submit<ProbeOutcome> {
                    if (Thread.currentThread().isInterrupted) return@submit ProbeOutcome(null, false)
                    val rows = try {
                        related(series.id)
                    } catch (problem: Exception) {
                        return@submit ProbeOutcome(null, false)
                    }
                    // The cell never lists the current series, so an officially
                    // tagged sibling means "this row is one season of a series".
                    val siblings = rows.count { it.officialSeason && it.series.id != series.id }
                    ProbeOutcome(if (siblings > 0) withSeasonBadge(series, siblings + 1) else null, true)
                }
            }.map { future ->
                try {
                    future.get(probeTimeoutMs, TimeUnit.MILLISECONDS)
                } catch (problem: Exception) {
                    future.cancel(true)
                    null
                }
            }
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("请求已取消")
            return Verdict(
                outcomes.mapNotNull { it?.proven },
                outcomes.count { it?.answered == true },
            )
        } finally {
            pool.shutdownNow()
        }
    }

    private data class ProbeOutcome(val proven: Series?, val answered: Boolean)
    private data class Verdict(val proven: List<Series>, val answered: Int)

    /**
     * Season count first: it is the reason the row is on this page, and the card
     * badge has room for one line only. The count also rides [Series.seasons], which
     * survives the queue and the detail fetch, so the feed's info panel can show it.
     */
    private fun withSeasonBadge(series: Series, seasons: Int): Series = series.copy(
        contentType = ContentType.AI,
        seasons = seasons,
        badge = listOf("共 $seasons 季", series.badge).filter { it.isNotBlank() }.joinToString(" · "),
    )

    companion object {
        /**
         * Rows asked from the feed per page. The series verdict keeps most landscape
         * AI rows (2026-12-21 live probe: 25 of 32), so 12 candidates fill a 7-column
         * grid row and a half.
         */
        const val CANDIDATES = 12
        /** Server rounds one page may spend collecting [CANDIDATES] rows (~2s each). */
        const val MAX_ROUNDS = 6
        /** Parallel related-cell probes; measured 0.6-1.7s each, so 4 keeps a page near 3s. */
        const val PROBE_WORKERS = 4
        /** Budget for one probe; a stalled host must not hold the page forever. */
        const val PROBE_TIMEOUT_MS = 20_000L
        const val MAX_PAGE = 100
    }
}
