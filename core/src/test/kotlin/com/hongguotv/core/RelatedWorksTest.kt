// Adapted 2026-11-07 from tsukiyo-zero/hongguoTV 0.1.26 (GPL-3.0-only).
// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.util.zip.GZIPInputStream
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RelatedWorksTest {
    @Test fun bareChineseSeasonNeedsDescriptionOrOfficialSiblingEvidence() {
        val base = "大乾毒士，千古第三阳谋！"
        val current = Series("12", "${base}十二", description = "${base}第十二季，高阳辞官归隐")
        val first = RelatedWork(Series("1", base), "第1季", false, 1)
        val eleventh = RelatedWork(Series("11", "${base}第十一季"), "第11季", false, 11)
        val twelfth = RelatedWork(current, "第12季", false, 12)
        val unrelated = RelatedWork(Series("99", "千古第三阳谋之权定天下"), "同IP", false)
        assertEquals("大乾毒士,千古第三阳谋" to 12, RelatedWorks.currentDisplaySeason(current, emptyList()))
        assertEquals(listOf(1, 11, 12), RelatedWorks.seasons(current.copy(description = ""), listOf(first, eleventh, unrelated)).map { it.seasonIndex })
        assertEquals(twelfth, RelatedWorks.nextSeason(eleventh.series, listOf(twelfth, unrelated)))
        assertNull(RelatedWorks.currentDisplaySeason(Series("33", "长安十二", description = "期待第十二季"), emptyList()))
        assertNull(RelatedWorks.currentDisplaySeason(current.copy(description = "${base}第十一季"), listOf(unrelated)))
    }

    @Test
    fun playerIncludesOfficialSeasonsWithSubtitleAfterSeasonNumber() {
        val current = Series("80", "车粉人狠8")
        val earlier = (1..7).map { number ->
            RelatedWork(Series("${number}0", "车粉人狠${number}公路求生榜一说她要走到公路尽头"), "第${number}季", false, number)
        }
        val future = RelatedWork(Series("90", "车粉人狠9"), "第9季", true, 9)
        val sameIp = RelatedWork(Series("91", "去公路尽头第二季"), "同IP", false)
        val inconsistent = RelatedWork(Series("92", "车粉人狠5其他作品"), "第10季", false, 10)
        val seasonList = RelatedWorks.seasons(current, earlier + listOf(future, sameIp, inconsistent))
        assertEquals((1..9).toList(), seasonList.map { it.seasonIndex })
        assertEquals(8, seasonList.count { !it.upcoming })
        assertEquals("90", seasonList.single { it.upcoming }.series.id)
        val third = earlier[2].series
        val fromThird = RelatedWorks.seasons(third, earlier + future + RelatedWork(current, "第8季", false, 8))
        assertEquals(seasonList.map { it.series.id }, fromThird.map { it.series.id })
        assertEquals(listOf(current.id), RelatedWorks.seasons(current, listOf(inconsistent)).map { it.series.id })
        assertEquals(earlier[3], RelatedWorks.nextSeason(third, earlier + future))
        assertNull(RelatedWorks.nextSeason(current, earlier + future))
        assertNull(RelatedWorks.nextSeason(third, earlier.filterNot { it.seasonIndex == 4 }))
    }

    @Test fun seasonFormatsAndOfficialMetadataPreserveBoundaries() {
        for (title in listOf("归途（第２季）", "归途第二部", "归途二期", "归途2篇", "归途第兩卷",
            "归途 S02", "归途 season 2", "归途 Part 2", "归途 季 2", "归途·２")) {
            assertEquals(title, "归途" to 2, RelatedWorks.displaySeason(title))
        }
        for (title in listOf("归途2024", "归途2D版", "归途第二集", "News8")) {
            assertNull(title, RelatedWorks.displaySeason(title))
        }
        val current = Series("2", "归途第二部：再启程")
        val first = RelatedWork(Series("1", "归途第一部：初见时"), "第１部", false, 1)
        val third = RelatedWork(Series("3", "归途 S03：新旅程"), "第3季", false, 3)
        val spinoff = RelatedWork(Series("4", "归途外传第三季"), "同IP", false)
        assertEquals(listOf("1", "2", "3"), RelatedWorks.seasons(current, listOf(first, third, spinoff)).map { it.series.id })
        assertEquals(third, RelatedWorks.nextSeason(current, listOf(first, third, spinoff)))
    }

    @Test
    fun playerGroupsMixedSeasonNamesAndKeepsYearsAndSpinOffsSeparate() {
        val current = Series("80", "车粉人狠８")
        val rows = listOf(
            RelatedWork(Series("10", "车粉人狠"), "", false),
            RelatedWork(Series("50", "车粉人狠 Season 5"), "", false),
            RelatedWork(Series("60", "车粉人狠：S06"), "", false),
            RelatedWork(Series("70", "车粉人狠 7季"), "", false),
            RelatedWork(Series("81", "车粉人狠第八季"), "第8季", false),
            RelatedWork(Series("90", "车粉人狠·9"), "", false),
            RelatedWork(Series("100", "车粉人狠2024"), "同IP", false),
            RelatedWork(Series("101", "车粉人狠外传第二季"), "同IP", false),
        )
        val seasons = RelatedWorks.seasons(current, rows)
        assertEquals(listOf(1, 5, 6, 7, 8, 9), seasons.map { it.seasonIndex })
        assertEquals(listOf("10", "50", "60", "70", "80", "90"), seasons.map { it.series.id })
        assertNull(RelatedWorks.displaySeason("车粉人狠2024"))
        assertNull(RelatedWorks.displaySeason("News8"))
    }

    private val data =
        """{"code":0,"data":[{"show_type":547,"cell_name":"相关作品","video_data":[
      {"series_id":"111","title":"当前季","content_type":1004,"episode_cnt":80},
      {"series_id":"222","title":"下一季","content_type":1004,"episode_cnt":60,"season_index":2},
      {"series_id":"333","title":"第三季","content_type":1007,"episode_cnt":0,"season_index":3,"disable_play":false},
      {"series_id":"444","title":"原著小说","content_type":1},
      {"series_id":"555","title":"不可播放","content_type":1004,"episode_cnt":20,"disable_play":true},
      {"series_id":"222","title":"重复季","content_type":1004,"episode_cnt":60}
    ]}]}"""

    private fun http(answer: (Request) -> String) =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(answer(chain.request()).toResponseBody())
                    .build()
            }
            .build()

    @Test
    fun seasonSuffixMayOmitOrdinalMarkerWithoutSplittingSeriesOrSkippingSeasons() {
        val stem = "谁说没灵根不能修仙的？之无灵证道"
        val current = Series("39", stem + "第39季")
        val next = RelatedWork(Series("40", stem + "40季"), "第40季", false, 40)
        val fortyOne = RelatedWork(Series("41", stem + "41季"), "第41季", false, 41)
        val fortyTwo = RelatedWork(Series("42", stem + "第42季"), "第42季", false, 42)
        assertEquals(next, RelatedWorks.nextSeason(current, listOf(fortyTwo, next, fortyOne)))
        assertEquals(fortyOne, RelatedWorks.nextSeason(next.series, listOf(fortyTwo, fortyOne)))
        assertEquals(listOf("40", "41", "42"), RelatedWorks.ordered(current, listOf(fortyTwo, fortyOne, next)).map { it.series.id })
        assertNull(RelatedWorks.nextSeason(current, listOf(fortyOne)))
        assertNull(RelatedWorks.nextSeason(current, listOf(next, next.copy(series = Series("400", stem + "第四十季")))))
        assertNull(RelatedWorks.nextSeason(current, listOf(next.copy(series = Series("400", "其他剧40季")))))
        assertEquals(next.copy(series = Series("400", stem + "第四十季")),
            RelatedWorks.nextSeason(current, listOf(next.copy(series = Series("400", stem + "第四十季")))))
    }

    @Test
    fun currentSeriesStaysTogetherBeforeOtherIpSeriesRegardlessOfSeasonNumber() {
        val current = Series("1", "谁说没灵根不能修仙的？之无灵证道")
        val own3 = RelatedWork(Series("3", "谁说没灵根不能修仙的？之无灵证道第3季"), "第3季", false, 3)
        val own2 = RelatedWork(Series("2", "谁说没灵根不能修仙的？之无灵证道第二季"), "第2季", false, 2)
        val other = RelatedWork(Series("8", "砍仙"), "同IP", false, 1)
        val other2 = RelatedWork(Series("9", "砍仙第二季"), "同IP", false, 2)
        assertEquals(listOf("2", "3", "8", "9"), RelatedWorks.ordered(current, listOf(other, own3, other2, own2)).map { it.series.id })
    }

    @Test
    fun keepsMoreThanThirtySeasonsAndSortsNumericSeasonOrder() {
        val rows = (40 downTo 1).joinToString(",") {
            """{"series_id":"${1000 + it}","title":"长剧第${it}季","content_type":1004,"episode_cnt":10,"season_index":$it}"""
        }
        val parsed = RelatedWorks.parse("""{"code":0,"data":[{"show_type":547,"video_data":[$rows]}]}""", "999")
        assertEquals(40, parsed.size)
        assertEquals((1..40).toList(), parsed.map { it.seasonIndex })
    }

    @Test
    fun nextSeasonRequiresUniqueConsecutivePlayableTitleMatch() {
        val current = Series("1", "长剧第三十四季")
        val next = RelatedWork(Series("2", "长剧第35季"), "第35季", false, 35)
        val unrelated = next.copy(series = Series("3", "其他剧第35季"))
        assertEquals(next, RelatedWorks.nextSeason(current, listOf(unrelated, next)))
        assertNull(RelatedWorks.nextSeason(current, listOf(next.copy(upcoming = true))))
        assertNull(RelatedWorks.nextSeason(current, listOf(next.copy(seasonIndex = 36))))
        assertNull(RelatedWorks.nextSeason(current, listOf(next, next.copy(series = Series("4", "长剧第三十五季")))))
        assertNull(RelatedWorks.nextSeason(current, listOf(unrelated)))
        assertEquals(RelatedWork(Series("5", "短剧第二季"), "", false, 2),
            RelatedWorks.nextSeason(Series("6", "短剧"), listOf(RelatedWork(Series("5", "短剧第二季"), "", false, 2))))
    }

    @Test
    fun parsesOfficialSeasonTypesAndExcludesCurrentNovelBlockedAndDuplicates() {
        val rows = RelatedWorks.parse(data, "111")
        assertEquals(listOf("222", "333"), rows.map { it.series.id })
        assertEquals("第2季", rows[0].season)
        assertFalse(rows[0].upcoming)
        assertEquals("第3季", rows[1].season)
        assertTrue(rows[1].upcoming)
    }

    @Test
    fun officialSeasonTagsGroupRenamedSeasonsAndExcludeSameIpSpinOffs() {
        val payload =
            """{"code":0,"data":[{"show_type":547,"cell_name":"相关作品","video_data":[
              {"series_id":"801","title":"穿成反派黄毛，冰川校花赖上我","content_type":1004,"episode_cnt":260,"season_index":1,"tag_info":{"text":"第1季"}},
              {"series_id":"802","title":"穿成反派黄毛，冰川校花赖上我第二季","content_type":1004,"episode_cnt":243,"season_index":2,"tag_info":{"text":"第2季"}},
              {"series_id":"803","title":"穿成反派黄毛，冰川校花赖上我第三季","content_type":1004,"episode_cnt":227,"season_index":3,"tag_info":{"text":"第3季"}},
              {"series_id":"804","title":"化身黄毛，冰川校花赖上我第四季","content_type":1004,"episode_cnt":224,"season_index":4,"tag_info":{"text":"第4季"}},
              {"series_id":"805","title":"化身黄毛，冰川校花赖上我第五季","content_type":1007,"episode_cnt":0,"season_index":5,"tag_info":{"text":"第5季"}},
              {"series_id":"901","title":"逆转黄毛，校花跨城表白我第一季","content_type":1004,"episode_cnt":191,"season_index":1,"tag_info":{"text":"同IP"}},
              {"series_id":"902","title":"晨晚之间","content_type":1004,"episode_cnt":119,"season_index":1,"tag_info":{"text":"同IP"}}
            ]}]}"""
        val parsed = RelatedWorks.parse(payload, "999")
        val current = Series("804", "化身黄毛，冰川校花赖上我第四季")
        val seasons = RelatedWorks.seasons(current, parsed)
        assertEquals(listOf(1, 2, 3, 4, 5), seasons.map { it.seasonIndex })
        assertEquals(listOf("801", "802", "803", "804", "805"), seasons.map { it.series.id })
        assertEquals("第4季", seasons.single { it.series.id == "804" }.season)
        assertTrue(seasons.last().upcoming)
        assertFalse(seasons.any { it.series.id == "901" || it.series.id == "902" })
        assertTrue(parsed.single { it.series.id == "901" }.season == "同IP")
        assertFalse(parsed.single { it.series.id == "901" }.officialSeason)
    }

    @Test
    fun renamedSeriesCanFindNextSeasonAndSeasonOneIncludesCurrent() {
        val payload =
            """{"code":0,"data":[{"show_type":547,"cell_name":"相关作品","video_data":[
              {"series_id":"801","title":"穿成反派黄毛，冰川校花赖上我","content_type":1004,"episode_cnt":260,"season_index":1,"tag_info":{"text":"第1季"}},
              {"series_id":"802","title":"穿成反派黄毛，冰川校花赖上我第二季","content_type":1004,"episode_cnt":243,"season_index":2,"tag_info":{"text":"第2季"}},
              {"series_id":"803","title":"穿成反派黄毛，冰川校花赖上我第三季","content_type":1004,"episode_cnt":227,"season_index":3,"tag_info":{"text":"第3季"}},
              {"series_id":"804","title":"化身黄毛，冰川校花赖上我第四季","content_type":1004,"episode_cnt":224,"season_index":4,"tag_info":{"text":"第4季"}},
              {"series_id":"805","title":"化身黄毛，冰川校花赖上我第五季","content_type":1007,"episode_cnt":0,"season_index":5,"tag_info":{"text":"第5季"}},
              {"series_id":"901","title":"逆转黄毛，校花跨城表白我第一季","content_type":1004,"episode_cnt":191,"season_index":1,"tag_info":{"text":"同IP"}}
            ]}]}"""
        val parsed = RelatedWorks.parse(payload, "999")
        val third = Series("803", "穿成反派黄毛，冰川校花赖上我第三季")
        val fourth = Series("804", "化身黄毛，冰川校花赖上我第四季")
        val first = Series("801", "穿成反派黄毛，冰川校花赖上我")
        assertEquals("804", RelatedWorks.nextSeason(third, parsed)?.series?.id)
        assertEquals("802", RelatedWorks.nextSeason(first, parsed)?.series?.id)
        assertNull(RelatedWorks.nextSeason(fourth, parsed))
        assertEquals(listOf(1, 2, 3, 4, 5), RelatedWorks.seasons(first, parsed).map { it.seasonIndex })
        assertEquals("801", RelatedWorks.seasons(first, parsed).first().series.id)
    }

    @Test
    fun sameIpSpinoffNeverEntersSeriesThroughTitleOrSeasonIndexAlone() {
        val payload =
            """{"code":0,"data":[{"show_type":547,"cell_name":"相关作品","video_data":[
              {"series_id":"811","title":"长夜归人","content_type":1004,"episode_cnt":80,"season_index":1,"tag_info":{"text":"第1季"}},
              {"series_id":"812","title":"长夜归人第二季","content_type":1004,"episode_cnt":90,"season_index":2,"tag_info":{"text":"第2季"}},
              {"series_id":"813","title":"长夜归人外传","content_type":1004,"episode_cnt":100,"season_index":3,"tag_info":{"text":"同IP"}},
              {"series_id":"814","title":"长夜归人外传第二季","content_type":1004,"episode_cnt":40,"season_index":4,"tag_info":{"text":"同IP"}},
              {"series_id":"815","title":"长夜归人·同世界","content_type":1004,"episode_cnt":50,"season_index":0,"tag_info":{"text":"同IP"}}
            ]}]}"""
        val parsed = RelatedWorks.parse(payload, "999")
        val current = Series("812", "长夜归人第二季")
        val seasons = RelatedWorks.seasons(current, parsed)
        assertEquals(listOf("811", "812"), seasons.map { it.series.id })
        assertNull(RelatedWorks.nextSeason(current, parsed))
        assertEquals("812", RelatedWorks.nextSeason(Series("811", "长夜归人"), parsed)?.series?.id)
    }

    @Test
    fun playerSeasonsKeepOnlySameTitleSeasonsAndPreferOfficialEntries() {
        val current = Series("10", "持械入宋：第二季")
        val rows = listOf(
            RelatedWork(Series("1", "持械入宋：第一季"), "第1季", false, 1),
            RelatedWork(Series("2", "持械入宋第二季"), "同IP", false, 2),
            RelatedWork(Series("3", "持械入宋：第三季"), "第3季", false, 3),
            RelatedWork(Series("4", "持械入宋：第四季"), "同IP", false, 4),
            RelatedWork(Series("5", "持械入宋：第四季"), "第4季", true, 4),
            RelatedWork(Series("6", "持械入宋：宣和铁骑第二季"), "同IP", false, 2),
            RelatedWork(Series("7", "持械入宋：1000集山河长卷"), "同IP", false, 1),
            RelatedWork(Series("8", "持械入宋：第五季"), "同IP", false, 5),
            RelatedWork(Series("9", "持械入宋：第五季"), "第5季", false, 5),
        )
        val seasons = RelatedWorks.seasons(current, rows)
        assertEquals(listOf("1", "10", "3", "4", "9"), seasons.map { it.series.id })
        assertEquals((1..5).map { "第${it}季" }, seasons.map { it.season })
        assertEquals("持械入宋：第二季", seasons[1].series.title)
        assertFalse(seasons[3].upcoming)
    }

    @Test
    fun playerSeasonsGroupTitlesThatUseQiAsTheSeasonUnit() {
        // "悍妇边关第二期" (S621 report 2026-12-02): 期 was not a season unit, so the
        // stem kept "第二期" and no sibling shared it - the sidebar hid 选季.
        val current = Series("20", "悍妇边关第二期")
        val rows = listOf(
            RelatedWork(Series("21", "悍妇边关第一期"), "同IP", false, 1),
            RelatedWork(Series("22", "悍妇边关第三期"), "同IP", false, 3),
            RelatedWork(Series("23", "悍妇边关之番外篇"), "同IP", false, 1),
            RelatedWork(Series("24", "悍妇边关第二部"), "第2部", false, 2),
        )
        val seasons = RelatedWorks.seasons(current, rows, includeCurrent = true)
        assertEquals((1..3).map { "第${it}季" }, seasons.map { it.season })
        assertEquals(listOf("21", "20", "22"), seasons.map { it.series.id })
        assertEquals(2, SearchSuggest.parseSeason("悍妇边关第二期")?.season)
        assertEquals("悍妇边关", SearchSuggest.parseSeason("悍妇边关第二期")?.base)
    }

    @Test
    fun playerSeasonsAcceptUnmarkedSeasonOneAndIgnoreSameIpSpinoffs() {
        val current = Series("100", "全球死考：刚下刑场你让我去考试一季")
        val rows = listOf(
            RelatedWork(Series("101", "全球死考：刚下刑场你让我去考试"), "同IP", false, 0),
            RelatedWork(Series("102", "全球死考：刚下刑场你让我去考试第二季"), "同IP", false, 2),
            RelatedWork(Series("103", "全球死考：刚下刑场你让我去考试二季"), "第2季", false, 2),
            RelatedWork(Series("104", "全球死考：刚下刑场你让我去考试三季"), "第3季", false, 3),
            RelatedWork(Series("105", "全球死考：刚下刑场你让我去考试3D版"), "同IP", false, 0),
            RelatedWork(Series("106", "全球死考：刚下刑场你让我去考试无限求生"), "同IP", false, 0),
        )
        val seasons = RelatedWorks.seasons(current, rows)
        assertEquals(listOf("100", "103", "104"), seasons.map { it.series.id })
        assertEquals(listOf("第1季", "第2季", "第3季"), seasons.map { it.season })
        assertEquals(
            listOf("100"),
            RelatedWorks.seasons(Series("100", "狩妖传：天道之子"), emptyList()).map { it.series.id },
        )
    }

    @Test
    fun subscriptionOnlyWritesRequestedFutureSeriesWithNumericIdAndCompressedJson() {
        var calls = 0
        val client =
            CloudAccountClient(
                http { request ->
                    calls++
                    assertEquals("POST", request.method)
                    assertEquals(
                        "/reading/bookapi/search/uncover_subscribe/v1/",
                        request.url.encodedPath,
                    )
                    assertEquals("sessionid=test-only", request.header("Cookie"))
                    assertEquals("gzip", request.header("Content-Encoding"))
                    val buffer = okio.Buffer()
                    request.body!!.writeTo(buffer)
                    val bytes = buffer.readByteArray()
                    val json =
                        JSONObject(GZIPInputStream(bytes.inputStream()).bufferedReader().readText())
                    assertTrue(json.get("item_id") is Number)
                    assertEquals(333L, json.getLong("item_id"))
                    assertEquals(1, json.getInt("op_type"))
                    assertEquals(3, json.getInt("item_type"))
                    """{"code":0}"""
                }
            )
        client.reserve(
            AccountCredentials("sessionid=test-only"),
            RelatedWorks.parse(data, "111")[1],
        )
        assertEquals(1, calls)
        assertThrows(IllegalArgumentException::class.java) {
            client.reserve(AccountCredentials("test-only"), RelatedWorks.parse(data, "111")[0])
        }
        assertEquals(1, calls)
    }

    @Test
    fun rejectedReservationIsNeverAccepted() {
        val client = CloudAccountClient(http { """{"code":100103}""" })
        assertThrows(IOException::class.java) {
            client.reserve(AccountCredentials("test-only"), RelatedWorks.parse(data, "111")[1])
        }
    }

    // ---------- official series_group_id ----------

    @Test
    fun officialGroupOverridesTitleAndTagVerdictsWhenBothSidesKnowIt() {
        // Renamed season: no shared title stem, but the platform groups it with the
        // current series (website season_info.series_group_id, 2026-12-19 probe).
        val current = Series("804", "化身黄毛，冰川校花赖上我第四季")
        val renamed = RelatedWork(Series("803", "穿成反派黄毛，冰川校花赖上我第三季"), "第3季", false, 3, true, group = "G1")
        // Same-IP spin-off whose title stem matches, yet the platform puts it in another group.
        val spinOff = RelatedWork(Series("901", "化身黄毛，冰川校花赖上我"), "同IP", false, 0, false, group = "G2")
        val seasons = RelatedWorks.seasons(current, listOf(renamed, spinOff), currentGroup = "G1")
        assertEquals(listOf("803", "804"), seasons.map { it.series.id })
        assertEquals(listOf(3, 4), seasons.map { it.seasonIndex })
        assertEquals("G1", seasons.last().group)
    }

    @Test
    fun missingGroupKeepsTheTagAndTitleRulesUnchanged() {
        val current = Series("804", "化身黄毛，冰川校花赖上我第四季")
        val renamed = RelatedWork(Series("803", "穿成反派黄毛，冰川校花赖上我第三季"), "第3季", false, 3, true, group = "G1")
        val spinOff = RelatedWork(Series("901", "化身黄毛，冰川校花赖上我"), "同IP", false, 0, false, group = "G2")
        // An upcoming season 404s on /detail, so its group is unknown: it must still
        // be admitted by its official tag rather than dropped for lack of evidence.
        val upcoming = RelatedWork(Series("805", "化身黄毛，冰川校花赖上我第五季"), "第5季", true, 5, true)
        // No group anywhere: the legacy verdict, unchanged (the unmarked same-title row
        // is season 1).
        assertEquals(
            listOf("901", "803", "804", "805"),
            RelatedWorks.seasons(current, listOf(renamed, spinOff, upcoming)).map { it.series.id },
        )
        // Spin-off group unknown (upcoming/404 style): the tag/title rules decide that
        // row, so it is still admitted, and so is the renamed season.
        assertEquals(
            listOf("901", "803", "804", "805"),
            RelatedWorks.seasons(current, listOf(renamed, spinOff.copy(group = ""), upcoming), currentGroup = "G1")
                .map { it.series.id },
        )
        // Both sides known: the group alone decides and the spin-off is dropped, while
        // the upcoming season (no group) keeps its official-tag admission.
        assertEquals(
            listOf("803", "804", "805"),
            RelatedWorks.seasons(current, listOf(renamed, spinOff, upcoming), currentGroup = "G1")
                .map { it.series.id },
        )
    }

    @Test
    fun nextSeasonUsesTheGroupAsTheAuthorityAndFallsBackWithoutIt() {
        val third = Series("803", "穿成反派黄毛，冰川校花赖上我第三季")
        val fourth = RelatedWork(Series("804", "化身黄毛，冰川校花赖上我第四季"), "第4季", false, 4, true)
        // Tagged as the next season but grouped elsewhere: the group wins, no next season.
        assertNull(RelatedWorks.nextSeason(third, listOf(fourth.copy(group = "G2")), currentGroup = "G1"))
        // Same group, or no group at all: the legacy answer stands.
        assertEquals("804", RelatedWorks.nextSeason(third, listOf(fourth.copy(group = "G1")), currentGroup = "G1")?.series?.id)
        assertEquals("804", RelatedWorks.nextSeason(third, listOf(fourth))?.series?.id)
    }

    @Test
    fun ambiguousIdsOnlyCoverRowsWhoseTagAndTitleVerdictsDisagree() {
        val current = Series("804", "化身黄毛，冰川校花赖上我第四季")
        val rows = listOf(
            // tag admits, title stem differs -> probe
            RelatedWork(Series("803", "穿成反派黄毛，冰川校花赖上我第三季"), "第3季", false, 3, true),
            // title stem admits, generic 同IP tag -> probe
            RelatedWork(Series("901", "化身黄毛，冰川校花赖上我"), "同IP", false, 0, false),
            // tag and title agree -> no request
            RelatedWork(Series("805", "化身黄毛，冰川校花赖上我第五季"), "第5季", true, 5, true),
            // neither admits -> no request
            RelatedWork(Series("902", "逆转黄毛，校花跨城表白我第一季"), "同IP", false, 1, false),
        )
        assertEquals(listOf("804", "803", "901"), RelatedWorks.ambiguousIds(current, rows))
        assertEquals(listOf("1"), RelatedWorks.ambiguousIds(Series("1", "狩妖传：天道之子"), emptyList()))
    }
}
