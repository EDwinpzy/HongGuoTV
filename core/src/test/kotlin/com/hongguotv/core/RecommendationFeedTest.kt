// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendationFeedTest {
    @Test fun publicRecommendationsExcludeRepeatedIdsAndFamiliesAcrossChannelsAndPages() {
        val first=Series("100","星落人间",tags="武侠",landscape=false,contentType=ContentType.SHORT)
        val second=Series("200","星落人间第2季",tags="都市",contentType=ContentType.COMIC)
        val otherSource=first.copy(contentType=ContentType.AI)
        val items=listOf(first,second,first,otherSource)
        val queue=RecommendationQueue()
        assertEquals(listOf(first),queue.offer(items))
        assertTrue(queue.offer(items).isEmpty())
        val next=Series("300","别的剧",contentType=ContentType.AI)
        assertEquals(listOf(next),queue.offer(listOf(first,next,second)))
        // A restored queue keeps the row out of the same visit, not out of the catalog:
        // a later visit only sinks it behind the rows the user has not seen yet.
        val restored=RecommendationQueue(queue.recordShown(first))
        assertEquals(listOf(next,second),restored.offer(listOf(second,next,first)))
    }

    @Test fun watchHistoryDemotesRowsInsteadOfDroppingThem() {
        val history=RecommendationSeen(setOf("100"),setOf("星落人间"))
        val queue=RecommendationQueue()
        val candidates=listOf(Series("100","换了名字"),Series("200","星落人间第六季"),Series("300","另一部"))
        // Watched rows stay playable but sink behind the unseen row of the same batch.
        assertEquals(listOf(candidates[2],candidates[0],candidates[1]),queue.offer(candidates,history))
        assertEquals(1,queue.lastNovelCount)
        assertEquals(listOf(candidates[2],candidates[0],candidates[1]),RecommendationQueue().offer(candidates,history))
    }

    @Test fun unavailableRowsNeverComeBackOnALaterPage() {
        val broken=Series("100","星落人间",tags="武侠",contentType=ContentType.SHORT)
        val other=Series("300","别的剧",contentType=ContentType.AI)
        val queue=RecommendationQueue()
        val snapshot=queue.markUnavailable(broken)
        assertEquals(listOf(other),queue.offer(listOf(broken,other)))
        val sequel=Series("400","星落人间第二季",contentType=ContentType.SHORT)
        assertTrue(queue.offer(listOf(sequel)).isEmpty())
        // A fresh visit starts a new session, so the dropped row is eligible again and
        // only sinks behind the rows the user has not seen yet.
        val restored=RecommendationQueue(snapshot)
        assertEquals(listOf(other,broken),restored.offer(listOf(broken,other,sequel)))
    }

    @Test fun oneBatchOnlyEverYieldsTheFirstRowOfAFamily() {
        val first=Series("100","星落人间",contentType=ContentType.SHORT)
        val second=Series("200","星落人间第2季",contentType=ContentType.SHORT)
        val other=Series("300","别的剧",contentType=ContentType.AI)
        val queue=RecommendationQueue()
        assertEquals(listOf(first,other),queue.offer(listOf(first,second,other)))
        assertTrue(queue.offer(listOf(second)).isEmpty())
    }

    @Test fun aLongShownHistoryNeverEmptiesAFiniteCatalogPage() {
        // 2026-12-18 regression: 259 persisted entries hard-dropped every row of the
        // finite website catalog, so each page came back fresh=0 and the 20-row prefetch
        // window never filled. A long history may reorder a page, never empty it.
        val queue=RecommendationQueue()
        val page=(1..24).map { Series("$it","剧目${it}号",contentType=ContentType.AI) }
        var snapshot=""
        page.forEach { snapshot=queue.recordShown(it) }
        val restored=RecommendationQueue(snapshot)
        assertEquals(24,restored.offer(page).size)
        assertEquals(0,restored.lastNovelCount)
        val next=Series("99","新剧",contentType=ContentType.AI)
        val revisiting=RecommendationQueue(snapshot)
        val ordered=revisiting.offer(listOf(page[0],next))
        assertEquals(2,ordered.size)
        assertEquals(next,ordered.first())
        assertEquals(1,revisiting.lastNovelCount)
    }

    private fun feedBody(
        ids: List<String>,
        session: String = "recommend-session",
        vertical: Map<String, Boolean?> = emptyMap(),
        titles: Map<String, String> = emptyMap(),
        aiUsage: Map<String, Int> = emptyMap(),
    ) = JSONObject()
        .put("code",0)
        .put("data",JSONObject().put("tab_item",JSONArray().put(
            JSONObject()
                .put("tab_type",16)
                .put("session_id",session)
                .put("cell_data",JSONArray().put(
                    JSONObject().put("cell_data",JSONArray().put(
                        JSONObject().put("video_data",JSONArray().apply {
                            ids.forEachIndexed { index,id ->
                                val row=JSONObject()
                                    .put("series_id",id)
                                    .put("series_title",titles[id] ?: "推荐$id")
                                    .put("series_cover","https://example.com/$id.jpg")
                                    .put("episode_cnt",index+10)
                                    .put("ai_usage_type",aiUsage[id] ?: 1)
                                if(vertical.containsKey(id) && vertical[id]==null) {
                                    // explicit "unknown": no orientation flag at all
                                } else {
                                    // Every row is landscape unless the test marks it
                                    // otherwise: the TV feed drops unknown orientation.
                                    row.put("video_list",JSONArray().put(
                                        JSONObject().put("vertical",vertical[id] ?: false)
                                    ))
                                }
                                put(row)
                            }
                        })
                    ))
                ))
        )))
        .toString()

    @Test fun accountFeedUsesOfficialSignedPagingAndCookie() {
        val requests=mutableListOf<Request>()
        val http=OkHttpClient.Builder().addInterceptor { chain ->
            val request=chain.request()
            requests+=request
            val offset=request.url.queryParameter("offset")?.toIntOrNull() ?: 0
            val body=feedBody(if(offset==0) listOf("101","102") else listOf("103","104"))
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val device=PlaybackDeviceSession {
            DeviceRegister.Registered("1905892595378490","1905892595382586")
        }
        val feed=RecommendationFeed(
            http,
            AccountCredentials("session=real-account"),
            pageTarget=2,
            playbackSession=device,
            clock={ 1_760_000_000_000L },
        )

        val first=feed.page(1)
        val second=feed.page(2)

        assertEquals(listOf("101","102"),first.items.map { it.id })
        assertEquals(listOf("103","104"),second.items.map { it.id })
        assertEquals(2,requests.size)
        val firstRequest=requests.first()
        assertEquals("/reading/bookapi/bookmall/tab/v1/",firstRequest.url.encodedPath)
        assertEquals("74332",firstRequest.url.queryParameter("version_code"))
        assertEquals("16",firstRequest.url.queryParameter("tab_type"))
        assertEquals("0",firstRequest.url.queryParameter("offset"))
        assertEquals("2",requests[1].url.queryParameter("offset"))
        assertEquals("1905892595378490",firstRequest.url.queryParameter("device_id"))
        assertEquals("session=real-account",firstRequest.header("Cookie"))
        assertNotNull(firstRequest.header("x-argus"))
        assertTrue(firstRequest.url.host.endsWith(".fqnovel.com"))
    }

    @Test fun aggregatingSmallServerPagesKeepsCursorAndDeduplicates() {
        var calls=0
        val http=OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            val ids=when(calls) {
                1 -> listOf("201")
                2 -> listOf("201","202")
                3 -> listOf("203")
                else -> listOf("204","205")
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(feedBody(ids).toResponseBody()).build()
        }.build()
        val feed=RecommendationFeed(
            http,
            AccountCredentials("session=real-account"),
            pageTarget=5,
            maxRounds=4,
            playbackSession=PlaybackDeviceSession {
                DeviceRegister.Registered("1905892595378490","1905892595382586")
            },
            clock={ 1_760_000_000_000L },
        )

        val result=feed.page(1)

        assertEquals(listOf("201","202","203","204","205"),result.items.map { it.id })
        assertEquals(4,calls)
        assertEquals(2,feed.cursor.expectedPage)
    }

    @Test fun firstPageStopsAfterOneUnseenRoundOnlyForTheTvDefaultTarget() {
        var calls=0
        val http=OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(feedBody(listOf("211","212")).toResponseBody()).build()
        }.build()
        val feed=RecommendationFeed(
            http,
            AccountCredentials("session=real-account"),
            playbackSession=PlaybackDeviceSession {
                DeviceRegister.Registered("1905892595378490","1905892595382586")
            },
            clock={ 1_760_000_000_000L },
        )

        val result=feed.page(1)

        assertEquals(listOf("211","212"),result.items.map { it.id })
        assertEquals(1,calls)
    }

    @Test fun firstPageCanUseSmallerTargetAndRoundsLimitWhileLaterPagesStayFull() {
        var calls=0
        val batches=listOf(
            listOf("301","302"),
            listOf("303","304"),
            listOf("305","306"),
            listOf("307","308"),
            listOf("309","310"),
        )
        val http=OkHttpClient.Builder().addInterceptor { chain ->
            val ids=batches.getOrElse(calls) { emptyList() }
            calls++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(feedBody(ids, session="s$calls").toResponseBody()).build()
        }.build()
        val feed=RecommendationFeed(
            http,
            AccountCredentials("session=real-account"),
            pageTarget=6,
            maxRounds=4,
            playbackSession=PlaybackDeviceSession {
                DeviceRegister.Registered("1905892595378490","1905892595382586")
            },
            clock={ 1_760_000_000_000L },
        )

        val first=feed.page(1, target=3, roundsLimit=2)
        val second=feed.page(2)

        assertEquals(listOf("301","302","303","304"),first.items.map { it.id })
        assertEquals(listOf("305","306","307","308","309","310"),second.items.map { it.id })
        assertEquals(5,calls)
    }

    @Test fun resetStartsNewBatchWithoutReplayingSeenItems() {
        val requests=mutableListOf<Request>()
        var calls=0
        val http=OkHttpClient.Builder().addInterceptor { chain ->
            val request=chain.request()
            requests+=request
            calls++
            val ids=when(calls) {
                1 -> listOf("301","302")
                2 -> listOf("303","304")
                else -> listOf("301","302","305","306")
            }
            val body=feedBody(ids)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val feed=RecommendationFeed(
            http,
            AccountCredentials("session=real-account"),
            pageTarget=2,
            playbackSession=PlaybackDeviceSession {
                DeviceRegister.Registered("1905892595378490","1905892595382586")
            },
            clock={ 1_760_000_000_000L },
        )

        val first=feed.page(1)
        val second=feed.page(2)
        feed.reset()
        val refreshed=feed.page(1)

        assertEquals(listOf("301","302"),first.items.map { it.id })
        assertEquals(listOf("303","304"),second.items.map { it.id })
        assertEquals(listOf("305","306"),refreshed.items.map { it.id })
        assertEquals(3,requests.size)
        assertEquals("0",requests.last().url.queryParameter("offset"))
        assertNull(requests.last().url.queryParameter("session_id"))
    }

    @Test fun portraitAndUnknownOrientationAreDroppedWhileLandscapeAiStays() {
        val http=OkHttpClient.Builder().addInterceptor { chain ->
            val body=feedBody(
                listOf("401","402","403","404"),
                vertical=mapOf("401" to false,"402" to true,"404" to null),
                aiUsage=mapOf("403" to 0),
            )
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val feed=RecommendationFeed(
            http,
            AccountCredentials("session=real-account"),
            pageTarget=3,
            maxRounds=1,
            playbackSession=PlaybackDeviceSession {
                DeviceRegister.Registered("1905892595378490","1905892595382586")
            },
            clock={ 1_760_000_000_000L },
        )

        val result=feed.page(1)

        // 401 landscape AI stays; 402 portrait AI, 403 live-action and 404
        // AI with no orientation flag are all dropped, but all stay "seen".
        assertEquals(listOf("401"),result.items.map { it.id })
        assertTrue(feed.cursor.seenIds().contains("402"))
        assertTrue(feed.cursor.seenIds().contains("403"))
        assertTrue(feed.cursor.seenIds().contains("404"))
    }

    @Test fun pagingContinuesPastPortraitOnlyRoundsUntilEnoughLandscapeItems() {
        val offsets=mutableListOf<String?>()
        var calls=0
        val http=OkHttpClient.Builder().addInterceptor { chain ->
            offsets+=chain.request().url.queryParameter("offset")
            calls++
            val body=when(calls) {
                1 -> feedBody(listOf("411","412"),vertical=mapOf("411" to true,"412" to true))
                2 -> feedBody(listOf("413"),vertical=mapOf("413" to true))
                else -> feedBody(listOf("414","415"),vertical=mapOf("414" to false,"415" to false))
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val feed=RecommendationFeed(
            http,
            AccountCredentials("session=real-account"),
            pageTarget=2,
            maxRounds=3,
            playbackSession=PlaybackDeviceSession {
                DeviceRegister.Registered("1905892595378490","1905892595382586")
            },
            clock={ 1_760_000_000_000L },
        )

        val result=feed.page(1)

        assertEquals(listOf("414","415"),result.items.map { it.id })
        assertEquals(listOf("0","2","3"),offsets)
        assertEquals(3,calls)
    }

    @Test fun sameSeriesAcrossSeasonsWithDifferentIdsIsDeduplicated() {
        var calls=0
        val saved=mutableListOf<RecommendationSeen>()
        val store=object: RecommendationSeenStore {
            override fun save(seen: RecommendationSeen) { saved+=seen }
        }
        val http=OkHttpClient.Builder().addInterceptor { chain ->
            calls++
            val body=if(calls==1) {
                feedBody(
                    listOf("501","502"),
                    titles=mapOf(
                        "501" to "大明，李景隆的别样人生第二季",
                        "502" to "独立剧A",
                    ),
                )
            } else {
                feedBody(
                    listOf("503","504"),
                    titles=mapOf(
                        "503" to "大明李景隆的别样人生第2季",
                        "504" to "独立剧B",
                    ),
                )
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val feed=RecommendationFeed(
            http,
            AccountCredentials("session=real-account"),
            pageTarget=3,
            maxRounds=3,
            playbackSession=PlaybackDeviceSession {
                DeviceRegister.Registered("1905892595378490","1905892595382586")
            },
            clock={ 1_760_000_000_000L },
            seenStore=store,
        )

        val result=feed.page(1)

        assertEquals(listOf("501","502","504"),result.items.map { it.id })
        assertEquals(2,calls)
        assertTrue(saved.isNotEmpty())
        assertTrue(saved.last().ids.contains("503"))
        assertTrue(saved.last().families.contains(recommendationFamilyKey("大明，李景隆的别样人生第二季")))
    }

    @Test fun persistedSeenIdsAndFamiliesSurviveANewFeedInstance() {
        val family=recommendationFamilyKey("同名剧第三季")
        val saved=mutableListOf<RecommendationSeen>()
        val store=object: RecommendationSeenStore {
            override fun load()=RecommendationSeen(ids=setOf("601"),families=setOf(family))
            override fun save(seen: RecommendationSeen) { saved+=seen }
        }
        val http=OkHttpClient.Builder().addInterceptor { chain ->
            val body=feedBody(
                listOf("601","602"),
                titles=mapOf(
                    "601" to "同名剧第一季",
                    "602" to "新剧",
                ),
            )
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val feed=RecommendationFeed(
            http,
            AccountCredentials("session=real-account"),
            pageTarget=1,
            maxRounds=1,
            playbackSession=PlaybackDeviceSession {
                DeviceRegister.Registered("1905892595378490","1905892595382586")
            },
            clock={ 1_760_000_000_000L },
            seenStore=store,
        )

        val result=feed.page(1)

        assertEquals(listOf("602"),result.items.map { it.id })
        assertTrue(saved.last().ids.containsAll(listOf("601","602")))
        assertTrue(saved.last().families.contains(family))
    }

    @Test fun familyKeyIgnoresSeasonSuffixSpacingAndPunctuation() {
        assertEquals(
            recommendationFamilyKey("大明，李景隆的别样人生第二季"),
            recommendationFamilyKey(" 大明李景隆的别样人生 第2部 "),
        )
        assertEquals(
            recommendationFamilyKey("悍妇边关:第一期"),
            recommendationFamilyKey("悍妇边关：第二期"),
        )
    }

    @Test fun familyKeyIgnoresTrailingSeasonNumberOnly() {
        assertEquals(
            recommendationFamilyKey("母凭子贵后被皇家宠上天3"),
            recommendationFamilyKey("母凭子贵后被皇家宠上天 2"),
        )
        assertEquals(
            recommendationFamilyKey("母凭子贵后被皇家宠上天（3）"),
            recommendationFamilyKey("母凭子贵后被皇家宠上天"),
        )
        assertEquals("重生1983", recommendationFamilyKey("重生1983"))
    }

    @Test fun familyKeyIgnoresCommonSeasonSuffixes() {
        val base = recommendationFamilyKey("我在古代当团宠")
        assertEquals(base, recommendationFamilyKey("我在古代当团宠番外"))
        assertEquals(base, recommendationFamilyKey("我在古代当团宠·前传"))
        assertEquals(base, recommendationFamilyKey("我在古代当团宠 续集"))
        assertEquals(base, recommendationFamilyKey("我在古代当团宠特别篇"))
    }

    @Test fun watchedRowsAreDemotedBehindFreshRowsWithoutBeingDropped() {
        val items = listOf(
            Series("701", "看过的剧第一季", landscape = true),
            Series("702", "新剧甲", landscape = true),
            Series("703", "新剧乙", landscape = true),
        )

        val ranked = RecommendationRanking.demoteWatched(
            items,
            watchedIds = setOf("701"),
            watchedFamilies = emptySet(),
        )

        assertEquals(listOf("702", "703", "701"), ranked.map { it.id })
    }

    @Test fun watchedFamilyDemotesAnotherSeasonWithADifferentId() {
        val items = listOf(
            Series("711", "大明，李景隆的别样人生第二季", landscape = true),
            Series("712", "独立新剧", landscape = true),
        )

        val ranked = RecommendationRanking.demoteWatched(
            items,
            watchedIds = emptySet(),
            watchedFamilies = setOf(recommendationFamilyKey("大明李景隆的别样人生 第2部")),
        )

        assertEquals(listOf("712", "711"), ranked.map { it.id })
    }

    @Test fun noHistoryLeavesFeedOrderUntouched() {
        val items = listOf(
            Series("721", "甲", landscape = true),
            Series("722", "乙", landscape = true),
        )

        assertEquals(
            items,
            RecommendationRanking.demoteWatched(items, emptySet(), emptySet()),
        )
    }

    @Test fun historySnapshotUsesIdsAndSeasonInsensitiveFamilies() {
        val history = listOf(
            BackupProgress(
                Series("731", "母凭子贵后被皇家宠上天3"),
                "9001",
                0,
                10_000,
                60_000,
                false,
                1_760_000_000_000L,
            ),
        )

        val snapshot = RecommendationRanking.fromHistory(history)

        assertTrue(snapshot.ids.contains("731"))
        assertTrue(snapshot.families.contains(recommendationFamilyKey("母凭子贵后被皇家宠上天 2")))
    }

    @Test fun accountFeedDemotesWatchedRowsWithinTheSameBatch() {
        val http=OkHttpClient.Builder().addInterceptor { chain ->
            val body=feedBody(listOf("741","742","743"))
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        val feed=RecommendationFeed(
            http,
            AccountCredentials("session=real-account"),
            pageTarget=3,
            maxRounds=1,
            playbackSession=PlaybackDeviceSession {
                DeviceRegister.Registered("1905892595378490","1905892595382586")
            },
            clock={ 1_760_000_000_000L },
            history={ RecommendationSeen(ids=setOf("741")) },
        )

        val result=feed.page(1)

        assertEquals(listOf("742","743","741"),result.items.map { it.id })
    }

    @Test fun recommendationSnapshotKeepsOnlyFeedMetadata() {
        val page = CatalogPage(
            listOf(
                Series(
                    "751",
                    "缓存剧",
                    "https://example.com/cover.jpg",
                    "简介",
                    "共 10 集",
                    "都市",
                    landscape = true,
                ),
            ),
            hasMore = true,
        )

        val decoded = CatalogSnapshot.decode(
            CatalogSnapshot.encode(page.items, page.hasMore, 1_760_000_000_000L),
            1_760_000_000_000L,
        )

        assertEquals(listOf("751"), decoded?.items?.map { it.id })
        assertEquals(true, decoded?.hasMore)
    }

    @Test fun historyGateExcludesEveryRowTheHistoryMenuShows() {
        val gate = RecommendationHistoryGate()
        val candidates = listOf(
            Series("801", "历史里有的剧", landscape = true),
            Series("802", "历史里有的剧第二季", landscape = true),
            Series("803", "没看过的新剧", landscape = true),
        )
        val watched = RecommendationRanking.fromHistory(
            listOf(
                BackupProgress(
                    Series("801", "历史里有的剧"),
                    "9001",
                    0,
                    10_000,
                    60_000,
                    false,
                    1_760_000_000_000L,
                ),
            ),
        )

        val unseen = gate.unseen(candidates, watched)

        // The id AND the season-insensitive family are both excluded.
        assertEquals(listOf("803"), unseen.map { it.id })
        assertEquals(2, gate.deferredCount)
    }

    @Test fun historyGateReleasesWatchedRowsOnlyAfterTheCatalogRanDry() {
        val gate = RecommendationHistoryGate()
        val watched = RecommendationSeen(ids = setOf("811"), families = emptySet())
        val seen = Series("811", "看过的剧", landscape = true)
        val unseen = Series("812", "新剧", landscape = true)

        assertEquals(listOf("812"), gate.unseen(listOf(seen, unseen), watched).map { it.id })
        // The watched row is held back, never lost: the caller releases it only once the
        // catalog has no unseen row left.
        assertEquals(1, gate.deferredCount)

        val released = gate.release()
        assertEquals(listOf("811"), released.map { it.id })
        assertEquals(0, gate.deferredCount)
    }

    @Test fun historyGateNeverReleasesTheSameDramaTwiceInOneVisit() {
        val gate = RecommendationHistoryGate()
        val watched = RecommendationSeen(ids = setOf("821"), families = emptySet())
        val seen = Series("821", "看过的剧", landscape = true)

        assertTrue(gate.unseen(listOf(seen), watched).isEmpty())
        assertEquals(listOf("821"), gate.release().map { it.id })

        // A later page of the same visit must not queue the released row again.
        assertTrue(gate.unseen(listOf(seen), watched).isEmpty())
        assertTrue(gate.release().isEmpty())
    }

    @Test fun historyGateLeavesAnUnwatchedCatalogUntouched() {
        val gate = RecommendationHistoryGate()
        val candidates = listOf(
            Series("831", "甲", landscape = true),
            Series("832", "乙", landscape = true),
        )

        assertEquals(candidates, gate.unseen(candidates, RecommendationSeen()))
        assertEquals(0, gate.deferredCount)
    }
}
