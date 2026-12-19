// Adapted 2026-11-07 from tsukiyo-zero/hongguoTV 0.1.26 (GPL-3.0-only).
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import org.json.JSONObject

data class RelatedWork(
    val series: Series,
    val season: String,
    val upcoming: Boolean,
    val seasonIndex: Int = 0,
    val officialSeason: Boolean = false,
    /**
     * Official series-level id (`seriesDetail.season_info.series_group_id` from the
     * website /detail page). Empty when it has not been resolved; every rule below
     * then behaves exactly as it did before the field existed.
     */
    val group: String = "",
) {
    val label
        get() =
            listOf(season, if (upcoming) "待上线 · 预约" else "已上线")
                .filter { it.isNotBlank() }
                .joinToString(" · ")
}

/**
 * Reading plan's related-work cell, verified with public season metadata. Only short-drama types
 * are actionable; novels/audio are intentionally excluded.
 */
object RelatedWorks {
    private const val seasonDigits = "[0-9零〇一二两兩三四五六七八九十百]+"
    private const val seasonUnits = "[季部期篇卷]"
    private val seasonTag = Regex("第\\s*($seasonDigits)\\s*$seasonUnits")
    private val displaySuffix = Regex(
        "(?:第?\\s*($seasonDigits)\\s*$seasonUnits|" +
            "(?<![A-Za-z])(?:season|part|s|季)\\s*([0-9]{1,3})|(?<=\\p{IsHan})[\\p{P}\\s]*([0-9]{1,2}))[\\p{P}\\s]*$",
        RegexOption.IGNORE_CASE,
    )
    private val inlineSeason = Regex(
        "^(.+?\\p{L})[\\p{P}\\s]*(?:第?\\s*($seasonDigits)\\s*$seasonUnits|" +
            "(?:season|part|s)\\s*([0-9]{1,3})|([1-9][0-9]?))[\\p{P}\\s]*(\\p{IsHan}.{2,})$",
        RegexOption.IGNORE_CASE,
    )
    private val chineseSuffix = Regex("第?([零〇一二两兩三四五六七八九十百]+)[\\p{P}\\s]*$")

    private fun normalizeTitle(title: String) =
        java.text.Normalizer.normalize(title.trim(), java.text.Normalizer.Form.NFKC)

    private fun seasonNumber(value: String): Int? =
        SearchSuggest.parseChineseNumber(value)?.takeIf { it in 1..200 }

    private fun titleBase(value: String) = value.trimEnd { it.isWhitespace() || !it.isLetterOrDigit() }

    private fun inlineDisplaySeason(title: String): Pair<String, Int>? {
        val match = inlineSeason.matchEntire(normalizeTitle(title)) ?: return null
        val number = seasonNumber(match.groupValues.subList(2, 5).first { it.isNotEmpty() }) ?: return null
        return titleBase(match.groupValues[1]) to number
    }

    private fun RelatedWork.seasonNumber(): Int? =
        seasonFromTag(season) ?: seasonIndex.takeIf { it > 0 }

    private fun RelatedWork.matchesTitleStem(currentStem: String): Boolean =
        SearchSuggest.searchText(displayLabel()?.first ?: series.title) == currentStem

    private fun RelatedWork.validExplicitSeason(): Int? =
        seasonFromTag(season)?.takeIf { tagged ->
            (seasonIndex <= 0 || seasonIndex == tagged) &&
                (titleSeason() == null || titleSeason() == tagged)
        }

    private fun RelatedWork.titleSeason(): Int? =
        displaySeason(series.title)?.second ?: inlineDisplaySeason(series.title)?.second

    private fun RelatedWork.isSameSeries(currentStem: String): Boolean =
        matchesTitleStem(currentStem) || (officialSeason && validExplicitSeason() != null)

    /**
     * Same-series verdict, with the official `series_group_id` as the authority when
     * both sides carry it. The tag/title rules stay exactly as before whenever the
     * group is unknown on either side (website 404 for upcoming seasons, timeouts,
     * rows the resolver never probed), so nothing is ever dropped for lack of it.
     */
    private fun RelatedWork.isSameSeries(currentStem: String, currentGroup: String): Boolean =
        if (currentGroup.isNotBlank() && group.isNotBlank()) group == currentGroup
        else isSameSeries(currentStem)

    private fun chineseDisplaySeason(title: String): Pair<String, Int>? {
        val normalized = normalizeTitle(title)
        val match = chineseSuffix.find(normalized) ?: return null
        val number = seasonNumber(match.groupValues[1]) ?: return null
        val base = titleBase(normalized.substring(0, match.range.first))
        return (base to number).takeIf { base.isNotBlank() }
    }

