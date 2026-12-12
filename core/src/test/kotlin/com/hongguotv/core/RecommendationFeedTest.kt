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
    @Test fun publicRecommendationsPreferNewRowsAcrossCacheAndLivePages() {
        val watchedDrama=Series("100","一念江湖",tags="武侠")
        val newDrama=Series("200","风起长安",tags="武侠")
        val watched=RecommendationRanking.fromHistory(
            listOf(BackupProgress(watchedDrama,"101",0,14_000,60_000,false,1)),
        )
        val queue=RecommendationQueue()
        assertEquals(emptyList<Series>(),queue.offer(listOf(watchedDrama),watched))
        assertEquals(
            listOf(newDrama),
            queue.offer(listOf(watchedDrama,Series("102","一念江湖第2季",tags="武侠"),newDrama),watched),
        )
        assertEquals(emptyList<Series>(),queue.offer(listOf(newDrama,Series("201","风起长安·番外篇")),watched))
        assertEquals(listOf(watchedDrama),queue.takeDeferred(1))
        assertEquals(emptyList<Series>(),queue.takeDeferred(1))
    }

    @Test fun publicRecommendationsCanReleaseOneWatchedFallbackWithoutDrainingTheQueue() {
        val first=Series("100","星落人间")
        val second=Series("200","山河之约")
        val newDrama=Series("300","明月来时")
        val history=RecommendationSeen(ids=setOf("100","200"))
        val queue=RecommendationQueue()
        assertEquals(emptyList<Series>(),queue.offer(listOf(first,second),history))
        assertEquals(listOf(first),queue.takeDeferred(1))
        assertEquals(listOf(newDrama),queue.offer(listOf(first,second,newDrama),history))
        assertEquals(listOf(second),queue.takeDeferred(Int.MAX_VALUE))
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
}