    private fun Series.descriptionConfirmsSeason(label: Pair<String, Int>): Boolean {
        val normalized = normalizeTitle(description)
        val marker = seasonTag.find(normalized) ?: return false
        return seasonNumber(marker.groupValues[1]) == label.second &&
            SearchSuggest.searchText(normalized.substring(0, marker.range.first)) ==
                SearchSuggest.searchText(label.first)
    }

    private fun RelatedWork.displayLabel(): Pair<String, Int>? {
        displaySeason(series.title)?.let { return it }
        val chinese = chineseDisplaySeason(series.title)
        val official = seasonNumber()
        if (chinese != null && (official == chinese.second ||
                (official == null && series.descriptionConfirmsSeason(chinese)))) return chinese
        return inlineDisplaySeason(series.title)?.takeIf { it.second == official }
    }

    internal fun displaySeason(title: String): Pair<String, Int>? {
        val normalized = normalizeTitle(title)
        val match = displaySuffix.find(normalized) ?: return null
        val number = seasonNumber(match.groupValues.drop(1).first { it.isNotEmpty() }) ?: return null
        val base = titleBase(normalized.substring(0, match.range.first))
        return (base to number).takeIf { base.isNotBlank() }
    }

    internal fun currentDisplaySeason(current: Series, rows: List<RelatedWork>): Pair<String, Int>? {
        displaySeason(current.title)?.let { return it }
        val chinese = chineseDisplaySeason(current.title)
        if (chinese != null && current.descriptionConfirmsSeason(chinese)) return chinese
        return (chinese ?: inlineDisplaySeason(current.title))?.takeIf { (base, _) ->
            val key = SearchSuggest.searchText(base)
            rows.any { row ->
                val title = row.displayLabel()
                row.series.id != current.id && title != null && row.seasonNumber() == title.second &&
                    SearchSuggest.searchText(title.first) == key
            }
        }
    }

    /**
     * Row ids whose "same series?" verdict is genuinely ambiguous and therefore
     * worth one website /detail lookup:
     *  - the current series itself (never ambiguous, always the anchor);
     *  - rows an official `第N季` tag would admit although the title stem differs
     *    (renamed seasons);
     *  - rows the title stem would admit although the tag is a generic `同IP`
     *    (possible spin-offs, or a real season the platform did not tag).
     *
     * Everything else is already decided by the tag, so it never costs a request.
     */
    fun ambiguousIds(current: Series, rows: List<RelatedWork>): List<String> {
        val currentLabel = currentDisplaySeason(current, rows)
        val currentStem = SearchSuggest.searchText(currentLabel?.first ?: current.title)
        if (currentStem.isBlank()) return emptyList()
        val ids = linkedSetOf(current.id)
        rows.forEach { row ->
            if (row.series.id == current.id) return@forEach
            val byStem = row.matchesTitleStem(currentStem)
            val byTag = row.officialSeason && row.validExplicitSeason() != null
            if (byStem != byTag) ids += row.series.id
        }
        return ids.toList()
    }

    private fun RelatedWork.displayStem() =
        SearchSuggest.searchText(displayLabel()?.first ?: series.title)

    fun ordered(current: Series, rows: List<RelatedWork>): List<RelatedWork> {
        val key = SearchSuggest.searchText(currentDisplaySeason(current, rows)?.first ?: current.title)
        return rows.sortedWith(compareBy<RelatedWork> { it.displayStem() != key }
            .thenBy { it.displayStem() }
            .thenBy { it.seasonNumber() ?: displaySeason(it.series.title)?.second ?: 1 })
    }

    /**
     * Actual seasons belonging to the current series, one row per season.
     *
     * The related-work cell mixes official seasons with same-IP spin-offs and duplicate
     * uploads. An explicit official season tag (`第N季`) is authoritative even when the
     * series changed its title between seasons. Rows without that evidence fall back to
     * matching the season-stripped title stem; generic `同IP` labels never qualify through
     * their numeric season index alone. Collapse duplicates by season number, preferring
     * playable rows, official season evidence, and explicit title season numbers.
     *
     * [includeCurrent] adds the current series as its own season so the player sidebar can
     * mark "本剧" and still offer the surrounding seasons. A series with no siblings returns
     * either an empty list or only the current row.
     *
     * [currentGroup] is the current series' own `series_group_id`; the related-work cell
     * never lists the current series, so the caller has to supply it. Leave it empty and
     * the tag/title rules decide alone, exactly as before this field existed.
     */
    fun seasons(
        current: Series,
        rows: List<RelatedWork>,
        includeCurrent: Boolean = true,
        currentGroup: String = "",
    ): List<RelatedWork> {
        val currentLabel = currentDisplaySeason(current, rows)
        val currentStem = SearchSuggest.searchText(currentLabel?.first ?: current.title)
        if (currentStem.isBlank()) return emptyList()
        val currentSeason = currentLabel?.second ?: 1
        val grouped = linkedMapOf<Int, MutableList<Pair<RelatedWork, Boolean>>>()
        if (includeCurrent) {
            val own = RelatedWork(current, "第${currentSeason}季", false, currentSeason, group = currentGroup)
            grouped.getOrPut(currentSeason) { mutableListOf() } += own to true
        }
        rows.forEach { row ->
            if (row.series.id == current.id) return@forEach
            val explicit = row.validExplicitSeason()
            if (!row.isSameSeries(currentStem, currentGroup)) return@forEach
            val season = explicit ?: row.displayLabel()?.second ?: row.seasonIndex.takeIf { it > 0 } ?: 1
            grouped.getOrPut(season) { mutableListOf() } += row to false
        }
        return grouped.entries
            .sortedBy { it.key }
            .map { (season, candidates) ->
                val picked = candidates
                    .sortedWith(
                        compareBy<Pair<RelatedWork, Boolean>> { (row, own) ->
                            when {
                                own -> 0
                                row.upcoming -> 2
                                else -> 1
                            }
                        }
                            .thenBy { (row, _) -> if (seasonFromTag(row.season) == season) 0 else 1 }
                            .thenBy { (row, _) -> if (row.officialSeason) 0 else 1 }
                            .thenBy { (row, _) -> displaySeason(row.series.title)?.let { 0 } ?: 1 }
                            .thenBy { (row, _) -> row.series.title.length }
                            .thenBy { (row, _) -> row.series.id }
                    )
                    .first().first
                picked.copy(season = "第${season}季", seasonIndex = season)
            }
    }

    /** Conservative: identical title stem or explicit official tag, consecutive, unique playable. */
    fun nextSeason(current: Series, rows: List<RelatedWork>, currentGroup: String = ""): RelatedWork? {
        val currentLabel = currentDisplaySeason(current, rows)
        val number = currentLabel?.second ?: 1
        val currentStem = SearchSuggest.searchText(currentLabel?.first ?: current.title)
        if (currentStem.isBlank()) return null
        val candidates = rows.filter { row ->
            val explicit = row.validExplicitSeason()
            val rawOfficial = seasonFromTag(row.season) ?: row.seasonIndex.takeIf { it > 0 }
            val index = rawOfficial ?: row.titleSeason()
            val indexConsistent = row.seasonIndex <= 0 || index == row.seasonIndex
            val sameSeries = row.isSameSeries(currentStem, currentGroup)
            indexConsistent && !row.upcoming && row.series.id != current.id &&
                index == number + 1 && sameSeries
        }
        return candidates.filter { it.officialSeason }.ifEmpty { candidates }.singleOrNull()
    }

    fun parse(raw: String, currentId: String): List<RelatedWork> = parse(JSONObject(raw), currentId)

    fun parse(root: JSONObject, currentId: String): List<RelatedWork> {
        if (root.optInt("code", -1) != 0) throw IOException("相关作品接口暂不可用")
        val cells = root.optJSONArray("data") ?: throw IOException("相关作品数据格式已变化")
        return cells
            .objects()
            .filter { it.optInt("show_type") == 547 || it.str("cell_name") == "相关作品" }
            .flatMap { cell -> cell.optJSONArray("video_data")?.objects().orEmpty() }
            .mapNotNull { row ->
                val id = row.str("series_id")
                val title = row.str("title")
                val type = row.optInt("content_type")
                if (
                    id == currentId ||
                        !id.matches(Regex("[0-9]{1,30}")) ||
                        title.isBlank() ||
                        type !in listOf(1004, 1007)
                )
                    return@mapNotNull null
                val upcoming = type == 1007
                if (!upcoming && (row.optBoolean("disable_play") || row.optInt("episode_cnt") <= 0))
                    return@mapNotNull null
                val tagText = row.optJSONObject("tag_info")?.str("text").orEmpty()
                val season =
                    tagText.ifBlank {
                        row.optInt("season_index").takeIf { it > 0 }?.let { "第${it}季" }.orEmpty()
                    }
                RelatedWork(
                    Series(
                        id,
                        title,
                        coverUrl(row.str("cover")),
                        row.str("video_desc"),
                        if (upcoming) "待上线" else "全 ${row.optInt("episode_cnt")} 集",
                    ),
                    season,
                    upcoming,
                    row.optInt("season_index").coerceAtLeast(0),
                    seasonFromTag(tagText) != null,
                )
            }
            .distinctBy { it.series.id }
            .sortedWith(compareBy<RelatedWork> { it.seasonIndex.takeIf { n -> n > 0 } ?: Int.MAX_VALUE })
    }

    private fun seasonFromTag(value: String): Int? =
        seasonTag.find(normalizeTitle(value))?.groupValues?.get(1)?.let(::seasonNumber)

}
