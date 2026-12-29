// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.annotation.SuppressLint
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.widget.*
import android.text.TextUtils
import androidx.media3.common.*
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.ui.PlayerView
import com.hongguotv.core.*
import java.util.concurrent.Executors

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MainActivity: Activity() {
    private companion object {
        const val TAB_RECOMMEND=10
        /** Immersive feed of landscape AI series (multi-season AI dramas only). */
        const val TAB_AI_SERIES=11
        const val RECOMMENDATION_PAGE_LOOKAHEAD=3
        /**
         * 2026-12-19: how many consecutive server pages may come back with NOTHING new
         * before the feed is treated as exhausted and the dramas the history gate held
         * back are handed back ("除非没视频了"). The catalog is finite, so without a bound
         * the tab would page to page 100 looking for a row it will never find.
         */
        const val RECOMMENDATION_DRY_PAGE_LIMIT=12
        const val PREFETCH_NEAR=4
        const val PREFETCH_COOLDOWN_MS=8_000L
        const val PREFETCH_BUFFER_NEAR_MS=10_000L
        const val PREFETCH_BUFFER_FAR_MS=25_000L
        const val PREFETCH_RECOMMEND_BUFFER_MS=4_000L
        const val PREFETCH_BUFFER_PAUSE_MS=15_000L
        const val PLAYER_CONTROLS_AUTO_HIDE_MS=4_000L
        const val HANDOFF_FRAME_TIMEOUT_MS=4_000L
        const val SPEED_HINT_RESTORE_MS=1_400L
        const val DANMAKU_EMPTY_PAGE_RETRIES=3
        const val SILENT_RECOVERY_COOLDOWN_MS=15_000L
        /**
         * 2026-12-18 (v1.1.58, S621 measured): background resolves that may run at once.
         * The pool is 4 threads; leaving one slot free keeps a row the user is already
         * pressing from queueing behind three reads nobody has reached yet.
         */
        const val RECOMMENDATION_PARALLEL_READS=3
        /**
         * 2026-12-19 (S621 measured): bytes a row needs in memory before its standby can
         * decode its first frame without another Range round trip (~250 KB/s on the
         * device, so this is the 8 s budget). Distant rows only get a quarter of it.
         */
        const val RECOMMENDATION_WARM_BYTES=2L*1024*1024
        const val AI_SERIES_WARM_PAGE_TTL_MS=10*60_000L
        const val AI_SERIES_WARM_STREAM_TTL_MS=5*60_000L
        /**
         * 2026-12-18 (v1.1.58): the 接着看 shelf on 首页 and the 历史 grid re-read the watch
         * records on this cadence. Playback progress is persisted every 5 s, so a shorter
         * interval would only repaint the same text; a longer one makes a just-finished
         * episode look stale.
         */
        const val WATCH_RECORDS_REFRESH_MS=5_000L
        const val WATCH_HISTORY_REFRESH_MS=5_000L
    }
    private val bg=TvStyle.background; private val surface=TvStyle.surface
    private val accent=TvStyle.accent; private val white=TvStyle.text; private val muted=TvStyle.muted
    private val main=Handler(Looper.getMainLooper())
    private val io=Executors.newFixedThreadPool(3)
    /** One slow related-work lookup must never occupy the detail/playback IO pool. */
    private val relatedWorker=Executors.newSingleThreadExecutor()
    /**
     * Timing probe for the playback chain. The 4-5s cold resolve on S621 was
     * invisible because StreamScheduler logs through java.util.logging (not
     * logcat). This records DNS / TCP / TLS / TTFB per API call so a slow
     * ladder can be attributed to the network or to the server.
     */
    private val repository=ContentRepository(http=okhttp3.OkHttpClient.Builder()
        .connectTimeout(15,java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(30,java.util.concurrent.TimeUnit.SECONDS)
        .callTimeout(45,java.util.concurrent.TimeUnit.SECONDS)
        .eventListenerFactory { call ->
            object: okhttp3.EventListener() {
                private val start=android.os.SystemClock.elapsedRealtime()
                private var dnsAt=0L; private var tcpAt=0L; private var tlsAt=0L
                private val host=call.request().url.host
                override fun dnsEnd(call: okhttp3.Call,domain: String,results: List<java.net.InetAddress>) {
                    dnsAt=android.os.SystemClock.elapsedRealtime()
                }
                override fun secureConnectStart(call: okhttp3.Call) {
                    tcpAt=android.os.SystemClock.elapsedRealtime()
                }
                override fun secureConnectEnd(call: okhttp3.Call,handshake: okhttp3.Handshake?) {
                    tlsAt=android.os.SystemClock.elapsedRealtime()
                }
                override fun responseHeadersEnd(call: okhttp3.Call,response: okhttp3.Response) {
                    val now=android.os.SystemClock.elapsedRealtime()
                    val path=call.request().url.encodedPath
                    val total=now-start
                    // Only slow API calls: healthy ones (100-300ms) are noise on a TV
                    // whose logd ring buffer is already under pressure.
                    if(total>500 && !host.contains("byteimg")&&!host.contains("bytecdn")&&!host.contains("zjcdn")) {
                        android.util.Log.i(
                            "HongguoTV",
                            "Http $host$path dns=${if(dnsAt>0) dnsAt-start else -1} " +
                                "tcp=${if(tcpAt>0) tcpAt-dnsAt else -1} tls=${if(tlsAt>0) tlsAt-tcpAt else -1} " +
                                "ttfb=${now-(if(tlsAt>0) tlsAt else if(tcpAt>0) tcpAt else start)} total=$total",
                        )
                    }
                }
            }
        }
        .build())
    private val networkCleanup=Executors.newSingleThreadExecutor()
    private val prefetchWorker=Executors.newSingleThreadExecutor()
    /**
     * 2026-12-18: the recommendation feed prepared ONE stream at a time on the shared
     * single-thread prefetch worker, so rapid presses outran the queue and every switch
     * after the first was cold. A dedicated pool keeps the next items resolving while the
     * user is still pressing; playbackPrefetch stays serial.
     *
     * 2026-12-18 (v1.1.58, S621 measured): this pool used to be 2 threads AND each job
     * stayed on its thread for the whole 2 MB warm-up after the resolve. Measured on
     * S621 at ~240 KB/s, that warm-up alone takes ~8.5 s, so both threads were parked
     * downloading bytes for rows the user had already passed and the next press found
     * nothing prepared ("Recommendation requested index=14..17 cached=false", foreground
     * resolve 6676-7476 ms). The resolve pool is now 4 threads and the warm-up moved to
     * its own serial worker, so a resolve slot is never blocked by byte downloads.
     */
    private val recommendationWorker=Executors.newFixedThreadPool(4)
    /**
     * 2026-12-18 (v1.1.58, S621 measured): the 2 MB warm-up is what makes a prepared row
     * play instantly, but it must never occupy a resolve thread. It runs here, serially,
     * nearest row first, and a key that is no longer inside the window is dropped
     * instead of downloaded.
     */
    private val recommendationWarmWorker=Executors.newSingleThreadExecutor()
    /**
     * 2026-12-18: the feed's FOREGROUND resolve shared the single global work() slot, so
     * every press cancelled its predecessor and invalidatePage() cancelled it again on
     * each playEpisode. A press now owns one slot per stream key on its own pool.
     */
    private val recommendationForegroundWorker=Executors.newFixedThreadPool(2)
    private val catalogPrefetchWorker=Executors.newSingleThreadExecutor()
    private var catalogPrefetchJob: java.util.concurrent.Future<*>?=null
    private var catalogPrefetchEpoch=0
    private var playbackHttp: okhttp3.OkHttpClient?=null
    private class PreparedEpisode(val opened: OpenedStream,val http: okhttp3.OkHttpClient?)
    private val preparedEpisodes=linkedMapOf<String,PreparedEpisode>()
    private var pendingEpisode: EpisodeHandoff<PreparedEpisode>?=null
    private var claimedEpisode: EpisodeHandoff<PreparedEpisode>?=null
    private var playbackRequest=0
    private var standby: EpisodeStandby?=null
    private var previousPreview: EpisodeStandby?=null
    /**
     * A parked TextureView player retained for the next standby. The MediaTek decoder
     * pool is small enough that teardown + reacquire on every rapid press dominates the
     * switch. This slot is explicit (not retiringPlayers) so unrelated drains cannot
     * release it before the next row is prepared.
     */
    private var recyclableStandby: EpisodeStandby?=null
    private var previewReuseEnabled=true
    private val retiringPlayers=mutableListOf<Pair<PlayerView?,ExoPlayer?>>()
    private var standbyDisabled=false
    private var standbyNextAt=0L
    // 2026-12-18: one standby failure used to disable pre-decoding for the whole
    // Activity, which turned every later switch into a cold ~350ms start. Failures
    // now cool down and retry instead of permanently turning the optimization off.
    private var standbyFailures=0
    /**
     * 2026-12-18: a hot recommendation handoff used to finish in ~110ms and then lose
     * another ~300ms because the READY/first-frame callbacks built the NEXT standby
     * ExoPlayer + PlayerView on the same main-thread turn. That pushed the frame commit
     * (the moment the new video is really on screen) to 515-698ms on S621. Nothing may
     * construct a player while the handoff frame is still waiting for its commit.
     */
    private var previewCommitPending=false
    /**
     * 2026-12-18: the frame-commit callback is registered on the shared ViewTreeObserver
     * and is not cancelled by the next switch. Without a token a stale callback from the
     * previous press would open the gate that the new press just closed.
     */
    private var previewCommitToken=0
    private var previewCommitFailsafe: Runnable?=null
    /**
     * 2026-12-18 (S621 measured): the first BUFFERING tick of a HOT handoff used to
     * throw the next pre-decoded standby away. `showFirstFrame()` runs BEFORE
     * `onPlaybackStateChanged()` on the hot path and clears `firstFrame`, so the old
     * `hot!=null && firstFrame` test was ALWAYS false and every rapid press paid a cold
     * pre-decode (keyMs 2926 instead of ~196). This flag owns that window: it is armed
     * with the handoff and cleared once the handoff frame is committed.
     */
    private var previewHandoffActive=false

    /** Open the gate for one switch. A stale commit callback or failsafe cannot open it. */
    private fun armPreviewCommitGate() {
        val token=++previewCommitToken
        previewCommitPending=true
        previewCommitFailsafe?.let { main.removeCallbacks(it) }
        val failsafe=Runnable {
            if(token!=previewCommitToken || !previewCommitPending) return@Runnable
            previewCommitPending=false
            previewHandoffActive=false
            if(recommendationFeedMode && screen=="player") {
                val pending=recommendationNavigation.pending
                if(pending!=null) playRecommendationFeedItem(pending.index,pending.keyTime)
                else prefetchRecommendationFeedStream()
            }
        }
        previewCommitFailsafe=failsafe
        main.postDelayed(failsafe, 1_500L)
    }

    private fun releasePreviewCommitGate(token: Int): Boolean {
        if(!previewCommitPending) return true
        if(token!=previewCommitToken) return false
        previewCommitPending=false
        previewCommitFailsafe?.let { main.removeCallbacks(it) }
        previewCommitFailsafe=null
        return true
    }
    /** A new recommendation press supersedes any frame commit that is still in flight. */
    private fun cancelPreviewCommitGate() {
        previewCommitToken++
        previewCommitPending=false
        previewCommitFailsafe?.let { main.removeCallbacks(it) }
        previewCommitFailsafe=null
    }
    private var prefetchJob: java.util.concurrent.Future<*>?=null
    private var prefetchScope: RequestScope?=null
    private var prefetchEpoch=0
    private var activeEpisodeKey: String?=null
    private val episodeRetries=EpisodeRetries()
    private val prefetchBackoff=PrefetchBackoff()
    private val prefetchRetries get()=episodeRetries.deadlines
    private var prefetchNextAt=0L
    private var readySince=0L
    // Verified-downgrade state (upstream 2026-11-14 capability port): the picked tier,
    // its real coded size from the MP4 header, and the full ladder of this episode.
    private var autoDowngrades=0
    private var autoQualityFallbacks=0
    private var forceBestOnNextPlay=false
    private var attemptedQuality=0
    private var currentTrack: VideoTracks.Track?=null
    private var currentTier: StreamInfo?=null
    private var currentTiers: List<StreamInfo> = emptyList()
    private var failureLearnedForAttempt=false
    private var capabilityConfirmedForAttempt=false
    private lateinit var artwork: ArtworkLoader
    private data class DeferredUi(val apply: ()->Unit,val discard: ()->Unit={})
    private var deferredWork: DeferredUi?=null
    private var initialCatalogPending=true
    private var restoreStoppedPage=false
    private var pendingDetail: Series?=null
    private var detailAutoplay=true
    /** Auto-retry of a failed detail load; cancelled by invalidatePage(). */
    private var detailRetryRunnable: Runnable?=null
    private var libraryLoadError: Throwable?=null
    private var workScope: RequestScope?=null
    private var workJob: java.util.concurrent.Future<*>?=null
    private var playerListener: Player.Listener?=null
    private var analyticsListener: AnalyticsListener?=null
    private var directPlayback=false
    private var collection: String?=null
    private var collectionReturn: CatalogState?=null
    private var collectionFocus=""
    private var homeGridFocus=false
    private var homeResetDone=false
    /** True while a tab switch was triggered by focus landing on another nav button. */
    private var navSwitchFocus=false
    /** Guards against overlapping infinite-scroll page fetches. */
    private var loadingMore=false
    /**
     * True while an in-place grid rebuild (infinite scroll append) is swapping views.
     * Removing the focused card makes Android hand focus to the top nav bar, whose
     * focus-to-switch listener would then jump the app to the 首页 tab. This flag
     * suppresses that auto-switch until the rebuild restores focus on the grid.
     */
    private var rebuildingGrid=false
    /** Refresh button + status line for the global short/comic drama tabs. */
    private var tabRefresh: View?=null
    /** Immersive recommendation feed: one series episode at a time, D-pad up/down switches items. */
    private var recommendationFeedMode=false
    /**
     * Which channel the immersive feed is currently serving. The feed state machine
     * (queue, prefetch, playback, keys) is a single session shared by both channels;
     * this is what tells the page loader and the channel bar which one owns it.
     */
    private var feedTab: Int = TAB_RECOMMEND
    /** Formal playback was entered from the preview; BACK restores that same feed item. */
    private var recommendationReturnToPreview=false
    private var recommendationFeedLoading=false
    private var recommendationFeedItems=emptyList<Series>()
    private var recommendationFeedIndex=-1
    private var recommendationFrontier=-1
    private var recommendationKeyTime=0L
    private var recommendationFeedPage=0
    private var recommendationFeedHasMore=false
    private var recommendationNavigation=RecommendationNavigation()
    private val recommendationFeedSwitching get()=recommendationNavigation.pending!=null
    private var recommendationFeedPendingDirection=0
    private var recommendationFeedSession=0
    private var recommendationFeedPageJob: java.util.concurrent.Future<*>?=null
    private val recommendationFeedDetailJobs=mutableMapOf<String,java.util.concurrent.Future<*>>()
    private val recommendationFeedDetailTokens=mutableMapOf<String,Int>()
    private var recommendationFeedDetailToken=0
    private class AiSeriesWarmup(
        val epoch: Int,
        @Volatile var page: CatalogPage?=null,
        @Volatile var pageAt: Long=0L,
        @Volatile var firstItem: Series?=null,
        @Volatile var firstDetail: Detail?=null,
        @Volatile var firstKey: String?=null,
        @Volatile var firstStream: PreparedEpisode?=null,
        @Volatile var warmedAt: Long=0L,
        @Volatile var done: Boolean=false,
    )
    private var aiSeriesWarm: AiSeriesWarmup?=null
    private var aiSeriesWarmJob: java.util.concurrent.Future<*>?=null
    private var aiSeriesWarmScope: RequestScope?=null
    private var aiSeriesWarmEpoch=0
    private var aiSeriesWarmWaitingSession=-1
    private var aiSeriesWarmRunnable: Runnable?=null
    /** The disk snapshot is a cold-start shortcut; later entries use the live feed. */
    private var recommendationQueue=RecommendationQueue()
    /**
     * Excludes every drama the history menu shows and hands those rows back only when
     * the catalog has nothing else left. Reset per visit by [enterRecommendationFeed].
     */
    private var recommendationHistoryGate=RecommendationHistoryGate()
    /** Consecutive server pages that produced no row outside the watch history. */
    private var recommendationPagesWithoutUnseen=0
    private var recommendationPagesWithoutFresh=0
    private val recommendationFeedDetails=linkedMapOf<String,Detail>()
    /**
     * Season counts proven for recommendation rows, by series id.
     *
     * The recommendation payload carries no season field, so the count comes from one
     * signed 相关作品 read per row. Only the row currently on screen is probed: a
     * per-row probe across the whole window would spend up to twenty signed reads on
     * one visit. Kept apart from [Detail] and [Series.seasons] on purpose — rewriting
     * those would invalidate every cached detail and force a refetch on each switch.
     */
    private val recommendationSeasonCounts=linkedMapOf<String,Int>()
    /** Probe in flight for the on-screen row; a new row cancels the previous one. */
    private var recommendationSeasonJob: java.util.concurrent.Future<*>?=null
    private var recommendationSeasonScope: RequestScope?=null
    // 2026-12-18: one in-flight stream read used to block every other background
    // read, so rapid presses outran a single-slot queue. Track the keys in flight
    // instead of a single job so two items can resolve at once.
    // 2026-12-18 (v1.1.58, S621 measured): a COLD press used to call
    // cancelRecommendationStreamPrefetch(), which cancelled EVERY background read
    // and delivered null to every pending handoff. The press that needed the
    // prefetch most destroyed it, and the next press paid a full cold resolve
    // (keyMs 2926-4328). Ownership is now per key: a press only ever drops its own
    // stale read, never a neighbour that is still resolving.
    private val recommendationStreamKeysInFlight=mutableSetOf<String>()
    private val recommendationStreamScopes=mutableMapOf<String,RequestScope>()
    private val recommendationStreamJobs=mutableMapOf<String,java.util.concurrent.Future<*>>()
    /** Keys whose warm-up is queued or running on [recommendationWarmWorker]. */
    private val recommendationWarmKeys=mutableSetOf<String>()
    // 2026-12-18: handoffs are indexed by stream key so a rapid DOWN can claim the
    // read that is already running for its own target while another keeps resolving.
    private val pendingRecommendations=mutableMapOf<String,EpisodeHandoff<PreparedEpisode>>()
    /** Per-key invalidation, so one press cannot discard a neighbour's result. */
    private val recommendationStreamKeyEpochs=mutableMapOf<String,Int>()
    private val recommendationRetries=mutableMapOf<String,Long>()
    // 2026-12-18 (S621 measured): the feed's FOREGROUND resolve shared the single global
    // work() slot, so every press killed the previous press's resolve - even when that
    // resolve was about to cache a stream an UP press would need. A press now only ever
    // owns its own key; a neighbour keeps resolving and its result is cached.
    private val recommendationForegroundScopes=mutableMapOf<String,RequestScope>()
    private val recommendationForegroundJobs=mutableMapOf<String,java.util.concurrent.Future<*>>()
    private val recommendationForegroundEpochs=mutableMapOf<String,Int>()
    /** Keys whose pending handoff already has a receiver; claim() may only run once. */
    private val claimedRecommendationKeys=mutableSetOf<String>()
    private val detailRetries=mutableMapOf<String,Long>()
    /** The preview feed starts at 1080P even when the normal-player setting is lower. */
    private var recommendationQuality=1080
    /** Bottom title/synopsis card shown while the recommendation feed is in preview playback. */
    private var recommendationInfo: LinearLayout?=null
    private var recommendationInfoTitle: TextView?=null
    private var recommendationInfoSynopsis: TextView?=null
    private var recommendationInfoCounts: TextView?=null
    /** Settings row showing the live account label after QR login/profile sync. */
    private var accountButton: TextView?=null
    /** Theme sub-category bar for the short/comic tabs: "" = 全部 (default feed). */
    private var themeSlug=""
    private val themeButtons=mutableMapOf<String,View>()
    /** Set by switchTheme: after the new theme loads, focus stays on that theme button. */
    private var themeFocusSlug: String?=null
    /** Theme list per content type (session cache; fetched once, follows site changes). */
    private val themesByType=mutableMapOf<ContentType,List<Theme>>()
    /** Theme selection per tab (1=短剧, 2=漫剧): "" = 全部. */
    private val tabTheme=mutableMapOf<Int,String>()
    /** Horizontally scrolling theme bar container, tracked to keep it scrolled to the focused button. */
    private var themeScroll: HorizontalScrollView?=null
    /** Home shelves show every content type at once; each tab keeps its own catalog. */
    private var homeShort=emptyList<Series>()
    private var homeComic=emptyList<Series>()
    private var homeAi=emptyList<Series>()
    private fun tabContentType(): ContentType = when(tab) { 1 -> ContentType.SHORT; 2 -> ContentType.COMIC; 3 -> ContentType.AI; TAB_AI_SERIES -> ContentType.AI; else -> library.contentType }
    private fun navFor(index: Int): View =
        nav.firstOrNull { it.tag?.toString()=="nav:$index" } ?: error("导航项不存在：$index")
    /** Channel tabs used outside the catalog (feed launch surface and player menu). */
    private fun buildOverlayChannelNav(
        selected: Int,
        into: MutableList<View>,
        switchOnFocus: Boolean=false,
        onSelect: (Int)->Unit,
    ): LinearLayout {
        val top=row().apply {
            setPadding(dp(5),dp(5),dp(5),dp(5)); background=TvStyle.glassBar(this@MainActivity)
        }
        listOf(
            0 to "首页",
            TAB_AI_SERIES to "系列剧",
            TAB_RECOMMEND to "推荐",
            1 to "短剧",
            2 to "漫剧",
            3 to "AI剧",
            4 to "搜索",
            5 to "榜单",
            6 to "收藏",
            7 to "历史",
            8 to "预约",
            9 to "设置",
        ).forEach { (index,label) ->
            val item=button(label,index==selected) { onSelect(index) }.apply {
                tag="channel:$index"
                textSize=12.5f; gravity=Gravity.CENTER; setPadding(0,0,0,0)
                minHeight=dp(TvStyle.CONTROL_COMPACT)
            }
            fun paint(focused: Boolean) = TvStyle.paintNav(item,focused,index==selected)
            paint(false)
            item.setOnFocusChangeListener { _,focused ->
                paint(focused)
                if(focused) selectionPreview?.blank()
                if(focused && switchOnFocus && index!=selected) onSelect(index)
            }
            into+=item
            top.addView(item,lp(0,dp(32)).apply { weight=1f; leftMargin=dp(2) })
        }
        return top
    }
    private val pageSize=20
    private var catalogScroll: ScrollView?=null
    private var settingsScroll: ScrollView?=null
    private var catalogBody: LinearLayout?=null
    private var homePosition: HomeScreen.Position?=null
    /** goBack's home reset clears homePosition on purpose; releaseCatalogViews must not
     *  re-capture the live HomeScreen's position over it (the reset would be undone and
     *  the page would stay scrolled to the comic/AI shelf instead of the initial top). */
    private var discardHomePosition=false
    private var catalogPageKey=""
    private val scrollPositions=mutableMapOf<String,Int>()
    private val catalogCards=linkedMapOf<String,View>()
    private val cardImages=linkedMapOf<String,Pair<ImageView,String>>()
    /** Incremental append state: the grid's row container, card row list, focus map and
     *  geometry, kept so loadMore can append new rows without rebuilding the grid. */
    private var gridList: LinearLayout?=null
    private var gridScroll: ScrollView?=null
    private var gridCards=mutableListOf<View>()
    private var gridFlatIndex=mutableMapOf<View,Int>()
    private var gridCount=6
    private var gridWidth=0
    private var gridLoadingRow: View?=null
    private var loadingOverlay: FrameLayout?=null
    private var homeScreen: HomeScreen?=null
    private var selectionPreview: SeriesPreview?=null
    private var homeFromCache=false
    private var homeUpdateCount=0
    private var launchStarted=android.os.SystemClock.elapsedRealtime()
    private val activityStarted=launchStarted
    private var homeContentLogged=false
    private lateinit var library: Library
    private lateinit var tvTools: TvTools
    private lateinit var updater: AppUpdater
    private lateinit var cloudAccount: AccountController
    /**
     * Landscape AI series page. Built lazily on first visit so the feed session and
     * its account cookie are taken from the account state at that moment; the
     * recommendation feed serves anonymous identities as well, so a missing cookie
     * is not an error.
     */
    private val aiSeriesCatalog by lazy {
        AiSeriesCatalog(
            RecommendationAiSeriesSource(repository.http, { cloudAccount.recommendationCredentials() ?: AccountCredentials("") }),
            { id -> repository.seriesGroup(id) },
            { id -> repository.related(id) },
        )
    }
    private lateinit var mediaSession: TvMediaSession
    private val sleepTimer=SleepTimer { android.os.SystemClock.elapsedRealtime() }
    private var sleepStopped=false
    private val skipGuard=com.hongguotv.core.EpisodeSkipGuard()
    private var skipDialog: android.app.Dialog?=null
    /** The user rewound into the intro manually; do not pull the playhead forward again. */
    private var skipIntroSuppressed=false
    private var playerView: PlayerView?=null
    private var playbackPoster: ImageView?=null
    private var handoffFrame: PlayerView?=null
    private var handoffFrameTimeout: Runnable?=null
    private var handoffFrameHeldAt=0L
    private var danmakuOverlay: DanmakuOverlay?=null
    private var danmakuJob: java.util.concurrent.Future<*>?=null
    @Volatile private var danmakuDurationMs=0L
    @Volatile private var danmakuPlayheadMs=0L
    private var playerChannelNav: LinearLayout?=null
    private val playerChannelButtons=mutableListOf<View>()
    private lateinit var favoriteMonitor: FavoriteMonitor
    private val favoriteBadges=mutableMapOf<String,TextView>()
    private var favoriteCheck: TextView?=null
    private var playerSidebar: PlayerSidebar?=null
    private var playerSeriesJob: java.util.concurrent.Future<*>?=null
    private var nextSeasonJob: java.util.concurrent.Future<*>?=null
    private var nextSeasonPrepared: Detail?=null
    private var nextSeasonPreparedFor: String?=null
    private var nextSeasonProbedFor: String?=null
    private var nextSeasonStarting=false
    private var nextSeasonAwaitingStart=false
    /** Pending silent retry of a failed next-season lookup. */
    private var nextSeasonRetryRunnable: Runnable?=null
    private var nextSeasonRetryAttempt=0
    private val recovery=RecoveryBudget()
    private var retryPending=false
    private var autoRecovery=false
    private var recoveryStableSince=0L
    private var startPosition=0L
    private var retryPosition=0L
    private var requestedAutoplay=true
    private var retryAutoplay=true
    private var refreshPlaybackUrl=false
    private var foreground=false
    private lateinit var connectivity: ConnectivityManager
    private var networkRegistered=false
    private val networkCallback=object: ConnectivityManager.NetworkCallback() {
        // 2026-12-18 (v1.1.58): this callback fires on EVERY capability change, so a single
        // Wi-Fi flap inside a feed session used to run cancelPrefetch() and drop every
        // prepared stream ("cached=5" -> "cached=0"), making every following press cold.
        // Inside the feed only the unreachable rows may go, exactly like onTrimMemory.
        private fun changed() { main.post {
            if(connectivity.isActiveNetworkMetered || !networkAvailable()) {
                if(recommendationFeedMode && foreground && screen=="player") trimRecommendationCache() else cancelPrefetch()
            }
            if(foreground && screen=="player" && playError && autoRecovery) scheduleRecovery()
        } }
        override fun onAvailable(network: Network) { changed() }
        override fun onLost(network: Network) { changed() }
        override fun onCapabilitiesChanged(network: Network,capabilities: NetworkCapabilities) { changed() }
        override fun onBlockedStatusChanged(network: Network,blocked: Boolean) { changed() }
    }
    private val retryRunnable=Runnable {
        retryPending=false
        if(foreground && screen=="player" && playError && autoRecovery && !sleepStopped) {
            if(recommendationFeedSwitching || !networkAvailable()) scheduleRecovery()
            else if(recovery.consume()) {
                android.util.Log.i("HongguoTV","Automatic playback recovery ${recovery.attempts}/3 at ${retryPosition}ms")
                if(recovery.attempts!=1 || refreshPlaybackUrl || !retryPlaybackInPlace()) {
                    playEpisode(episodeIndex,retryPosition,retryAutoplay,recovering=true)
                }
            }
        }
    }
    /**
     * After the three quick attempts, keep restarting in the background instead of
     * showing the failure panel. A long cooldown avoids a tight retry loop while a
     * dead CDN edge or a briefly broken upstream source recovers.
     */
    private val silentRetryRunnable=Runnable {
        retryPending=false
        if(foreground && screen=="player" && playError && autoRecovery && !sleepStopped) {
            if(recommendationFeedSwitching || !networkAvailable()) scheduleRecovery()
            else {
                recovery.reset()
                android.util.Log.i("HongguoTV","Silent playback restart cycle at ${retryPosition}ms")
                playEpisode(episodeIndex,retryPosition,retryAutoplay,recovering=true)
            }
        }
    }
    private lateinit var root: FrameLayout
    private var generation=0
    private var exitArmed=false
    private val disarmExit=Runnable { exitArmed=false }
    private var screen="catalog"
    private var tab=0
    private var watchHistorySignature=""
    private var page=1
    private var query=""
    private var catalog=emptyList<Series>()
    private var hasMore=false
    private var catalogFocus=""
    private data class CatalogState(val page: Int,val items: List<Series>,val hasMore: Boolean,val ranking: ComicRanking?)
    private var ranking: ComicRanking?=null
    private var rankRefresh: View?=null
    private val tabState=mutableMapOf<Int,CatalogState>()
    private val tabFocus=mutableMapOf<Int,String>()
    private val nav=mutableListOf<View>()
    private val rankButtons=mutableMapOf<RankBoard,View>()
    private var historyManage: View?=null
    private var tvQuery=""
    private var tvSuggests=emptyList<String>()
    private var tvSuggestList: LinearLayout?=null
    private var tvSuggestTitle: TextView?=null
    private var tvQueryView: EditText?=null
    private var tvSearchButton: TextView?=null
    private var tvSuggestJob: java.util.concurrent.Future<*>?=null
    private var tvSuggestTicket=0
    private val tvSuggestDebounce=Runnable { fetchTvSuggests() }
    private var tvMiddleColumn: LinearLayout?=null
    private var tvRightColumn: LinearLayout?=null
    private var tvHistoryFlow: FlowLayout?=null
    private var tvHistoryTitle: TextView?=null
    private var tvResultPanel: LinearLayout?=null
    private var tvResultTitle: TextView?=null
    private var tvResultList: LinearLayout?=null
    private var tvResultQuery=""
    /** Search-page scroll containers, tracked so the back key can snap them to the top. */
    private var tvSuggestScroll: ScrollView?=null
    private var tvHistoryScroll: ScrollView?=null
    private var tvResultScroll: ScrollView?=null
    /** Clear-history icon focus-chain anchor on the search page. */
    private var tvClearHistory: View?=null
    /** Set by switchRankBoard: after the new board loads, focus stays on that board's button. */
    private var rankFocusBoard: RankBoard?=null
    /** Session-level fetch cache (TTL 10 min): switching tabs/boards re-renders the cached
     *  list instead of re-fetching; the manual refresh buttons clear the entry first. */
    private val catalogCache=linkedMapOf<String,Pair<Long,CatalogState>>()
    private var homeFetchedAt=0L
    private val catalogTtlMs=10*60*1000L
    private fun cacheKeyFor(requestTab: Int,board: RankBoard?=null): String?=when {
        requestTab==1 -> if(themeSlug.isBlank()) "short" else "theme:short:${themeSlug}"
        requestTab==2 -> if(themeSlug.isBlank()) "comic" else "theme:comic:${themeSlug}"
        requestTab==3 -> if(themeSlug.isBlank()) "ai" else "theme:ai:${themeSlug}"
        requestTab==5 -> "rank:${(board ?: library.rankBoard).storedValue}"
        else -> null
    }
    private fun catalogCacheKey(): String?=if(collection!=null) null else cacheKeyFor(tab)
    private fun invalidateCatalogCache() { catalogCacheKey()?.let { catalogCache.remove(it) }; homeFetchedAt=0 }
    private var detail: Detail?=null
    private var episodeIndex=0
    private var episodeSection=0
    private var synopsisExpanded=false
    private var renderDetailSeries: ((List<RelatedWork>)->Unit)?=null
    private var player: ExoPlayer?=null
    private var video: RemoteVideo?=null
    private var playbackReady=false
    private var firstFrameWatchdog: Runnable?=null
    private var playbackSpinner: View?=null
    private var pausedForLifecycle=false
    private lateinit var hud: LinearLayout
    private lateinit var playbackTitle: TextView
    private lateinit var playbackSynopsis: TextView
    private lateinit var playbackText: TextView
    private lateinit var episodeBadge: TextView
    private lateinit var playbackPosition: TextView
    private lateinit var playbackDuration: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var controls: LinearLayout
    private var panel=false
    private val autoHidePlaybackControls: Runnable=object: Runnable {
        override fun run() {
            if(!playbackControlsMayAutoHide()) return
            if(playerSidebar!=null || speedDialog?.isShowing==true || tvTools.showing || !hasWindowFocus()) {
                main.postDelayed(autoHidePlaybackControls,PLAYER_CONTROLS_AUTO_HIDE_MS)
                return
            }
            android.util.Log.i("HongguoTV","Playback controls auto-hidden")
            hidePlaybackOverlay()
        }
    }
    private var transportPlay: ImageView?=null
    private var sleepButton: TextView?=null
    private var speedDialog: android.app.Dialog?=null
    private var rightHoldRunnable: Runnable?=null
    /** RIGHT hold: tap seeks +10s, hold plays 2x until release; survives episode switches. */
    private val rightHold=RightHold()
    /** Quiet top-centre text for the fast-forward hint; replaces the opaque system Toast. */
    private var speedHint: TextView?=null
    private val hideSpeedHint=Runnable { fadeOutSpeedHint() }
    private var pendingSeek: Long?=null
    private var playError=false
    private var lastSaved=0L
    /** 2026-12-18 (v1.1.58): 5 s cadence for the watch records on 首页 and 历史. */
    private var lastWatchRecordsRefresh=0L
    /** Progress text per history card, refreshed in place so focus/scroll never move. */
    private val progressBadges=mutableMapOf<String,TextView>()
    private var quality=""
    private val tick=object: Runnable {
        override fun run() {
            if(!foreground || isDestroyed) return
            if(::cloudAccount.isInitialized) {
                if(library.isLoaded) {
                    if(isWatchingHistorySurface()) {
                        cloudAccount.syncIfStale(WATCH_HISTORY_REFRESH_MS)
                        refreshWatchHistoryIfChanged()
                    } else {
                        cloudAccount.syncIfStale()
                    }
                } else {
                    cloudAccount.syncIfStale()
                }
                cloudAccount.syncReservationsIfStale()
            }
            if(screen=="player") {
                if(sleepTimer.poll()) stopForSleep()
                pollSkip()
                if(panel && hud.visibility==View.VISIBLE) updatePlaybackText()
                if(recommendationFeedMode) prefetchRecommendationFeedStream() else prefetchAhead()
                danmakuOverlay?.let { overlay ->
                    val p=player
                    if(p!=null && playbackReady && !playError) {
                        danmakuPlayheadMs=p.currentPosition
                        overlay.update(p.currentPosition,p.playbackParameters.speed,p.isPlaying)
                    }
                }
                val playing=player
                if(!capabilityConfirmedForAttempt && playbackReady && !playError && playing?.isPlaying==true &&
                    playing.currentPosition>=15_000) {
                    capabilityConfirmedForAttempt=true
                    val track=currentTrack
                    if(track!=null) CodecCapabilities.confirmPlayable(track.fourcc,track.width,track.height)
                    else currentTier?.let { CodecCapabilities.confirmPlayable(it.codec,it.width,it.height) }
                }
                val now=android.os.SystemClock.elapsedRealtime()
                if(recoveryStableSince>0L) {
                    if(playbackReady && !playError && playing?.isPlaying==true) {
                        if(now-recoveryStableSince>=20_000L) {
                            recovery.reset()
                            autoQualityFallbacks=0
                            recoveryStableSince=0L
                            android.util.Log.i("HongguoTV","Playback stable after recovery; retry budget reset")
                        }
                    } else {
                        recoveryStableSince=0L
                    }
                }
                if(player?.isPlaying==true && now-lastSaved>5000) { saveProgress(); lastSaved=now }
            }
            val now2=android.os.SystemClock.elapsedRealtime()
            if(now2-lastWatchRecordsRefresh>=WATCH_RECORDS_REFRESH_MS) {
                lastWatchRecordsRefresh=now2
                refreshWatchRecords()
            }
            main.postDelayed(this,1000)
        }
    }
    private val seekRunnable=Runnable { pendingSeek?.let { player?.seekTo(it) }; pendingSeek=null }
    private fun dp(value: Number)=(value.toFloat()*resources.displayMetrics.density).toInt()
    private fun widthDp()=resources.displayMetrics.widthPixels/resources.displayMetrics.density
    private fun lp(w: Int=LinearLayout.LayoutParams.MATCH_PARENT,h: Int=LinearLayout.LayoutParams.WRAP_CONTENT)=LinearLayout.LayoutParams(w,h)
    private fun rounded(color: Int,border: Int=Color.TRANSPARENT)=TvStyle.shape(this,color,border,18)
    private fun text(value: String,size: Float=16f,color: Int=white)=TextView(this).apply {
        text=value; textSize=size; setTextColor(color); includeFontPadding=false
        typeface=TvStyle.typeface(false); letterSpacing=.005f; setLineSpacing(0f,1.08f)
    }
    private fun column()=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL }
    private fun row()=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL }
    private fun focusInside(container: View?): Boolean {
        var view=currentFocus
        while(view!=null) {
            if(view===container) return true
            view=view.parent as? View
        }
        return false
    }
    private fun clearPlayerChannelFocus() {
        playerChannelButtons.forEach { if(it.hasFocus()) it.clearFocus() }
    }
    private fun setPlayerChannelFocusable(enabled: Boolean) {
        playerChannelButtons.forEach {
            it.isFocusable=enabled
            it.isFocusableInTouchMode=enabled
            if(!enabled && it.hasFocus()) it.clearFocus()
        }
    }
    private fun focusStyle(view: View,selected: Boolean=false) {
        view.id=View.generateViewId(); view.isFocusable=true; view.isFocusableInTouchMode=true
        fun paint(focused: Boolean) {
            if(view is TextView) TvStyle.paintChip(view,focused,selected)
            else view.background=TvStyle.card(this,focused)
        }
        paint(false); view.setOnFocusChangeListener { _,focused ->
            paint(focused)
            if(focused) {
                selectionPreview?.blank()
                if(screen=="detail" && view.tag=="detail-episode-nav") {
                    lastEpisodeNavFocusId=view.id
                    currentReviewPanel?.upTargetId=view.id
                }
            }
        }
    }
    private var lastEpisodeNavFocusId: Int=View.NO_ID
    private fun button(label: String,selected: Boolean=false,onClick: ()->Unit): TextView = text(label,14.5f).apply {
        gravity=Gravity.CENTER; setPadding(dp(14),dp(7),dp(14),dp(7)); minHeight=dp(TvStyle.CONTROL_REGULAR)
        focusStyle(this,selected); setOnClickListener { onClick() }
    }
    private fun compactButton(label: String,selected: Boolean=false,onClick: ()->Unit): TextView =
        button(label,selected,onClick).apply {
            textSize=13f; setPadding(dp(12),dp(5),dp(12),dp(5)); minHeight=dp(TvStyle.CONTROL_COMPACT)
        }
    private fun tvQueryBackground(focused: Boolean)=TvStyle.shape(
        this,
        if(focused) TvStyle.raised else TvStyle.surface,
        if(focused) Color.WHITE else if(tvQuery.isNotBlank()) TvStyle.accent else TvStyle.outline,
        12,
    )
    private fun addButton(parent: LinearLayout,label: String,selected: Boolean=false,onClick: ()->Unit): TextView {
        val view=button(label,selected,onClick); parent.addView(view,lp().apply { width=LinearLayout.LayoutParams.WRAP_CONTENT; rightMargin=dp(8) }); return view
    }
    private fun sectionHeader(title: String,subtitle: String?=null): LinearLayout {
        val header=column().apply { setPadding(dp(2),0,dp(2),dp(5)) }
        header.addView(text(title,24f).apply { typeface=TvStyle.titleTypeface(); letterSpacing=(-.02f) })
        if(!subtitle.isNullOrBlank()) header.addView(text(subtitle,11f,muted).apply { setPadding(0,dp(2),0,0) })
        return header
    }
    private fun accentRule(height: Int=18)=View(this).apply { background=TvStyle.shape(this@MainActivity,TvStyle.accent,Color.TRANSPARENT,3) }
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.decorView.systemUiVisibility=View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        library=Library(this); artwork=ArtworkLoader(this); tvTools=TvTools(this); root=FrameLayout(this).apply { background=TvStyle.pageBackground(this@MainActivity) }; setContentView(root)
        // Decoder capability probe + learned runtime failures (upstream 2026-11-14 port).
        // TV boxes over-report AVC sizes; the log line makes a TV screenshot diagnostic.
        CodecCapabilities.init(this); CodecCapabilities.logDeviceCapabilities()
        cloudAccount=AccountController(this,library) { remote ->
            // Cloud resume: mirror the account checkpoint into local progress, then the
            // detail page's resume path picks it up (episode + position) automatically.
            library.save(WatchProgress(remote.series,remote.episodeId,remote.episodeIndex,remote.position,remote.duration,false,remote.updatedAt))
            openDetail(remote.series,resume=true)
        }
        // Two-way sync: cloud-side changes (phone watch/favorite) must re-render the
        // local shelves; TV-side favorite toggles mirror to the account immediately.
        cloudAccount.onHistoryChanged={
            accountButton?.text="红果账号  ·  ${cloudAccount.accountLabel}"
            refreshWatchHistoryIfChanged(force=true)
        }
        updater=AppUpdater(this) { foreground && library.isLoaded && screen=="catalog" && !tvTools.showing && !cloudAccount.showing }
        connectivity=getSystemService(ConnectivityManager::class.java)
        runCatching { connectivity.registerDefaultNetworkCallback(networkCallback); networkRegistered=true }
        favoriteMonitor=FavoriteMonitor(library,repository) { refreshFavoriteLabels() }
        mediaSession=TvMediaSession(this,{ if(foreground && screen=="player") requestPlayback(true) },{ if(foreground && screen=="player") requestPlayback(false) },{ position -> if(foreground && screen=="player") seekTo(position) },{ direction -> skipEpisode(direction,android.os.SystemClock.uptimeMillis()) },{ if(foreground && screen=="player") returnToDetail() })
        base()
        loadLibrary()
    }
    private fun showLibraryError(problem: Throwable) {
        val body=base(); error(body,problem) { base(); loadLibrary() }
    }
    private fun loadLibrary() {
        libraryLoadError=null
        library.        loadAsync(onFailure={ problem ->
            if(!isDestroyed) { libraryLoadError=problem; if(foreground) showLibraryError(problem) }
        }) {
            // App start: the first screen is the home tab with focus on the top nav "首页".
            if(!isDestroyed && foreground) {
                showCatalog(load=true,focusNav=true); favoriteMonitor.check()
                scheduleAiSeriesWarm(300L)
            }
        }
    }
    /**
     * Warm the tabs that used to show a full-screen spinner. This never touches the
     * current request lane, never blocks first paint, and stores the same page-1 cache
     * that a tab read consumes.
     */
    private fun prefetchCatalogSilently() {
        scheduleAiSeriesWarm(0L)
        if(catalogPrefetchJob?.isDone==false) return
        val epoch=++catalogPrefetchEpoch
        catalogPrefetchJob=catalogPrefetchWorker.submit {
            val types=listOf(ContentType.SHORT,ContentType.COMIC,ContentType.AI)
            for(type in types) {
                if(Thread.currentThread().isInterrupted) return@submit
                val themes=runCatching { repository.themes(type) }.getOrNull() ?: continue
                main.post {
                    if(epoch==catalogPrefetchEpoch && foreground) themesByType[type]=themes
                }
            }
            if(Thread.currentThread().isInterrupted) return@submit
            val board=library.rankBoard
            runCatching { repository.ranking(board,1) }.getOrNull()?.let { page ->
                val cached=CatalogState(1,page.items,page.hasMore,page.ranking)
                main.post {
                    if(epoch!=catalogPrefetchEpoch || isDestroyed) return@post
                    catalogCache["rank:${board.storedValue}"]=System.currentTimeMillis() to cached
                }
            }
        }
    }
    private fun cancelCatalogPrefetch() {
        catalogPrefetchEpoch++
        catalogPrefetchJob?.cancel(true)
        catalogPrefetchJob=null
    }
    private fun scheduleAiSeriesWarm(delayMs: Long) {
        aiSeriesWarmRunnable?.let { main.removeCallbacks(it) }
        val task=Runnable {
            aiSeriesWarmRunnable=null
            warmAiSeriesSilently()
        }
        aiSeriesWarmRunnable=task
        if(delayMs<=0L) main.post(task) else main.postDelayed(task,delayMs)
    }
    private fun clearAiSeriesWarm() {
        aiSeriesWarmRunnable?.let { main.removeCallbacks(it) }
        aiSeriesWarmRunnable=null
        aiSeriesWarmEpoch++
        aiSeriesWarmWaitingSession=-1
        aiSeriesWarmScope?.cancel(); aiSeriesWarmScope=null
        aiSeriesWarmJob?.cancel(true); aiSeriesWarmJob=null
        aiSeriesWarm?.firstStream?.let { stream ->
            stream.opened.close()
            closeTransport(stream.http)
        }
        aiSeriesWarm=null
    }
    private fun warmAiSeriesSilently() {
        if(isDestroyed || !foreground || screen!="catalog" || recommendationFeedMode) return
        if(connectivity.isActiveNetworkMetered || !networkAvailable()) return
        if(aiSeriesWarmJob?.isDone==false) return
        val now=android.os.SystemClock.elapsedRealtime()
        val existing=aiSeriesWarm
        if(existing!=null && existing.page!=null && existing.firstStream!=null &&
            now-existing.warmedAt<AI_SERIES_WARM_STREAM_TTL_MS) return
        clearAiSeriesWarm()
        val hiddenIds=library.hidden()
        val portraitIds=library.portraitIds()
        val filterPortrait=library.filterPortrait
        val history=library.history()
        val progressById=history.associateBy { it.series.id }
        val historySeen=RecommendationRanking.fromHistory(history)
        val watchedSeen=RecommendationSeen(historySeen.ids + library.watchedIds(), historySeen.families)
        val epoch=++aiSeriesWarmEpoch
        val warm=AiSeriesWarmup(epoch)
        val scope=RequestScope()
        aiSeriesWarm=warm
        aiSeriesWarmScope=scope
        aiSeriesWarmJob=recommendationWorker.submit {
            var opened: OpenedStream?=null
            var http: okhttp3.OkHttpClient?=null
            try {
                val page=scope.run { aiSeriesCatalog.page(1) }
                warm.page=page
                warm.pageAt=android.os.SystemClock.elapsedRealtime()
                val handedOff=java.util.concurrent.CountDownLatch(1)
                var consumed=false
                main.post {
                    val waiting=aiSeriesWarmWaitingSession==recommendationFeedSession &&
                        recommendationFeedMode && feedTab==TAB_AI_SERIES && recommendationFeedPage==0
                    if(waiting && aiSeriesWarm===warm) {
                        consumed=true
                        aiSeriesWarmWaitingSession=-1
                        aiSeriesWarm=null; aiSeriesWarmJob=null; aiSeriesWarmScope=null
                        applyRecommendationFeedPage(recommendationFeedSession,1,page)
                    }
                    handedOff.countDown()
                }
                handedOff.await(2,java.util.concurrent.TimeUnit.SECONDS)
                if(consumed || Thread.currentThread().isInterrupted || epoch!=aiSeriesWarmEpoch) return@submit
                val candidates=page.items.filterNot {
                    it.id in hiddenIds || (filterPortrait && (it.landscape==false || it.id in portraitIds))
                }
                val gate=RecommendationHistoryGate()
                val unseen=gate.unseen(candidates,watchedSeen)
                val queue=RecommendationQueue()
                val ordered=queue.offer(if(unseen.isNotEmpty()) unseen else gate.release(),watchedSeen)
                val first=ordered.firstOrNull()
                if(first==null) {
                    warm.warmedAt=android.os.SystemClock.elapsedRealtime()
                    warm.done=true
                    return@submit
                }
                warm.firstItem=first
                val data=scope.run { recommendationDetail(first) }
                warm.firstDetail=data
                main.post { if(!isDestroyed) library.cacheDetail(data) }
                if(Thread.currentThread().isInterrupted || epoch!=aiSeriesWarmEpoch) return@submit
                val saved=progressById[data.series.id]
                val target=ResumePlayback.target(data.episodes,saved?.episodeId,saved?.position ?: 0,saved?.completed==true)
                val episodeId=data.episodes[target.index]
                val key=prefetchKey(episodeId,1080)
                val client=okhttp3.OkHttpClient.Builder()
                    .connectTimeout(5,java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(8,java.util.concurrent.TimeUnit.SECONDS)
                    .callTimeout(18,java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                http=client
                opened=scope.run {
                    openStream(client,ContentRepository(client),episodeId,1080,data.contentType,
                        supportsTier={ CodecCapabilities.supports(it) },
                        metadataAhead=data.episodes.drop(target.index+1).take(2),
                        speculative=true,
                        supportsTrack={ it==null || CodecCapabilities.supports(it) },
                        learnedFailure={ CodecCapabilities.learnedFailure(it) },
                        seriesId=data.series.id)
                }
                val ready=opened
                if(ready==null || ready.blockedByRecommendationOrientation(filterPortrait) || ready.info.isFallback) {
                    ready?.close(); opened=null
                    closeTransport(client); http=null
                    warm.warmedAt=android.os.SystemClock.elapsedRealtime()
                    warm.done=true
                    return@submit
                }
                opened=null; http=null
                val prepared=PreparedEpisode(ready,client)
                val attached=main.post {
                    if(!isDestroyed && foreground && screen=="catalog" && !recommendationFeedMode &&
                        aiSeriesWarm===warm && epoch==aiSeriesWarmEpoch) {
                        warm.firstKey=key
                        warm.firstStream=prepared
                        warm.warmedAt=android.os.SystemClock.elapsedRealtime()
                        warm.done=true
                        aiSeriesWarmJob=null; aiSeriesWarmScope=null
                        android.util.Log.i(
                            "HongguoTV",
                            "AiSeries warm ready series=${first.id} key=$key quality=${ready.info.quality} " +
                                "items=${page.items.size}",
                        )
                        recommendationWarmWorker.submit {
                            if(!isDestroyed && !Thread.currentThread().isInterrupted) {
                                runCatching { warmPrefetch(ready.video,distant=false) }
                            }
                        }
                    } else {
                        ready.close(); closeTransport(client)
                    }
                }
                if(!attached) { ready.close(); closeTransport(client) }
            } catch(problem: Exception) {
                opened?.close(); http?.let(::closeTransport)
                main.post {
                    val waiting=aiSeriesWarmWaitingSession==recommendationFeedSession &&
                        recommendationFeedMode && feedTab==TAB_AI_SERIES && recommendationFeedPage==0
                    if(aiSeriesWarm===warm) {
                        warm.done=true
                        aiSeriesWarmJob=null; aiSeriesWarmScope=null
                        if(warm.page==null) aiSeriesWarm=null
                    }
                    if(waiting) {
                        aiSeriesWarmWaitingSession=-1
                        handleRecommendationFeedPageError(recommendationFeedSession,problem)
                    }
                }
            }
        }
    }
    private fun base(title: String?=null): LinearLayout {
        root.removeAllViews(); root.background=TvStyle.backdrop()
        loadingOverlay=null
        val container=column(); val horizontal=navInsetHorizontal(); val vertical=navInsetTop()
        container.setPadding(horizontal,vertical,horizontal,vertical); root.addView(container,FrameLayout.LayoutParams(-1,-1))
        if(title!=null) {
            val heading=row().apply { setPadding(0,0,0,dp(9)) }
            heading.addView(text(title,28f).apply {
                typeface=TvStyle.titleTypeface(); letterSpacing=(-.02f); gravity=Gravity.CENTER_VERTICAL
            },lp(0,dp(40)).apply { weight=1f })
            container.addView(heading)
        }
        return container
    }
    /**
     * The channel bar's insets, shared by the catalog page and the feed/player overlay
     * bar. The overlay used to hard-code 24dp/16dp while the catalog page used these
     * screen-relative insets, so the whole tab row jumped ~19px left, ~9px down and
     * stretched wider the moment a feed channel (推荐 / 系列剧) took over the screen.
     */
    private fun navInsetHorizontal(): Int = dp(widthDp()*.035f)
    private fun navInsetTop(): Int = (resources.displayMetrics.heightPixels*.022f).toInt()
    private fun overlayChannelNavLayout(): FrameLayout.LayoutParams {
        val side=navInsetHorizontal()
        return FrameLayout.LayoutParams(-1,dp(42),Gravity.TOP).apply { setMargins(side,navInsetTop(),side,0) }
    }
    private fun loadCover(view: ImageView,url: String) {
        var ancestor: View?=view
        var focused=false
        while(ancestor!=null && ancestor!==root) {
            if(ancestor.isFocused) { focused=true; break }
            ancestor=ancestor.parent as? View
        }
        artwork.load(view,url,if(focused) ArtworkLoader.PRIORITY_FOCUSED else ArtworkLoader.PRIORITY_VISIBLE)
    }
    private fun cancelWork() {
        deferredWork?.discard?.invoke(); deferredWork=null
        workScope?.cancel(); workScope=null
        workJob?.cancel(true); workJob=null
        (io as? java.util.concurrent.ThreadPoolExecutor)?.purge()
    }
    private fun invalidatePage(cancelArtwork: Boolean=true) {
        renderDetailSeries=null
        detailRetryRunnable?.let { main.removeCallbacks(it) }; detailRetryRunnable=null
        generation++; cancelWork()
        if(cancelArtwork) artwork.cancelPage()
        loadingMore=false
    }
    private fun releaseCatalogViews() {
        if(discardHomePosition) discardHomePosition=false
        else homeScreen?.let { homePosition=it.capturePosition() }
        catalogScroll?.let { scrollPositions[catalogPageKey]=it.scrollY }
        catalogBody=null; gridList=null; gridScroll=null; gridCards.clear(); gridFlatIndex.clear(); gridLoadingRow=null
        homeScreen=null; selectionPreview=null; catalogScroll=null; settingsScroll=null
        nav.clear(); rankButtons.clear()
        historyManage=null; rankRefresh=null; favoriteBadges.clear(); progressBadges.clear()
        favoriteCheck=null; tabRefresh=null; accountButton=null
        themeButtons.clear(); themeScroll=null
        catalogCards.clear(); cardImages.clear(); progressBadges.clear()
        tvSuggestList=null; tvSuggestTitle=null; tvQueryView=null; tvSearchButton=null
        tvSuggestScroll=null; tvHistoryScroll=null; tvResultScroll=null; tvClearHistory=null
        tvMiddleColumn=null; tvRightColumn=null; tvHistoryFlow=null; tvHistoryTitle=null; tvResultPanel=null; tvResultTitle=null; tvResultList=null
        main.removeCallbacks(tvSuggestDebounce); tvSuggestJob?.cancel(true); tvSuggestJob=null; tvSuggestTicket++
    }
    private fun <T> work(action: ()->T,done: (T)->Unit,failed: (Throwable)->Unit) {
        cancelWork()
        val ticket=generation; val scope=RequestScope(); workScope=scope
        workJob=io.submit {
            try {
                val result=scope.run(action)
                main.post {
                    val discard={ (result as? java.io.Closeable)?.close(); Unit }
                    if(isDestroyed || generation!=ticket || workScope!==scope) discard()
                    else if(foreground) done(result)
                    else { deferredWork?.discard?.invoke(); deferredWork=DeferredUi({ done(result) },discard) }
                }
            } catch(e: Exception) {
                main.post {
                    if(!isDestroyed && generation==ticket && workScope===scope) {
                        if(foreground) failed(e) else deferredWork=DeferredUi({ failed(e) })
                    }
                }
            }
        }
    }
    private fun showLoading() {
        if(isFinishing || isDestroyed) return
        loadingOverlay?.let { root.removeView(it) }
        val overlay=TvLoadingUi.overlay(this)
        root.addView(overlay,FrameLayout.LayoutParams(-1,-1))
        loadingOverlay=overlay; overlay.requestFocus()
    }
    private fun hideLoading() {
        loadingOverlay?.let { root.removeView(it) }
        loadingOverlay=null
    }
    /** Invisible page marker: infinite scroll fetches without interrupting the grid. */
    private fun inlineLoading(): View = View(this).apply {
        visibility=View.GONE; layoutParams=lp(-1,0)
    }
    private fun message(parent: LinearLayout,label: String,loading: Boolean=false) {
        val panel=column().apply {
            setPadding(dp(24),dp(18),dp(24),dp(18)); background=TvStyle.panel(this@MainActivity,22)
            gravity=Gravity.CENTER_HORIZONTAL
        }
        if(loading) panel.addView(TvLoadingUi.inline(this,label))
        else panel.addView(text(label,16f,muted).apply { gravity=Gravity.CENTER; setLineSpacing(0f,1.2f) },lp(-1,-2))
        parent.addView(panel,lp(-1,-2).apply { topMargin=dp(14); bottomMargin=dp(10) })
    }
    private fun error(parent: LinearLayout,problem: Throwable,retry: ()->Unit) {
        hideLoading()
        val panel=column().apply {
            setPadding(dp(24),dp(20),dp(24),dp(18)); background=TvStyle.panel(this@MainActivity,22)
        }
        panel.addView(text("暂时无法加载",21f).apply { typeface=TvStyle.typeface(true) })
        panel.addView(text("请检查网络连接后重试。",14f,muted).apply { setPadding(0,dp(7),0,dp(10)) })
        val detail=if(problem is java.net.UnknownHostException) "无法连接内容网站" else if(problem is java.net.SocketTimeoutException) "连接超时" else problem.message.orEmpty().replace(Regex("https?://\\S+"),"[地址]").take(160)
        panel.addView(text(detail,12f,Color.argb(190,152,152,157)))
        val retryButton=addButton(panel,"重试",onClick=retry)
        retryButton.requestFocus()
        parent.addView(panel,lp(-1,-2).apply { topMargin=dp(14) })
    }
    /** Theme list for the current content type: session cache first, then repository. */
    private fun themesFor(type: ContentType): List<Theme> {
        themesByType[type]?.let { return it }
        // This is called while the catalog layout is built on the UI thread. The old
        // synchronous repository.themes() could block for the HTTP retry budget (45s)
        // and make a tab look frozen. Use a disk/session cache or the built-in strip;
        // the dedicated startup worker refreshes the live list silently.
        val themes=repository.cachedThemes(type) ?: repository.fallbackThemes(type)
        themesByType[type]=themes
        return themes
    }
    private fun switchTheme(slug: String) {
        if(themeSlug==slug || (tab!=1 && tab!=2 && tab!=3)) return
        // Focus-landing switch: defer the rebuild one frame so the focus transfer to the
        // new theme button settles first (same as switchRankBoard's direct-switch path);
        // rebuilding synchronously inside onFocusChange would detach the just-focused
        // button before the focus move commits, and Android hands focus back to the nav.
        // themeFocusSlug restores focus onto that button after the rebuild.
        if(!rebuildingGrid && themeButtons[slug]?.hasFocus()==true) {
            themeSlug=slug
            themeFocusSlug=slug
            tabState.remove(tab); tabFocus.remove(tab)
            page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""
            main.post { if((tab==1 || tab==2 || tab==3) && themeSlug==slug && screen=="catalog") showCatalog(load=true) }
            return
        }
        themeSlug=slug
        themeFocusSlug=slug
        tabState.remove(tab); tabFocus.remove(tab)
        rebuildingGrid=true
        try {
            releaseCatalogViews()
            page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""
            showCatalog(load=true)
        } finally { rebuildingGrid=false }
    }
    private fun switchRankBoard(board: RankBoard) {
        // Focus-landing switch: defer the rebuild one frame so the focus transfer to the
        // new board button settles first; the rebuild then restores focus onto that
        // button via rankFocusBoard. No visible flicker back to the old board.
        // showCatalog's session cache decides whether the board re-fetches (TTL 10 min)
        // or re-renders instantly from the cached list.
        if(!rebuildingGrid && rankButtons[board]?.hasFocus()==true) {
            library.rankBoard=board
            rankFocusBoard=board
            tabState.remove(5); tabFocus.remove(5)
            page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""
            main.post { if(tab==5 && library.rankBoard==board && screen=="catalog") showCatalog(load=true,focusType=true) }
            return
        }
        library.rankBoard=board
        rankFocusBoard=board
        tabState.remove(5); tabFocus.remove(5)
        rebuildingGrid=true
        try {
            releaseCatalogViews()
            page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""
            showCatalog(load=true)
        } finally { rebuildingGrid=false }
    }
    /** Leaving a channel from the player/feed must tear down playback, not just swap views. */
    private fun prepareForChannelSwitch() {
        if(screen=="player") {
            sleepTimer.cancel(); sleepStopped=false
            saveProgress(); library.flush(); invalidatePage(); releasePlayer()
            panel=false; detail=null; directPlayback=false
        }
        if(tab==TAB_RECOMMEND || tab==TAB_AI_SERIES || recommendationFeedMode || screen=="feed") {
            recommendationFeedMode=false; recommendationFeedLoading=false
            recommendationReturnToPreview=false
            cancelRecommendationFeedJobs()
            recommendationFeedItems=emptyList(); recommendationFeedIndex=-1
            recommendationFeedPage=0; recommendationFeedHasMore=false
            recommendationFeedDetails.clear()
            detail=null; directPlayback=false
        }
    }
    private fun openChannelTab(index: Int) {
        if(index==tab) { refreshCurrentChannel(); return }
        switchTab(index)
        nav.firstOrNull { it.tag=="nav:$index" || it.tag=="channel:$index" }?.requestFocus()
    }
    /** Preview uses a deliberately non-standard D-pad map: left/right cycles the top tabs. */
    private fun switchPreviewChannel(direction: Int) {
        val tabs=listOf(0,TAB_AI_SERIES,TAB_RECOMMEND,1,2,3,4,5,6,7,8,9)
        val current=tabs.indexOf(tab)
        if(current<0) return
        val target=(current+direction).coerceIn(0,tabs.lastIndex)
        if(target!=current) openChannelTab(tabs[target])
    }
    private fun switchTab(next: Int) {
        if(next==tab) { refreshCurrentChannel(); return }
        prepareForChannelSwitch()
        leaveCollection(); homeResetDone=false; discardHomePosition=false
        tabState[tab]=CatalogState(page,catalog,hasMore,ranking); tabFocus[tab]=catalogFocus
        // Theme selection is per-tab: remember the leaving tab's theme, restore the entering one.
        if(tab==1 || tab==2 || tab==3) tabTheme[tab]=themeSlug
        tab=next; val saved=tabState[next]; page=saved?.page ?: 1; catalog=filterItems(saved?.items ?: emptyList()); hasMore=saved?.hasMore ?: false; ranking=saved?.ranking; catalogFocus=tabFocus[next].orEmpty()
        if(next==1 || next==2 || next==3) themeSlug=tabTheme[next].orEmpty()
        // Theme selection belongs to tabs 1/2/3 only. Leaving them used to keep the old
        // slug alive, so another tab whose content type matches (the AI series page
        // answers ContentType.AI) rendered the previous theme's snapshot as its own
        // placeholder — and kept it on screen when its own fetch failed.
        else themeSlug=""
        // Entering the search tab always starts fresh: keep history, drop query and results.
        if(next==4) { tvQuery=""; tvSuggests=emptyList(); tvResultQuery=""; catalog=emptyList(); hasMore=false; query="" }
        // Focus arrived on another nav button (D-pad left/right): the page switches under
        // it, focus stays on that nav button. focusNav keeps the grid from stealing focus.
        if(navSwitchFocus) { navSwitchFocus=false; showCatalog(load=(next!=4 && catalog.isEmpty() && !localCatalog()),focusNav=true) }
        else showCatalog(load=(next!=4 && next!=9 && !localCatalog() && catalog.isEmpty()))
    }
    /**
     * 2026-12-18 (v1.1.58): pressing the channel button that is ALREADY selected refreshes
     * that channel instead of doing nothing. Every refresh drops the 10-minute session
     * cache first, otherwise showCatalog would replay the cached list and the press would
     * look dead again. Focus stays on the nav button so the next D-pad press behaves the
     * same as before.
     */
    private fun refreshCurrentChannel() {
        if(!foreground || isDestroyed) return
        // 2026-12-18 (v1.1.58): openChannelTab() skips prepareForChannelSwitch() when the
        // pressed channel is already selected, so a refresh pressed while a normal drama is
        // playing would swap the grid in underneath a live player. Tear the player down
        // first, exactly like switching channels does. The feed branch needs no extra
        // teardown: enterRecommendationFeed() already releases the player itself.
        if(screen=="player" && tab!=TAB_RECOMMEND && tab!=TAB_AI_SERIES && !recommendationFeedMode) {
            sleepTimer.cancel(); sleepStopped=false
            saveProgress(); library.flush(); invalidatePage(); releasePlayer()
            panel=false; detail=null; directPlayback=false
        }
        when {
            // The feed rebuilds its queue and refetches page 1; the persisted shown-list
            // keeps the rows the user already saw out of the new batch.
            tab==TAB_RECOMMEND || tab==TAB_AI_SERIES || recommendationFeedMode || screen=="feed" -> {
                android.util.Log.i("HongguoTV","Channel refreshed tab=$tab screen=$screen feed=true")
                enterRecommendationFeed(fresh=true)
            }
            // (the series channel is a feed now, so it is handled above)
            // Settings has no fetched content: nothing to refresh.
            tab==9 -> return
            // Search: a refresh clears the query and its results, same as re-entering it.
            tab==4 -> {
                android.util.Log.i("HongguoTV","Channel refreshed tab=$tab screen=$screen feed=false")
                tvQuery=""; tvSuggests=emptyList(); tvResultQuery=""; catalog=emptyList(); hasMore=false; query=""
                catalogFocus=""
                showCatalog(focusNav=true)
            }
            else -> {
                android.util.Log.i("HongguoTV","Channel refreshed tab=$tab screen=$screen feed=false")
                val fromCollection=collection!=null
                leaveCollection()
                page=1; catalog=emptyList(); hasMore=false; ranking=null; catalogFocus=""
                tabState.remove(tab); tabFocus.remove(tab)
                invalidateCatalogCache()
                // Local shelves (favorites / history / reservations) are re-read from the
                // library; the remote tabs are refetched from page 1.
                showCatalog(load=!fromCollection && !localCatalog(),focusNav=true)
            }
        }
        nav.firstOrNull { it.tag?.toString()=="nav:$tab" || it.tag?.toString()=="channel:$tab" }?.requestFocus()
    }
    private fun leaveCollection() {
        if(collection==null) return
        collection=null
        collectionReturn?.let { page=it.page; catalog=filterItems(it.items); hasMore=it.hasMore; ranking=it.ranking }
        catalogFocus=collectionFocus; collectionReturn=null
    }
    private fun showCollection(kind: String) {
        collectionReturn=CatalogState(page,catalog,hasMore,ranking); collectionFocus=catalogFocus
        collection=kind; page=1; catalogFocus=""; showCatalog()
    }
    private fun localCatalog()=tab==6 || tab==7 || tab==8 || collection!=null
    /** Home's "接着看", the History tab, and the full resume collection are the
     *  watching-history surfaces. Other tabs keep the normal sync cadence. */
    private fun isWatchingHistorySurface(): Boolean =
        screen=="catalog" && (tab==7 || collection=="resume" || (tab==0 && page==1 && collection==null))
    private fun watchHistorySignature(rows: List<WatchProgress>, watched: Set<String>): String = buildString {
        rows.forEach { row ->
            append(row.series.id).append(':')
            append(row.episodeId).append(':')
            append(row.episodeIndex).append(':')
            append(row.position).append(':')
            append(row.duration).append(':')
            append(row.completed).append(':')
            append(row.updatedAt).append(':')
            append(row.series.id in watched).append(';')
        }
    }
    private fun currentWatchHistorySignature(): String {
        val rows=library.history()
        val watched=rows.mapNotNull { row -> row.series.id.takeIf { library.watched(it) } }.toSet()
        return watchHistorySignature(rows,watched)
    }
    private fun refreshWatchHistoryIfChanged(force: Boolean=false) {
        if(!library.isLoaded || screen!="catalog") return
        val signature=currentWatchHistorySignature()
        if(!force && signature==watchHistorySignature) return
        watchHistorySignature=signature
        refreshLibraryCards("",false)
    }
    /**
     * Content filter for every catalog surface. Portrait rows are dropped only when the
     * row's orientation is known and vertical (the website payloads carry no orientation
     * field, so unknown must stay visible); theme rows are dropped by keyword when the
     * theme filter is on. Both switches live in settings and default to off.
     */
    private fun filterItems(items: List<Series>, applyThemeFilter: Boolean=true): List<Series> {
        val filterThemes=applyThemeFilter && library.filterThemes
        // Both switches off: no probe verdict can change what is visible, so keep the
        // list untouched (this is the hot path on every grid render).
        if(!library.filterPortrait && !filterThemes) return items
        return ContentFilter.apply(items.map { series ->
            // A playback probe already settled this series' orientation: the list
            // payload had no field, so apply the verified verdict to the row.
            if(series.landscape==null && series.id in library.portraitIds()) series.copy(landscape=false) else series
        }, library.filterPortrait, filterThemes)
    }
    private fun filterPage(page: CatalogPage, applyThemeFilter: Boolean=true): CatalogPage =
        page.copy(items=filterItems(page.items,applyThemeFilter))
    /**
     * Re-apply the filter after a settings toggle. Every list surface reads its rows
     * through [filterItems]/[filterPage], so dropping the session caches and
     * re-rendering is enough: the next fetch and the current view both go through it.
     */
    private fun applyContentFilterChange() {
        catalogCache.clear(); homeFetchedAt=0
        homeShort=filterItems(homeShort); homeComic=filterItems(homeComic); homeAi=filterItems(homeAi)
        catalog=filterItems(catalog)
        showCatalog()
    }
    private fun localItems(): List<Series> = filterItems(when(collection) {
        "later" -> library.later()
        "updates" -> library.favorites().filter { (library.favoriteUpdate(it.id)?.added ?: 0)>0 }
        "resume" -> library.history().filterNot { library.watched(it.series.id) }.map { it.series }
        else -> if(tab==6) library.favorites() else if(tab==8) cloudAccount.reservationsAllSeries() else library.history().map { it.series }
    })
    /** Channel name for the feed's user-facing copy. */
    private fun feedLabel(): String = if(feedTab==TAB_AI_SERIES) "系列剧" else "推荐"
    /**
     * One page of the channel that owns the current feed session.
     *
     * The series channel proves every row itself (AI + landscape + an official season
     * sibling), so its page already carries the de-duplication and the badge; the
     * recommendation channel is the interleaved public catalog.
     */
    private fun loadFeedPage(page: Int): CatalogPage =
        if(feedTab==TAB_AI_SERIES) aiSeriesCatalog.page(page) else repository.recommendations(page)
    private fun cancelRecommendationFeedJobs() {
        recommendationFeedSession++
        aiSeriesWarmWaitingSession=-1
        recommendationNavigation=RecommendationNavigation()
        recommendationFeedPendingDirection=0
        playbackSpinner?.visibility=View.GONE
        recommendationFeedPageJob?.cancel(true); recommendationFeedPageJob=null
        recommendationFeedDetailJobs.values.forEach { it.cancel(true) }
        recommendationFeedDetailJobs.clear(); recommendationFeedDetailTokens.clear()
        recommendationFeedDetailToken++
        cancelRecommendationSeasonProbe()
        recommendationSeasonCounts.clear()
        cancelRecommendationStreamPrefetch()
        cancelRecommendationForeground()
        recommendationRetries.clear(); detailRetries.clear()
    }
    private fun cancelRecommendationSeasonProbe() {
        recommendationSeasonScope?.cancel(); recommendationSeasonScope=null
        recommendationSeasonJob?.cancel(true); recommendationSeasonJob=null
    }
    private fun rememberRecommendationFeedDetail(data: Detail) {
        recommendationFeedDetails.remove(data.series.id)
        recommendationFeedDetails[data.series.id]=data
        while(recommendationFeedDetails.size>VIDEO_CACHE_LIMIT) recommendationFeedDetails.remove(recommendationFeedDetails.keys.first())
    }
    /** Immediate feed shell: black video surface plus channel tabs, never the old grid. */
    private fun showRecommendationFeedLoading() {
        screen="feed"
        recommendationFeedLoading=true
        root.removeAllViews(); root.setBackgroundColor(Color.BLACK)
        nav.clear()
        val bar=buildOverlayChannelNav(feedTab,nav,switchOnFocus=true,onSelect=::openChannelTab)
        root.addView(bar,overlayChannelNavLayout())
        nav.firstOrNull { it.tag=="channel:$feedTab" }?.requestFocus()
    }
    private fun showRecommendationFeedError(problem: Throwable) {
        screen="feed"
        recommendationFeedLoading=false
        root.removeAllViews(); root.background=TvStyle.backdrop()
        nav.clear()
        val bar=buildOverlayChannelNav(feedTab,nav,switchOnFocus=true,onSelect=::openChannelTab)
        root.addView(bar,overlayChannelNavLayout())
        val panel=column().apply {
            setPadding(dp(28),dp(24),dp(28),dp(22)); background=TvStyle.panel(this@MainActivity,22)
            gravity=Gravity.CENTER_HORIZONTAL
        }
        panel.addView(text("${feedLabel()}视频加载失败",22f).apply { typeface=TvStyle.titleTypeface() })
        val detail=problem.message.orEmpty().replace(Regex("https?://\\S+"),"[地址]").take(160)
        panel.addView(text(detail.ifBlank { "请检查网络后重试。" },13f,muted).apply {
            setPadding(0,dp(8),0,dp(14)); gravity=Gravity.CENTER
        })
        val actions=row()
        val continueSearch=recommendationFeedIndex<0 && recommendationFeedPage>0 && recommendationFeedHasMore
        val retry=addButton(actions,if(continueSearch) "继续查找" else "重试") {
            if(continueSearch) {
                recommendationPagesWithoutFresh=0
                showRecommendationFeedLoading()
                loadNextRecommendationFeedPage()
            } else enterRecommendationFeed()
        }
        panel.addView(actions)
        root.addView(panel,FrameLayout.LayoutParams(dp(560),-2,Gravity.CENTER))
        retry.requestFocus()
    }
    private fun enterRecommendationFeed(fresh: Boolean=false) {
        // The feed session is shared by both channels, so it must learn which one owns
        // it from the tab — never from a stale value left by the other channel.
        feedTab=tab
        val warm=if(!fresh && feedTab==TAB_AI_SERIES) aiSeriesWarm else null
        if(fresh && feedTab==TAB_AI_SERIES) clearAiSeriesWarm()
        recommendationFeedMode=false
        recommendationReturnToPreview=false
        cancelRecommendationFeedJobs()
        recommendationFeedItems=emptyList(); recommendationFeedIndex=-1
        recommendationFeedPage=0; recommendationFeedHasMore=true
        recommendationFrontier=-1; recommendationKeyTime=0L
        recommendationPagesWithoutFresh=0
        recommendationPagesWithoutUnseen=0
        recommendationHistoryGate=RecommendationHistoryGate()
        recommendationFeedDetails.clear()
        recommendationQuality=1080
        sleepTimer.cancel(); sleepStopped=false
        saveProgress(); invalidatePage(); releasePlayer(); releaseCatalogViews()
        // 2026-12-19: the history exclusion is per visit and falls back to the watched
        // rows once the catalog is exhausted, so the tab can never be starved empty.
        // The series channel must NOT read or write the recommendation channel's
        // persisted window: its rows are already de-duplicated per batch by the
        // catalog, and sharing the window would hide a series from the other channel
        // (and vice versa) for seven days.
        recommendationQueue=if(feedTab==TAB_AI_SERIES) RecommendationQueue() else RecommendationQueue(library.shownRecommendations)
        recommendationFeedMode=true
        // 2026-12-18: a new feed session must not inherit the long prefetch cooldown
        // a previous session earned (up to 300s), which left the first switches cold.
        prefetchBackoff.reset()
        prefetchNextAt=0L
        standbyNextAt=0L
        standbyDisabled=false
        standbyFailures=0
        // 2026-12-18 (v1.1.58): a new feed session must not inherit a previous session's
        // parked-preview failure; previewReuseEnabled otherwise had no reset path at all.
        previewReuseEnabled=true
        initialCatalogPending=false; restoreStoppedPage=false; pendingDetail=null
        directPlayback=false; detail=null
        if(warm!=null) {
            val now=android.os.SystemClock.elapsedRealtime()
            val warmPage=warm.page
            if(warmPage!=null && now-warm.pageAt<AI_SERIES_WARM_PAGE_TTL_MS) {
                val warmDetail=warm.firstDetail
                val warmItem=warm.firstItem
                val warmKey=warm.firstKey
                val warmStream=warm.firstStream
                val streamFresh=warmStream!=null && now-warm.warmedAt<AI_SERIES_WARM_STREAM_TTL_MS
                warm.firstStream=null
                aiSeriesWarmEpoch++
                aiSeriesWarmScope?.cancel(); aiSeriesWarmScope=null
                aiSeriesWarmJob?.cancel(true); aiSeriesWarmJob=null
                aiSeriesWarm=null
                if(warmDetail!=null) rememberRecommendationFeedDetail(warmDetail)
                if(warmStream!=null) {
                    if(streamFresh && warmKey!=null) cachePreparedStream(warmKey,warmStream)
                    else { warmStream.opened.close(); closeTransport(warmStream.http) }
                }
                showRecommendationFeedLoading()
                android.util.Log.i(
                    "HongguoTV",
                    "AiSeries warm hit items=${warmPage.items.size} detail=${warmDetail!=null} " +
                        "stream=${streamFresh && warmKey!=null} series=${warmItem?.id.orEmpty()}",
                )
                applyRecommendationFeedPage(recommendationFeedSession,1,warmPage)
                return
            }
            if(warmPage==null && !warm.done && aiSeriesWarmJob?.isDone==false) {
                aiSeriesWarmWaitingSession=recommendationFeedSession
                showRecommendationFeedLoading()
                android.util.Log.i("HongguoTV","AiSeries warm joined in-flight page=1")
                return
            }
            clearAiSeriesWarm()
        }
        showRecommendationFeedLoading()
        loadNextRecommendationFeedPage()
    }

    private fun loadNextRecommendationFeedPage() {
        if(!recommendationFeedMode || !recommendationFeedHasMore || recommendationFeedPageJob!=null) return
        val session=recommendationFeedSession
        val nextPage=recommendationFeedPage+1
        recommendationFeedPageJob=io.submit {
            try {
                val page=loadFeedPage(nextPage)
                main.post {
                    if(session!=recommendationFeedSession || (!recommendationFeedMode && !recommendationReturnToPreview)) return@post
                    recommendationFeedPageJob=null
                    applyRecommendationFeedPage(session,nextPage,page)
                }
            } catch(problem: Exception) {
                main.post {
                    if(session!=recommendationFeedSession || (!recommendationFeedMode && !recommendationReturnToPreview)) return@post
                    recommendationFeedPageJob=null
                    handleRecommendationFeedPageError(session,problem)
                }
            }
        }
    }
    private fun applyRecommendationFeedPage(session: Int,nextPage: Int,page: CatalogPage) {
        if(session!=recommendationFeedSession || (!recommendationFeedMode && !recommendationReturnToPreview)) return
        recommendationFeedPage=nextPage
        recommendationFeedHasMore=page.hasMore && nextPage<100
        val historySeen=RecommendationRanking.fromHistory(library.history())
        val watchedSeen=RecommendationSeen(
            historySeen.ids + library.watchedIds(),
            historySeen.families,
        )
        val candidates=page.items.filterNot {
            it.id in library.hidden() ||
                (library.filterPortrait && (it.landscape==false || it.id in library.portraitIds()))
        }
        val unseen=recommendationHistoryGate.unseen(candidates,watchedSeen)
        val watchedDropped=candidates.size-unseen.size
        recommendationPagesWithoutUnseen=if(unseen.isEmpty()) recommendationPagesWithoutUnseen+1 else 0
        val catalogExhausted=!recommendationFeedHasMore ||
            recommendationPagesWithoutUnseen>=RECOMMENDATION_DRY_PAGE_LIMIT
        val fallback=if(unseen.isEmpty() && catalogExhausted)
            recommendationHistoryGate.release() else emptyList()
        val fresh=recommendationQueue.offer(unseen + fallback,watchedSeen)
        recommendationPagesWithoutFresh=if(fresh.isEmpty()) recommendationPagesWithoutFresh+1 else 0
        val starting=recommendationFeedIndex<0 && !recommendationFeedSwitching
        val direction=recommendationFeedPendingDirection
        val waiting=starting || direction!=0
        val reachedLimit=!starting && recommendationPagesWithoutFresh>=RECOMMENDATION_PAGE_LOOKAHEAD
        recommendationFeedItems+=fresh
        android.util.Log.i(
            "HongguoTV",
            "Recommendation page=$nextPage raw=${page.items.size} fresh=${fresh.size} " +
                "novel=${recommendationQueue.lastNovelCount} watchedDropped=$watchedDropped " +
                "historyFallback=${fallback.size} dryPages=$recommendationPagesWithoutUnseen",
        )
        if(fresh.isEmpty() && (waiting || recommendationFeedItems.lastIndex-recommendationFeedIndex<VIDEO_CACHE_LIMIT/2) &&
            recommendationFeedHasMore && !reachedLimit && recommendationPagesWithoutFresh<RECOMMENDATION_DRY_PAGE_LIMIT) {
            loadNextRecommendationFeedPage()
            return
        }
        recommendationFeedPendingDirection=0
        if(waiting) recommendationPagesWithoutFresh=0
        when {
            starting && recommendationFeedItems.isNotEmpty() -> playRecommendationFeedItem(0)
            starting -> showRecommendationFeedError(java.io.IOException("暂时没有可播放的${feedLabel()}，请稍后刷新"))
            direction!=0 && fresh.isNotEmpty() -> {
                val queued=recommendationNavigation.pending
                val target=queued?.index ?: (recommendationFeedIndex+1)
                playRecommendationFeedItem(
                    target.coerceAtMost(recommendationFeedItems.lastIndex),
                    queued?.keyTime ?: 0L,
                )
            }
            direction!=0 -> {
                recommendationNavigation.clear()
                playbackSpinner?.visibility=View.GONE
                val message=if(recommendationFeedHasMore) "暂时没有新的${feedLabel()}，再按下键继续查找" else "没有更多${feedLabel()}了"
                Toast.makeText(this@MainActivity,message,Toast.LENGTH_SHORT).show()
            }
            fresh.isNotEmpty() -> prefetchRecommendationFeedWindow()
        }
    }
    private fun handleRecommendationFeedPageError(session: Int,problem: Exception) {
        if(session!=recommendationFeedSession || (!recommendationFeedMode && !recommendationReturnToPreview)) return
        if(recommendationFeedPendingDirection!=0) recommendationNavigation.clear()
        recommendationFeedPendingDirection=0
        val starting=recommendationFeedIndex<0 && !recommendationFeedSwitching
        if(starting) {
            showRecommendationFeedError(problem)
        } else if(recommendationFeedMode) {
            playbackSpinner?.visibility=View.GONE
            Toast.makeText(this@MainActivity,"加载更多${feedLabel()}失败，请稍后重试",Toast.LENGTH_SHORT).show()
        }
    }
    private fun maybeLoadNextRecommendationFeedPage(index: Int) {
        if(!recommendationFeedMode || !recommendationFeedHasMore) return
        if(index>=recommendationFeedItems.lastIndex-VIDEO_CACHE_LIMIT/2) loadNextRecommendationFeedPage()
    }
    private fun cancelRecommendationSelection() {
        recommendationNavigation.clear()
        recommendationFeedPendingDirection=0
        playbackSpinner?.visibility=View.GONE
    }
    /** Drop only the FOREGROUND resolve owned by one stream key; neighbours keep running. */
    private fun cancelRecommendationForeground(key: String) {
        recommendationForegroundEpochs[key]=(recommendationForegroundEpochs[key] ?: 0)+1
        recommendationForegroundScopes.remove(key)?.cancel()
        recommendationForegroundJobs.remove(key)?.cancel(true)
    }
    private fun cancelRecommendationForeground() {
        // 2026-12-18: the epoch map must KEEP the bumps. Clearing it let a cancelled
        // resolve that started at epoch 0 match the map again and deliver a stale stream.
        val owned=(recommendationForegroundEpochs.keys + recommendationForegroundScopes.keys +
            recommendationForegroundJobs.keys).toList()
        owned.forEach { cancelRecommendationForeground(it) }
    }
    private fun playRecommendationFeedItem(index: Int,keyTime: Long=0L) {
        if(!recommendationFeedMode) return
        val item=recommendationFeedItems.getOrNull(index) ?: return
        cancelPreviewCommitGate()
        cancelRecommendationSelection()
        val request=recommendationNavigation.select(index,keyTime)
        if(screen=="player") hidePlaybackOverlay()
        clearPlayerChannelFocus()
        maybeLoadNextRecommendationFeedPage(index)
        if(index>=recommendationFrontier && !connectivity.isActiveNetworkMetered && networkAvailable()) {
            for(ahead in index+1..index+2) {
                if(recommendationFeedDetailJobs.size>=2) break
                prefetchRecommendationFeedItem(ahead)
            }
        }
        val cached=cachedRecommendationDetail(item)
        val key=recommendationStreamKey(index)
        // 2026-12-18: only a row whose stream we already own may cancel the in-flight
        // background read. An unknown key (detail not cached yet) used to cancel every
        // prefetch, so the very press that needed it paid a cold resolve again.
        // 2026-12-18 (S621 measured): cancelling EVERY background read here delivered
        // null to every pending handoff, so the press that needed the prefetch most
        // destroyed it (keyMs 2926-4328). A press only ever drops its OWN stale read.
        if(key!=null && key !in preparedEpisodes && key !in pendingRecommendations) cancelRecommendationStreamForKey(key)
        android.util.Log.i("HongguoTV","Recommendation requested index=$index cached=${key in preparedEpisodes}")
        if(cached!=null) {
            checkRecommendationStream(cached,index)
            return
        }
        if(item.id in recommendationFeedDetailJobs) return
        // 2026-12-18: a press back to a row whose metadata is already resolving must
        // ride that read instead of starting a second one; the callback re-targets the
        // live pending request.
        if("detail:${item.id}" in recommendationForegroundJobs) return
        // 2026-12-18 (S621 measured): this detail read shared the single global work()
        // slot, so a second press cancelled the first press's read - and invalidatePage()
        // cancelled it again inside playEpisode. A press now owns one slot per stream key
        // on its own pool and can never drop a neighbour's read.
        val detailKey="detail:${item.id}"
        val epoch=recommendationForegroundEpochs[detailKey] ?: 0
        val scope=RequestScope()
        recommendationForegroundScopes[detailKey]=scope
        val jobRef=arrayOfNulls<java.util.concurrent.Future<*>>(1)
        val job=recommendationForegroundWorker.submit {
            try {
                val data=scope.run { recommendationDetail(item) }
                main.post {
                    releaseRecommendationForegroundSlot(detailKey,scope,jobRef[0])
                    if(isDestroyed || !recommendationFeedMode ||
                        epoch!=(recommendationForegroundEpochs[detailKey] ?: 0)) return@post
                    // The read is metadata: keep it even when this press already lost the
                    // race, so an UP press back to this row hits the cache instead of
                    // paying a second round trip.
                    library.cacheDetail(data)
                    rememberRecommendationFeedDetail(data)
                    val current=recommendationNavigation.pending ?: return@post
                    if(recommendationFeedItems.getOrNull(current.index)?.id!=item.id) return@post
                    if(!foreground) return@post
                    checkRecommendationStream(data,current.index)
                }
            } catch(problem: Exception) {
                main.post {
                    releaseRecommendationForegroundSlot(detailKey,scope,jobRef[0])
                    if(isDestroyed || !recommendationFeedMode || !foreground ||
                        epoch!=(recommendationForegroundEpochs[detailKey] ?: 0)) return@post
                    val current=recommendationNavigation.pending ?: return@post
                    if(recommendationFeedItems.getOrNull(current.index)?.id!=item.id) return@post
                    skipUnavailableRecommendation(current.index,problem)
                }
            }
        }
        jobRef[0]=job
        recommendationForegroundJobs[detailKey]=job
    }
    /** Only the owner may free its slot; a newer read for the same key already replaced it. */
    private fun releaseRecommendationForegroundSlot(
        key: String,
        scope: RequestScope,
        job: java.util.concurrent.Future<*>?,
    ) {
        if(recommendationForegroundScopes[key]===scope) recommendationForegroundScopes.remove(key)
        if(recommendationForegroundJobs[key]===job) recommendationForegroundJobs.remove(key)
    }
    private fun recommendationDetail(item: Series): Detail {
        val type=item.contentType ?: ContentType.SHORT
        val data=library.cachedDetail(item.id)?.takeIf { it.contentType==type } ?: repository.detail(item,type)
        if(data.episodes.isEmpty()) throw java.io.IOException("推荐没有可播放的集数")
        // The season count was proven by the series catalog on the feed row; the detail
        // fetch builds a fresh Series and would drop it, so carry it across.
        return data.copy(series=data.series.copy(contentType=type, seasons=item.seasons))
    }
    /**
     * A cached snapshot only counts when it still matches the feed row: the series
     * channel's season count rides the row, so a snapshot cached before this row
     * carried it must not answer with the old (zero) count.
     */
    private fun cachedRecommendationDetail(item: Series): Detail? =
        recommendationFeedDetails[item.id]?.takeIf {
            it.contentType==(item.contentType ?: ContentType.SHORT) && it.series.seasons==item.seasons
        }

    private fun recommendationResumeTarget(data: Detail): ResumeTarget {
        val progress=library.progress(data.series.id)
        return ResumePlayback.target(data.episodes,progress?.episodeId,progress?.position ?: 0,progress?.completed==true)
    }
    private fun recommendationStreamKey(index: Int): String? {
        if(index<0) return null
        val item=recommendationFeedItems.getOrNull(index) ?: return null
        val data=cachedRecommendationDetail(item) ?: return null
        val target=recommendationResumeTarget(data)
        return prefetchKey(data.episodes[target.index],recommendationQuality)
    }
    private fun cancelRecommendationStreamPrefetch() {
        // 2026-12-18: bumping only the keys that already own an epoch left a read that
        // started moments ago (no epoch entry yet) alive, so its late result was still
        // cached after a full cancel. Invalidate every key that owns any state.
        val owned=(recommendationStreamKeyEpochs.keys + recommendationStreamKeysInFlight + pendingRecommendations.keys).toList()
        owned.forEach { bumpRecommendationStreamEpoch(it) }
        recommendationStreamScopes.values.forEach { it.cancel() }
        recommendationStreamScopes.clear()
        recommendationStreamJobs.values.forEach { it.cancel(true) }
        recommendationStreamJobs.clear()
        recommendationStreamKeysInFlight.clear()
        val pending=pendingRecommendations.values.toList()
        pendingRecommendations.clear()
        if(pending.isNotEmpty()) main.post { pending.forEach { it.deliver(null) } }
    }
    /**
     * 2026-12-18: a COLD press may only drop its OWN stale background read. Cancelling
     * every read here delivered null to every pending handoff, so the press that needed
     * the prefetch most destroyed it and the next press paid a full cold resolve.
     */
    private fun cancelRecommendationStreamForKey(key: String) {
        bumpRecommendationStreamEpoch(key)
        recommendationStreamScopes.remove(key)?.cancel()
        recommendationStreamJobs.remove(key)?.cancel(true)
        recommendationStreamKeysInFlight-=key
        val pending=pendingRecommendations.remove(key) ?: return
        main.post { pending.deliver(null) }
    }
    private fun bumpRecommendationStreamEpoch(key: String) {
        recommendationStreamKeyEpochs[key]=(recommendationStreamKeyEpochs[key] ?: 0)+1
    }
    private fun skipUnavailableRecommendation(index: Int,problem: Throwable) {
        skipRecommendation(index,problem.javaClass.simpleName,background=false)
    }

    private fun OpenedStream.blockedByRecommendationOrientation(filterPortrait: Boolean): Boolean =
        ContentFilter.blocksRecommendationOrientation(
            filterPortrait,track?.width ?: 0,track?.height ?: 0,info.width,info.height,
        )

    private fun skipPortrait(index: Int,opened: OpenedStream,background: Boolean) {
        if(ContentFilter.recommendationLandscape(opened.track?.width ?: 0,opened.track?.height ?: 0,
                opened.info.width,opened.info.height)==false) {
            recommendationFeedItems.getOrNull(index)?.let { library.markPortrait(it.id) }
        }
        skipRecommendation(index,"orientation",background)
    }
    private fun skipRecommendation(index: Int,reason: String,background: Boolean) {
        val row=recommendationFeedItems.getOrNull(index) ?: return
        val pendingAtRemoved=recommendationNavigation.pending?.takeIf { it.index==index }
        android.util.Log.i("HongguoTV","Recommendation skipped item=${row.id} reason=$reason background=$background")
        // 2026-12-18: a row the feed had to drop must never come back on a later page.
        // The blacklist was lost in the list rewrite and the same drama reappeared.
        // 2026-12-18: persist the exclusion, otherwise it only lived in memory and the
        // same drama was offered again after re-entering the tab.
        // The persisted exclusion belongs to the recommendation channel only; the
        // series channel's own batch de-duplication already keeps a dropped row out.
        if(feedTab!=TAB_AI_SERIES) library.saveShownRecommendations(recommendationQueue.markUnavailable(row))
        else recommendationQueue.markUnavailable(row)
        recommendationFeedDetails.remove(row.id)
        detailRetries.remove(row.id)
        val backwards=index<recommendationFeedIndex
        if(index<=recommendationFeedIndex) recommendationFeedIndex--
        if(index<=recommendationFrontier) recommendationFrontier--
        // A removed row shifts every later index; keep a queued request on its own row.
        recommendationNavigation.removeAt(index)
        recommendationFeedItems=recommendationFeedItems.toMutableList().apply { removeAt(index) }
        if(background) {
            // The background preload can reject the exact row the viewer just requested.
            // removeAt(index) keeps a pending request at `index`, which now points at the
            // following row; without re-driving it that row is silently skipped until the
            // next key press. Reuse the original key time so latency stays measurable.
            if(pendingAtRemoved!=null && recommendationFeedMode && screen=="player") {
                val next=index.coerceAtMost(recommendationFeedItems.lastIndex)
                if(next>=0) {
                    android.util.Log.i(
                        "HongguoTV",
                        "Recommendation pending row replaced index=$next removed=${row.id}",
                    )
                    playRecommendationFeedItem(next,pendingAtRemoved.keyTime)
                } else {
                    cancelRecommendationSelection()
                    prefetchRecommendationFeedWindow()
                }
            } else {
                prefetchRecommendationFeedWindow()
            }
            return
        }
        recommendationNavigation.clear()
        playbackSpinner?.visibility=View.GONE
        val next=if(backwards) index-1 else index
        when {
            next in recommendationFeedItems.indices -> playRecommendationFeedItem(next)
            backwards -> Toast.makeText(this,"已经是第一条${feedLabel()}",Toast.LENGTH_SHORT).show()
            recommendationFeedHasMore -> {
                if(recommendationFeedIndex>=0) {
                    recommendationNavigation.select(recommendationFeedItems.size)
                    recommendationFeedPendingDirection=1
                }
                loadNextRecommendationFeedPage()
            }
            recommendationFeedIndex<0 -> showRecommendationFeedError(java.io.IOException("暂时没有可播放的${feedLabel()}"))
            else -> Toast.makeText(this,"没有更多可播放的${feedLabel()}了",Toast.LENGTH_SHORT).show()
        }
    }

    private fun checkRecommendationStream(data: Detail,index: Int) {
        val target=recommendationResumeTarget(data)
        val episode=data.episodes[target.index]
        val quality=recommendationQuality
        val key=prefetchKey(episode,quality)
        // 2026-12-18: this function used to return when no press was pending, which also
        // blocked the claim callback from caching a late stream. It may now run without a
        // press, but it must then never START playback and never start a foreground resolve:
        // the background reader owns that case.
        val requested=recommendationNavigation.pending!=null
        // 2026-12-18: the pending claim is keyed by stream key, so a press back onto a
        // row whose read is already running rides that read instead of starting a second
        // one. EpisodeHandoff.claim() throws when a receiver already exists.
        val prepared=preparedEpisodes[key]
        if(prepared!=null) {
            if(!requested) return
            if(!prepared.opened.blockedByRecommendationOrientation(library.filterPortrait)) {
                beginRecommendationFeedPlayback(data,index)
            } else {
                preparedEpisodes.remove(key)
                prepared.opened.close()
                closeTransport(prepared.http)
                skipPortrait(index,prepared.opened,background=false)
            }
            return
        }
        val pending=pendingRecommendations[key]
        if(pending!=null) {
            // A second claim on the same handoff throws, so an already-claimed read is
            // simply waited on: its callback re-drives whatever the user wants now.
            if(key in claimedRecommendationKeys) return
            claimedRecommendationKeys+=key
            pending.claim { result ->
                // 2026-12-18 (S621 measured): the claimed flag used to be cleared on a LATER
                // main turn, so the recursion below hit the guard above and returned: the
                // press that claimed an in-flight background read cached the stream and
                // never started playback. hg_b1 rows 3 and 4 logged "Cached prepared stream"
                // and produced no Preview frame at all - the key press did nothing.
                claimedRecommendationKeys-=key
                if(pendingRecommendations[key]===pending) pendingRecommendations.remove(key)
                if(result!=null) {
                    // 2026-12-18: a stream whose read finished after the press was superseded
                    // is still worth keeping - the user may press UP back onto this row, and
                    // the row is still inside the feed. Only a portrait/360p-fallback stream
                    // is thrown away, exactly like the unclaimed background path.
                    val usable=recommendationFeedMode &&
                        !result.opened.blockedByRecommendationOrientation(library.filterPortrait) &&
                        !result.opened.info.isFallback
                    if(usable) cachePreparedStream(key,result)
                    else {
                        result.opened.close(); closeTransport(result.http)
                        android.util.Log.i(
                            "HongguoTV",
                            "Recommendation claimed stream dropped key=$key quality=${result.opened.info.quality}",
                        )
                    }
                }
                // Re-drive the row the user is waiting on NOW. The press that claimed this
                // read may have been superseded while it was resolving; the old code compared
                // against the captured request and closed the stream, leaving the newer press
                // with nothing to play ("切换没反应").
                val current=recommendationNavigation.pending ?: return@claim
                if(!recommendationFeedMode) return@claim
                val currentItem=recommendationFeedItems.getOrNull(current.index) ?: return@claim
                val currentData=cachedRecommendationDetail(currentItem) ?: return@claim
                checkRecommendationStream(currentData,current.index)
            }
            return
        }
        // A claim whose read is already gone can never call back; drop the stale flag so it
        // cannot lock this row out of the foreground resolve below.
        claimedRecommendationKeys-=key
        if(!requested) return
        if(key in recommendationForegroundJobs) return
        // 2026-12-18 (S621 measured): this FOREGROUND resolve shared the single global
        // work() slot, so a rapid second press killed the resolve that was about to cache
        // the stream an UP press needed, and invalidatePage() killed it again inside
        // playEpisode. A press now owns one slot per stream key on its own pool; nothing
        // on the switch path can cancel a neighbour's read.
        val epoch=recommendationForegroundEpochs[key] ?: 0
        val scope=RequestScope()
        recommendationForegroundScopes[key]=scope
        val jobRef=arrayOfNulls<java.util.concurrent.Future<*>>(1)
        val job=recommendationForegroundWorker.submit {
            try {
                val opened=scope.run {
                    openStream(repository.http,repository,episode,quality,data.contentType,
                        supportsTier={ CodecCapabilities.supports(it) },
                        metadataAhead=data.episodes.drop(target.index+1).take(2),
                        supportsTrack={ it==null || CodecCapabilities.supports(it) },
                        learnedFailure={ CodecCapabilities.learnedFailure(it) },seriesId=data.series.id)
                        ?: throw java.io.IOException("推荐视频暂时无法解析")
                }
                main.post {
                    releaseRecommendationForegroundSlot(key,scope,jobRef[0])
                    if(isDestroyed || !recommendationFeedMode ||
                        epoch!=(recommendationForegroundEpochs[key] ?: 0)) { opened.close(); return@post }
                    val current=recommendationNavigation.pending
                    if(!foreground || current==null) { opened.close(); return@post }
                    if(opened.blockedByRecommendationOrientation(library.filterPortrait)) {
                        opened.close()
                        skipPortrait(current.index,opened,background=false)
                        return@post
                    }
                    // 2026-12-18: a stream that arrived after its press was superseded is
                    // still worth keeping - the user may press UP back onto this row.
                    // 2026-12-18 (S621 measured): the 360p website fallback must never enter
                    // the shared cache. Caching it made a later press report cached=true and
                    // silently play 360P (hg_a2: "Cached prepared stream ... channel=web-fallback
                    // quality=360P"), so the whole feed stayed downgraded.
                    if(current.index!=index) {
                        if(opened.info.isFallback) {
                            opened.close()
                            android.util.Log.i(
                                "HongguoTV",
                                "Recommendation foreground fallback dropped key=$key quality=${opened.info.quality}",
                            )
                            return@post
                        }
                        cachePreparedStream(key,PreparedEpisode(opened,null))
                        return@post
                    }
                    cachePreparedStream(key,PreparedEpisode(opened,null))
                    beginRecommendationFeedPlayback(data,index)
                }
            } catch(problem: Exception) {
                main.post {
                    releaseRecommendationForegroundSlot(key,scope,jobRef[0])
                    if(isDestroyed || !recommendationFeedMode || !foreground ||
                        epoch!=(recommendationForegroundEpochs[key] ?: 0)) return@post
                    val current=recommendationNavigation.pending ?: return@post
                    if(current.index!=index) return@post
                    skipUnavailableRecommendation(index,problem)
                }
            }
        }
        jobRef[0]=job
        recommendationForegroundJobs[key]=job
    }

    private fun beginRecommendationFeedPlayback(data: Detail,index: Int) {
        if(!recommendationFeedMode) { recommendationNavigation.clear(); return }
        recommendationFeedDetails.remove(data.series.id)
        recommendationFeedLoading=false
        saveProgress(); library.flush()
        detail?.takeIf { it.series.id!=data.series.id }?.let(::rememberRecommendationFeedDetail)
        detail=data
        library.observeFavorite(data.series.id,data.episodes.size,System.currentTimeMillis(),acknowledge=true)
        val target=recommendationResumeTarget(data)
        // 2026-12-18: the press that produced this playback must be measured from the
        // moment the user hit the key, not from the moment the stream was delivered.
        val keyTime=recommendationNavigation.pending?.keyTime ?: 0L
        recommendationFeedIndex=index; recommendationNavigation.clear()
        recommendationKeyTime=keyTime
        recommendationFrontier=maxOf(recommendationFrontier,index)
        playEpisode(target.index,target.position,autoplay=true,saveCurrent=false)
        // After playEpisode: the panel is built by then, and the probe must never sit
        // in front of the first frame.
        startRecommendationSeasonProbe(data)
        maybeLoadNextRecommendationFeedPage(index)
        main.post {
            prefetchRecommendationFeedWindow()
            // 2026-12-18: prefetchRecommendationFeedStream() synchronously builds a
            // standby ExoPlayer + PlayerView in this same main-thread turn, which
            // pushed the first frame behind a full player construction. Let the
            // switch settle first; the first-frame callback re-arms the prefetch.
            main.postDelayed({ if(recommendationFeedMode && screen=="player") prefetchRecommendationFeedStream() }, 400L)
        }
    }
    private fun recommendationWindow()=
        recommendationNavigation.window(recommendationFeedIndex,recommendationFeedItems.size)

    /**
     * 2026-12-18 (S621 measured): the rows a BACKGROUND read may resolve. Only rows
     * AHEAD of the current one: a row already played lost its prepared stream when it
     * was consumed, so it became a candidate again and every pass burned a resolve on
     * a drama nobody was going to see ("speculative miss for 7691184456421362713" for
     * the row at index 0 while the user was at index 3).
     */
    private fun recommendationAhead()=
        recommendationNavigation.ahead(recommendationFeedIndex,recommendationFeedItems.size)

    private fun prefetchRecommendationFeedWindow() {
        if(!recommendationFeedMode || recommendationFeedSwitching || !foreground) return
        val window=recommendationWindow()
        val ahead=recommendationAhead()
        val ids=window.mapTo(mutableSetOf()) { recommendationFeedItems[it].id }
        recommendationFeedDetails.keys.retainAll(ids)
        recommendationSeasonCounts.keys.retainAll(ids)
        detailRetries.keys.retainAll(ids)
        // Keep BOTH directions cached: playEpisode parks the stream we just left so an
        // UP press is a hot handoff too. Only NEW background reads are forward-only.
        val keys=window.mapNotNullTo(mutableSetOf(),::recommendationStreamKey)
        recommendationRetries.keys.retainAll(keys)
        // 2026-12-18: the per-key epoch maps are deliberately NOT pruned here. A bump is
        // what makes a cancelled read's late result invalid, and the cancelled key has
        // already left in-flight/pending - pruning would hand that late result its epoch
        // back. They only grow by one Int per played row, which is bounded by the feed.
        prunePreparedEpisodes(keys)
        val current=player ?: return
        if(!playbackReady) return
        if(connectivity.isActiveNetworkMetered || !networkAvailable()) return
        val now=android.os.SystemClock.elapsedRealtime()
        // 2026-12-18: the recommendation feed owns its own per-key retry map, so the
        // global miss backoff must not gate it. Log evidence: "Background prefetch
        // paused after misses delayMs=300000" left the whole window cold for minutes.
        val extend=current.isPlaying && canSparePlaybackBandwidth(current,PREFETCH_BUFFER_FAR_MS)
        for(index in if(extend) ahead else ahead.take(PREFETCH_NEAR)) {
            if(recommendationFeedDetailJobs.size>=2) break
            if(now>=(detailRetries[recommendationFeedItems[index].id] ?: 0L)) prefetchRecommendationFeedItem(index)
        }
    }
    private fun prefetchRecommendationFeedItem(index: Int) {
        val item=recommendationFeedItems.getOrNull(index) ?: return
        if(detail?.series?.id==item.id || cachedRecommendationDetail(item)!=null ||
            recommendationFeedDetailJobs.containsKey(item.id)) return
        val token=++recommendationFeedDetailToken; val session=recommendationFeedSession
        recommendationFeedDetailTokens[item.id]=token
        recommendationFeedDetailJobs[item.id]=io.submit {
            // Detail snapshots are metadata-only and survive upstream outages; using
            // one here removes a full website+directory round trip from the switch path.
            val fetched=runCatching {
                recommendationDetail(item)
            }
            main.post {
                if(recommendationFeedDetailTokens[item.id]!=token) return@post
                recommendationFeedDetailTokens.remove(item.id)
                recommendationFeedDetailJobs.remove(item.id)
                if(!recommendationFeedMode || session!=recommendationFeedSession) return@post
                val request=recommendationNavigation.pending
                val selected=request!=null && recommendationFeedItems.getOrNull(request.index)?.id==item.id
                if(selected || recommendationWindow().any { recommendationFeedItems[it].id==item.id }) {
                    fetched.onSuccess { data ->
                        rememberRecommendationFeedDetail(data)
                        library.cacheDetail(data)
                        detailRetries.remove(item.id)
                    }.onFailure {
                        detailRetries[item.id]=android.os.SystemClock.elapsedRealtime()+15_000L
                    }
                }
                if(selected) {
                    val resume={ if(recommendationNavigation.pending===request) playRecommendationFeedItem(request.index) }
                    if(foreground) resume() else deferredWork=DeferredUi(resume,{})
                } else prefetchRecommendationFeedStream()
            }
        }
    }
    private fun prefetchRecommendationFeedStream() {
        if(recommendationFeedSwitching) return
        // 2026-12-18: the handoff frame has not been committed yet. Building the next
        // standby player here cost ~300ms of main thread and pushed the visible switch
        // from ~110ms to 515-698ms on S621. The frame-commit callback re-arms this.
        if(previewCommitPending) return
        if(!recommendationFeedMode || screen!="player" || !foreground || playError || sleepStopped) return
        val p=player ?: return
        val now=android.os.SystemClock.elapsedRealtime()
        if(connectivity.isActiveNetworkMetered || !networkAvailable()) return
        promotePreparedRecommendation()
        val window=recommendationAhead()
        val adjacent=window.firstOrNull() ?: return
        upgradeRecommendationWarm()
        prepareRecommendationStandby()
        // The warmed standby above may decode before the current player reports READY.
        // Anything that reads from the network still waits for the visible row.
        if(!playbackReady) return
        val adjacentReady=recommendationStreamKey(adjacent) in preparedEpisodes
        val requiredBase=if(adjacentReady) PREFETCH_RECOMMEND_BUFFER_MS else 1_500L
        // 2026-12-18: right after a hot handoff the player has barely buffered, so the
        // bandwidth gate blocked every background read and the next rapid press was
        // cold again. The adjacent stream is already prepared here; keep preparing the
        // rest of the window instead of returning early.
        if(!adjacentReady && !canSparePlaybackBandwidth(p,requiredBase)) return
        prefetchRecommendationFeedWindow()
        // 2026-12-18 (v1.1.58, S621 measured): one pass used to submit exactly ONE
        // background read and only re-arm itself from that read's finally block. A
        // rapid press sequence outran that serial chain, so rows 14-17 were all
        // "cached=false" and each press paid a 6-7 s foreground resolve. Fill every
        // free resolve slot in this pass instead, nearest row first.
        val freeSlots=(RECOMMENDATION_PARALLEL_READS-recommendationStreamKeysInFlight.size).coerceAtLeast(0)
        if(freeSlots==0) return
        var started=0
        for(nextIndex in window) {
            if(started>=freeSlots) break
            val nextKey=recommendationStreamKey(nextIndex) ?: continue
            if(nextKey in preparedEpisodes || nextKey in recommendationStreamKeysInFlight) continue
            if(now<(recommendationRetries[nextKey] ?: 0L)) continue
            val distant=window.indexOf(nextIndex)>=PREFETCH_NEAR
            // 2026-12-18 (S621 measured): the NEAR row is what the very next press needs, so a
            // leftover cooldown must never gate it. playEpisode already clears prefetchNextAt
            // and standbyNextAt on every switch; only the distant rows keep the cooldown.
            if(distant && now<prefetchNextAt) continue
            if(distant && !canSparePlaybackBandwidth(p,PREFETCH_BUFFER_FAR_MS)) continue
            val item=recommendationFeedItems[nextIndex]
            val data=cachedRecommendationDetail(item) ?: continue
            if(startRecommendationStreamRead(nextIndex,item,data,nextKey,distant)) started++
        }
    }
    /**
     * One BACKGROUND resolve for one feed row. Returns true when a read was submitted.
     * The resolve thread never downloads media bytes - the warm-up is handed to
     * [recommendationWarmWorker] so the slot is free for the next row at once.
     */
    private fun startRecommendationStreamRead(
        nextIndex: Int,
        item: Series,
        data: Detail,
        key: String,
        distant: Boolean,
    ): Boolean {
        val target=recommendationResumeTarget(data)
        val quality=recommendationQuality
        val episodeId=data.episodes[target.index]
        val filterPortrait=library.filterPortrait
        // 2026-12-18: ownership is per key. The old single global epoch made one press
        // invalidate every neighbour's read, so a rapid DOWN destroyed exactly the
        // stream the next press needed.
        val epoch=recommendationStreamKeyEpochs[key] ?: 0
        val scope=RequestScope()
        recommendationStreamScopes[key]=scope
        recommendationStreamKeysInFlight+=key
        val pending=EpisodeHandoff<PreparedEpisode>(key)
        pendingRecommendations[key]=pending
        val jobRef=arrayOfNulls<java.util.concurrent.Future<*>>(1)
        val job=recommendationWorker.submit {
            val http=okhttp3.OkHttpClient.Builder()
                .connectTimeout(5,java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(8,java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(18,java.util.concurrent.TimeUnit.SECONDS)
                .build()
            var opened: OpenedStream?=null
            var succeeded=false
            try {
                val source=ContentRepository(http)
                opened=scope.run {
                    openStream(http,source,episodeId,quality,data.contentType,
                        supportsTier={ CodecCapabilities.supports(it) },
                        metadataAhead=data.episodes.drop(target.index+1).take(2),
                        speculative=true,
                        supportsTrack={ it==null || CodecCapabilities.supports(it) },
                        learnedFailure={ CodecCapabilities.learnedFailure(it) },
                        seriesId=data.series.id)
                        ?: throw java.io.IOException("推荐预加载没有可用清晰度")
                }
                val ready=opened
                opened=null
                succeeded=true
                val scheduled=main.post {
                    if(epoch!=(recommendationStreamKeyEpochs[key] ?: 0) || !recommendationFeedMode || screen!="player") {
                        ready.close(); closeTransport(http)
                        return@post
                    }
                    if(pendingRecommendations[key]===pending) pendingRecommendations.remove(key)
                    val result=PreparedEpisode(ready,http)
                    if(pending.deliver(result)) return@post
                    val currentIndex=recommendationFeedItems.indexOfFirst { it.id==item.id }
                    // 2026-12-18 (S621 measured): a read that finished while the user was
                    // already pressing the next key used to be thrown away, so the press
                    // that landed right after it paid a full cold resolve (keyMs 2926).
                    // The row is still inside the feed, so keep its stream cached.
                    if(currentIndex<0 ||
                        recommendationStreamKey(currentIndex)!=key) {
                        ready.close(); closeTransport(http)
                    } else if(ready.blockedByRecommendationOrientation(library.filterPortrait)) {
                        ready.close(); closeTransport(http)
                        skipPortrait(currentIndex,ready,background=true)
                    } else if(ready.info.isFallback) {
                        // Defense in depth (2026-12-18): a background prefetch must never
                        // cache the 360p website fallback. Caching it made the feed play
                        // 360P silently; the foreground switch retries on the signed HD path.
                        ready.close(); closeTransport(http)
                        android.util.Log.i("HongguoTV","Recommendation preload rejected fallback index=$currentIndex quality=${ready.info.quality}")
                    } else {
                        cachePreparedStream(key,result)
                        recommendationRetries.remove(key)
                        promotePreparedRecommendation()
                        prepareRecommendationStandby()
                        android.util.Log.i("HongguoTV","Prepared recommendation index=$currentIndex cached=${preparedEpisodes.size} " +
                            "channel=${ready.info.channel} quality=${ready.info.quality}")
                    }
                }
                if(!scheduled) { ready.close(); closeTransport(http) }
                else scheduleRecommendationWarm(key,ready,http,scope,distant,filterPortrait)
            } catch(e: Exception) {
                opened?.close(); closeTransport(http)
                android.util.Log.i("HongguoTV","Recommendation preload skipped item=${item.id}",e)
            } finally {
                main.post {
                    recommendationStreamKeysInFlight-=key
                    // 2026-12-18: only the owner may clear its own slot. A newer read for
                    // the same key already replaced the scope; removing blindly cancelled
                    // nothing and dropped the new owner's bookkeeping.
                    if(recommendationStreamScopes[key]===scope) recommendationStreamScopes.remove(key)
                    if(recommendationStreamJobs[key]===jobRef[0]) recommendationStreamJobs.remove(key)
                    if(pendingRecommendations[key]===pending) pendingRecommendations.remove(key)
                    if(epoch!=(recommendationStreamKeyEpochs[key] ?: 0)) return@post
                    if(!succeeded) {
                        recommendationRetries[key]=android.os.SystemClock.elapsedRealtime()+15_000L
                        if(pending.deliver(null)) return@post
                    }
                    if(!distant) prefetchRecommendationFeedStream()
                    else prefetchNextAt=android.os.SystemClock.elapsedRealtime()+PREFETCH_COOLDOWN_MS
                }
            }
        }
        jobRef[0]=job
        recommendationStreamJobs[key]=job
        return true
    }
    /**
     * 2026-12-18 (v1.1.58, S621 measured): the 2 MB warm-up used to run on the resolve
     * thread, so two parallel reads meant two threads downloading for ~8.5 s each at the
     * measured ~240 KB/s and no resolve slot was left for the next row. Warm-up now runs
     * on its own serial worker, nearest row first, and is skipped entirely once the key
     * left the window or the user left the feed.
     */
    private fun scheduleRecommendationWarm(
        key: String,
        ready: OpenedStream,
        http: okhttp3.OkHttpClient?,
        scope: RequestScope,
        distant: Boolean,
        filterPortrait: Boolean,
    ) {
        if(ready.blockedByRecommendationOrientation(filterPortrait)) return
        // A 2 MB background warm-up takes ~8.5 s on the measured ~240 KB/s link.
        // Starting it while the visible episode is still waiting for READY makes the
        // first start and every subsequent switch slower. Keep the resolved stream,
        // and let the READY callback arm the warm-up once playback owns the link.
        if(!playbackReady) return
        // 2026-12-19 (S621 measured): a distant row was warmed to 512 KB and that set
        // warmed=true, so the near-row pass returned early and the prefix never grew to
        // the 2 MB a standby needs. The bytes actually cached decide whether work is left.
        if(ready.video.cachedBytes>=recommendationWarmGoal(ready.video,distant) || key in recommendationWarmKeys) return
        recommendationWarmKeys+=key
        recommendationWarmWorker.execute {
            try {
                scope.run { warmPrefetch(ready.video,distant) }
                android.util.Log.i("HongguoTV","Warmed recommendation key=$key distant=$distant")
            } catch(_: Exception) {
                // A warm-up is best effort; the prepared stream stays usable without it.
            } finally {
                main.post { recommendationWarmKeys-=key }
            }
        }
    }
    private fun recommendationWarmGoal(video: RemoteVideo,distant: Boolean): Long {
        val limit=if(distant) RECOMMENDATION_WARM_BYTES/4 else RECOMMENDATION_WARM_BYTES
        return if(video.total>0) minOf(video.total,limit) else limit
    }
    /**
     * 2026-12-19 (S621 measured): rows that were first resolved as DISTANT only had a
     * 512 KB prefix. By the time one becomes the adjacent row its standby still had to
     * read 524288/786432 from the network (slow read 964-2072 ms) and the press was
     * cold. Upgrade the rows inside the near window to the full prefix before they are
     * needed, nearest first, on the same serial warm worker.
     */
    private fun upgradeRecommendationWarm() {
        if(!recommendationFeedMode || screen!="player" || !foreground) return
        for(index in recommendationAhead().take(PREFETCH_NEAR)) {
            val key=recommendationStreamKey(index) ?: continue
            val opened=preparedEpisodes[key]?.opened ?: continue
            if(opened.video.cachedBytes>=recommendationWarmGoal(opened.video,false)) continue
            scheduleRecommendationWarm(key,opened,null,RequestScope(),false,library.filterPortrait)
        }
    }
    private fun promotePreparedRecommendation() {
        if(recommendationFeedSwitching || recommendationFeedIndex!=recommendationFrontier) return
        val start=recommendationFeedIndex+1
        val ready=firstPreparedRecommendation(start,recommendationFeedItems.size) {
            recommendationStreamKey(it) in preparedEpisodes
        } ?: return
        if(ready!=start) {
            recommendationFeedItems=recommendationFeedItems.toMutableList().apply {
                add(start,removeAt(ready))
            }
            recommendationNavigation.remap(ready,start)
        }
    }
    private fun prepareRecommendationStandby() {
        // 2026-12-18: rapid DOWN presses used to lose the pre-decoded standby because
        // the new player had not reported isPlaying yet and the previous player was
        // still parked for release. Both are normal right after a hot handoff, so
        // only a missing playback state blocks the next pre-decode.
        // 2026-12-18: constructing the standby player costs a PlayerView inflate plus an
        // ExoPlayer build on the main thread. Never do that before the handoff frame is
        // committed - it is the single biggest delay left on the switch path.
        if(previewCommitPending) return
        // 2026-12-18 (v1.1.58, S621 measured): the old `!playbackReady` gate meant the standby
        // for the next row was only built AFTER the current player finished buffering. Every
        // switch measures "Playback buffering ended stalledMs=1279-2316", so at a 2.5 s press
        // cadence the standby existed for 0.4-1.1 s and the press still landed on
        // "rendered=false state=2 buffered=0" (hg_e1: Standby prepare 83 ms before the press).
        // The standby is an independent ExoPlayer on its own view, so it does not need the
        // current player to be READY; only the bandwidth it would steal does, and a WARMED
        // stream decodes from its in-memory 2 MB prefix and steals nothing. That condition is
        // enforced per candidate below.
        if(playerView?.tag!=PlaybackSurfaceKind.TEXTURE_VIEW) return
        val now=android.os.SystemClock.elapsedRealtime()
        if(standbyDisabled) {
            // A cooled-down failure gets one more try; a live standby is never rebuilt.
            if(now<standbyNextAt || standby!=null) return
            standbyDisabled=false
        }
        if(now<standbyNextAt && standby!=null) return
        val primaryIndex=recommendationFeedIndex+recommendationNavigation.direction
        val oppositeIndex=recommendationFeedIndex-recommendationNavigation.direction
        val candidates=listOf(primaryIndex,oppositeIndex).filter { it in recommendationFeedItems.indices }
        val chosen=candidates.firstNotNullOfOrNull { index ->
            val remote=preparedEpisodes[recommendationStreamKey(index)]?.opened?.video ?: return@firstNotNullOfOrNull null
            val data=cachedRecommendationDetail(recommendationFeedItems[index]) ?: return@firstNotNullOfOrNull null
            // While the current player is still buffering, a standby that has to read from the
            // network would compete for exactly the bandwidth the visible frame is waiting
            // for. Only a stream whose prefix is already in memory may pre-decode early.
            if(!playbackReady && !remote.warmed) return@firstNotNullOfOrNull null
            Triple(index,remote,data)
        } ?: return
        val (targetIndex,remote,data)=chosen
        // 2026-12-18 (S621 measured): the parked previous row used to make this function give
        // up entirely, so after a single UP press no standby was ever built and the next
        // press paid a cold pre-decode. The parked preview is the handoff for the row we
        // just left; it must not veto the standby for the row ahead.
        if(previousPreview?.video===remote) {
            if(targetIndex==primaryIndex) {
                val next=candidates.dropWhile { it!=targetIndex }.drop(1).firstOrNull()
                if(next==null) return
                val nextRemote=preparedEpisodes[recommendationStreamKey(next)]?.opened?.video ?: return
                val nextData=cachedRecommendationDetail(recommendationFeedItems[next]) ?: return
                if(!playbackReady && !nextRemote.warmed) return
                val nextTarget=recommendationResumeTarget(nextData)
                prepareStandby(nextRemote,nextData.episodes[nextTarget.index],nextTarget.position,drainRetired=false)
            }
            return
        }
        val existing=standby
        if(existing!=null) {
            if(existing.video===remote && existing.position==recommendationResumeTarget(data).position) return
            if(existing.video!==remote) releasePreview(existing)
            else return
        }
        val target=recommendationResumeTarget(data)
        prepareStandby(remote,data.episodes[target.index],target.position,drainRetired=false)
    }
    private fun switchRecommendationFeed(direction: Int,keyTime: Long=0L): Boolean {
        if(!recommendationFeedMode || screen!="player" || recommendationFeedIndex<0) return false
        if(direction>0) promotePreparedRecommendation()
        val target=recommendationNavigation.target(recommendationFeedIndex,direction)
        if(target==recommendationFeedIndex) {
            cancelRecommendationSelection()
            prefetchRecommendationFeedStream()
            return true
        }
        if(target !in recommendationFeedItems.indices) {
            if(target>=recommendationFeedItems.size && recommendationFeedHasMore) {
                cancelRecommendationSelection()
                // 2026-12-18: the press that asks for a not-yet-loaded row must keep its
                // key time, otherwise the measured switch latency reports -1.
                recommendationNavigation.select(target,keyTime)
                recommendationFeedPendingDirection=direction
                loadNextRecommendationFeedPage()
                return true
            }
            Toast.makeText(
                this,
                if(direction<0) "已经是第一条${feedLabel()}" else "已经是最后一条${feedLabel()}",
                Toast.LENGTH_SHORT,
            ).show()
            return false
        }
        playRecommendationFeedItem(target,keyTime)
        return true
    }
    private fun exitRecommendationFeed() {
        if(!recommendationFeedMode && screen!="feed") return
        recommendationFeedMode=false; recommendationFeedLoading=false
        recommendationReturnToPreview=false
        previewHandoffActive=false
        cancelRecommendationFeedJobs()
        recommendationFeedItems=emptyList(); recommendationFeedIndex=-1
        recommendationFeedPage=0; recommendationFeedHasMore=false
        recommendationFeedDetails.clear()
        // Back on a catalog tab: the next feed session must start from its own tab
        // again (enterRecommendationFeed re-reads it) instead of inheriting this one.
        feedTab=TAB_RECOMMEND
        sleepTimer.cancel(); sleepStopped=false
        saveProgress(); library.flush(); invalidatePage(); releasePlayer()
        detail=null; directPlayback=false
        val home=tabState[0]
        tab=0; page=home?.page ?: 1; catalog=filterItems(home?.items ?: emptyList())
        hasMore=home?.hasMore ?: false; ranking=home?.ranking; catalogFocus=tabFocus[0].orEmpty()
        homeResetDone=false; discardHomePosition=false
        showCatalog(load=catalog.isEmpty(),focusNav=true)
        navFor(0).requestFocus()
    }
    private fun showCatalog(load: Boolean=false,focusNav: Boolean=false,focusType: Boolean=false) {
        if(tab==TAB_RECOMMEND || tab==TAB_AI_SERIES) { enterRecommendationFeed(); return }
        if(tab==0 && aiSeriesWarm==null) scheduleAiSeriesWarm(800L)
        initialCatalogPending=false; restoreStoppedPage=false; pendingDetail=null
        // A playback probe can settle a row's orientation while the catalog is off
        // screen (the player block writes it back). Re-apply the filter to the rows
        // already in memory so returning to the grid drops the just-proven vertical
        // drama without waiting for a refetch.
        if(!load && (library.filterPortrait || library.filterThemes)) {
            catalog=filterItems(catalog)
            homeShort=filterItems(homeShort); homeComic=filterItems(homeComic); homeAi=filterItems(homeAi)
        }
        var fetch=load
        // Session cache (10 min TTL): a fresh cached list renders directly without
        // re-fetching — tab/board switching feels instant. Manual refresh clears it.
        if(fetch && page==1 && collection==null) {
            val key=cacheKeyFor(tab)
            val cached=key?.let { catalogCache[it] }
            if(cached!=null && System.currentTimeMillis()-cached.first<catalogTtlMs) {
                page=cached.second.page; catalog=filterItems(cached.second.items); hasMore=cached.second.hasMore; ranking=cached.second.ranking
                fetch=false
            } else if(tab==0 && homeFetchedAt>0 && System.currentTimeMillis()-homeFetchedAt<catalogTtlMs && (homeShort.isNotEmpty() || homeComic.isNotEmpty() || homeAi.isNotEmpty())) {
                // Home tab: the session fetch is still fresh — render the shelves from
                // the in-memory lists (homeShort/homeComic) without a background refresh.
                fetch=false
            }
        }
        // Never cache a new page number with the previous page's results while a request is pending.
        if(fetch) {
            // Theme mode: the persistent home cache holds the 全部 feed, not the theme's
            // list — showing it while loading would look like the filter is not applied.
            // The theme's own persistent snapshot (7-day TTL) is fine to show, though:
            // switching themes renders it instantly while the refresh runs, same as 全部.
            val cached=if(page==1 && themeSlug.isNotBlank() && (tab==1 || tab==2 || tab==3)) library.cachedTheme(tabContentType(),themeSlug)
                else if((tab==0 || tab==1 || tab==2 || tab==3) && page==1 && themeSlug.isBlank()) library.cachedHome(tabContentType()) else null
            catalog=filterItems(cached?.items ?: emptyList()); hasMore=cached?.hasMore ?: false; ranking=null; homeFromCache=cached!=null
            // Theme mode: the in-memory session cache (10 min) already rendered the list
            // without fetching; only a real background fetch shows the loading grid.
            if(cached!=null && page==1 && themeSlug.isNotBlank()) homeFromCache=true
            // Home shelves need every content type; seed them from the per-type caches.
            if(tab==0 && page==1) {
                homeShort=filterItems(library.cachedHome(ContentType.SHORT)?.items ?: emptyList())
                homeComic=filterItems(library.cachedHome(ContentType.COMIC)?.items ?: emptyList())
                homeAi=filterItems(library.cachedHome(ContentType.AI)?.items ?: emptyList())
            }
        }
        invalidatePage(); screen="catalog"; releaseCatalogViews(); val container=base()
        watchHistorySignature=currentWatchHistorySignature()
        // Entering the reservation tab pulls the phone's reservation list (throttled
        // inside); entering either local shelf (favorites/history/reservations) re-syncs
        // the account when the last pull is stale: phone-side favorites/watch progress
        // made after login arrive here, keeping the shelves genuinely two-way.
        if(tab==6 || tab==7 || tab==8) cloudAccount.syncIfStale()
        if(foreground && library.isLoaded && !favoriteMonitor.running) main.post { if(foreground && screen=="catalog") favoriteMonitor.check() }
        val top=row().apply {
            setPadding(dp(5),dp(5),dp(5),dp(5)); background=TvStyle.glassBar(this@MainActivity)
        }
        listOf(
            0 to "首页",
            TAB_AI_SERIES to "系列剧",
            TAB_RECOMMEND to "推荐",
            1 to "短剧",
            2 to "漫剧",
            3 to "AI剧",
            4 to "搜索",
            5 to "榜单",
            6 to "收藏",
            7 to "历史",
            8 to "预约",
            9 to "设置",
        ).forEach { (index,label) ->
            val item=button(label,index==tab) { switchTab(index) }.apply {
                tag="nav:$index"
                textSize=12.5f; gravity=Gravity.CENTER; setPadding(0,0,0,0); minHeight=dp(TvStyle.CONTROL_COMPACT)
            }
            fun paint(focused: Boolean) { TvStyle.paintNav(item,focused,index==tab) }
            paint(false); item.setOnFocusChangeListener { _,focused ->
                paint(focused)
                // Focus on the nav bar (D-pad up from the cards / back key): collapse
                // the title preview row.
                if(focused) selectionPreview?.blank()
                // D-pad left/right across the global nav switches the page immediately,
                // no OK press needed. The focused nav button keeps focus (no jump).
                // Suppressed during in-place grid rebuilds (infinite scroll): focus is
                // only passing through the nav bar while the grid swaps its views.
                if(focused && index!=tab && !rebuildingGrid) { navSwitchFocus=true; switchTab(index); navSwitchFocus=false }
            }; nav+=item
            top.addView(item,lp(0,dp(32)).apply { weight=1f; leftMargin=dp(2) })
        }
        container.addView(top,lp(-1,dp(42)).apply { bottomMargin=dp(8) })
        if(tab==9) {
            // The settings scroll is tracked so the back key can snap it to the top.
            val scroll=ScrollView(this); settingsScroll=scroll; val body=column(); scroll.addView(body); container.addView(scroll,lp(-1,0).apply { weight=1f })
            settings(body); if(focusNav) navFor(tab).requestFocus(); return
        }
        if(tab==1 || tab==2 || tab==3) {
            // Global short-drama / comic-drama tab: a plain card grid of that content type.
            // Theme bar right below the nav: 全部 (default feed) + the site's theme list.
            val themes=themesFor(tabContentType())
            if(themes.isNotEmpty()) {
                val bar=row().apply {
                    setPadding(dp(5),dp(4),dp(5),dp(4)); gravity=Gravity.LEFT
                    background=TvStyle.glassBar(this@MainActivity)
                }
                val scroll=HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled=false; isFillViewport=false }
                val strip=row().apply { gravity=Gravity.LEFT }
                strip.setPadding(0,0,dp(16),0)
                scroll.addView(strip)
                themeScroll=scroll
                val current=themeSlug
                themeButtons[""]=addButton(strip,"全部",current.isBlank()) { switchTheme("") }
                    .apply {
                        val chip=this
                        isSelected=current.isBlank(); nextFocusUpId=navFor(tab).id
                        setPadding(dp(12),dp(5),dp(12),dp(5)); minHeight=dp(TvStyle.CONTROL_COMPACT)
                        fun paint(focused: Boolean) { TvStyle.paintChip(chip,focused,chip.isSelected) }
                        paint(false)
                        setOnFocusChangeListener { _,focused ->
                            paint(focused)
                            // Focus landing on a theme button switches immediately (same
                            // direct-switch feel as the rank board bar); suppressed while
                            // the grid rebuilds in place.
                            if(focused && themeSlug!="" && !rebuildingGrid) switchTheme("")
                            // Focus back on the theme bar: collapse the title preview row.
                            if(focused) selectionPreview?.blank()
                            // Wrap-around landed on 全部: scroll the strip back to its start.
                            if(focused) scroll.post { scroll.smoothScrollTo(0,0) }
                        }
                    }
                themes.forEach { theme ->
                    themeButtons[theme.slug]=addButton(strip,theme.label,current==theme.slug) { switchTheme(theme.slug) }
                        .apply {
                            val chip=this
                            isSelected=current==theme.slug; nextFocusUpId=navFor(tab).id
                            setPadding(dp(12),dp(5),dp(12),dp(5)); minHeight=dp(TvStyle.CONTROL_COMPACT)
                            fun paint(focused: Boolean) { TvStyle.paintChip(chip,focused,chip.isSelected) }
                            paint(false)
                            setOnFocusChangeListener { _,focused ->
                                paint(focused)
                                if(focused && themeSlug!=theme.slug && !rebuildingGrid) switchTheme(theme.slug)
                                // Focus back on the theme bar: collapse the title preview row.
                                if(focused) selectionPreview?.blank()
                                // Keep the focused button inside the visible strip as
                                // focus moves right beyond the screen edge.
                                if(focused) scroll.post { scroll.smoothScrollTo((left-scroll.width+width+dp(12)).coerceAtLeast(0),0) }
                            }
                        }
                }
                // Explicit left/right chain, wrap-around: pressing right past the last
                // theme jumps to the first (and vice versa). The explicit IDs keep
                // Android's geometric search out of the loop entirely — it never
                // escapes upward to the nav bar on a short strip.
                val ordered=themeButtons.values.toList()
                ordered.forEachIndexed { index,view ->
                    view.nextFocusLeftId=if(index==0) ordered.last().id else ordered[index-1].id
                    view.nextFocusRightId=if(index==ordered.lastIndex) ordered.first().id else ordered[index+1].id
                }
                bar.addView(scroll,lp(0,dp(32)).apply { weight=1f })
                container.addView(bar,lp(-1,dp(40)).apply { bottomMargin=dp(8) })
                nav.forEach { it.nextFocusDownId=themeButtons[current]?.id ?: themeButtons[""]!!.id }
            } else nav.forEach { it.nextFocusDownId=View.NO_ID }
        }
        if(tab==4) {
            // System IME/voice search with live suggestions and local history.
            container.addView(buildTvSearchScreen(),lp(-1,0).apply { weight=1f })
            nav.forEach { it.nextFocusDownId=tvQueryView?.id ?: navFor(tab).id }
            // Returning from a detail page lands on the top nav "搜索" tab in the fresh three-column layout.
            if(focusNav) navFor(tab).requestFocus()
            return
        } else if(tab==5) {
            val boards=row().apply {
                setPadding(dp(5),dp(4),dp(5),dp(4)); background=TvStyle.glassBar(this@MainActivity)
            }
            val current=library.rankBoard
            RankBoard.entries.forEach { board ->
                rankButtons[board]=addButton(boards,board.label,current==board) { switchRankBoard(board) }
                    .apply {
                        val chip=this
                        isSelected=current==board; nextFocusUpId=navFor(tab).id
                        setPadding(dp(12),dp(5),dp(12),dp(5)); minHeight=dp(TvStyle.CONTROL_COMPACT)
                        // Focus landing on a board button switches the board immediately,
                        // no OK press needed — same direct-switch feel as the top nav.
                        // The paint (white focus ring) from focusStyle must be re-applied
                        // here: setting a new focus listener replaces the old one.
                        fun paint(focused: Boolean) { TvStyle.paintChip(chip,focused,chip.isSelected) }
                        paint(false)
                        setOnFocusChangeListener { _,focused ->
                            paint(focused)
                            // Focus landing on a board button switches the board immediately,
                            // no OK press needed — same direct-switch feel as the top nav.
                            // Focus back on the board bar: collapse the title preview row.
                            if(focused) selectionPreview?.blank()
                            if(focused && board!=library.rankBoard && !rebuildingGrid) switchRankBoard(board)
                        }
                    }
            }
            boards.addView(Space(this),lp(0,1).apply { weight=1f })
            rankRefresh=addButton(boards,"刷新榜单") {
                page=1; catalogFocus=""; invalidateCatalogCache(); rankFocusBoard=library.rankBoard
                showCatalog(true,focusType=true)
            }.apply {
                nextFocusUpId=navFor(tab).id
                textSize=13f; setPadding(dp(12),dp(5),dp(12),dp(5)); minHeight=dp(TvStyle.CONTROL_COMPACT)
            }
            container.addView(boards,lp(-1,dp(40)).apply { bottomMargin=dp(8) })
            nav.forEach { it.nextFocusDownId=rankButtons[current]?.id ?: rankRefresh!!.id }
            rankButtons.values.forEach { it.nextFocusDownId=View.NO_ID }
        }
        val body=column(); catalogBody=body; container.addView(body,lp(-1,0).apply { weight=1f })
        if(localCatalog()) {
            // Local lists (favorites / history / collections) render as one infinite
            // grid, same as the drama tabs: no paging row, focus past the last row
            // appends the next local page. The current page window survives tab
            // switches (tabState restores page before this reloads the list).
            catalog=localItems(); ranking=null
            page=page.coerceIn(1,maxOf(1,(catalog.size+pageSize-1)/pageSize))
            hasMore=catalog.size>page*pageSize
        }
        if(fetch) {
            if(tab==0 || tab==1 || tab==2 || tab==3 || tab==TAB_RECOMMEND) catalogGrid(body,focusNav,focusType,loading=true)
            else {
                // Board switch: focus the freshly selected board button while loading.
                if(focusType) rankButtons[rankFocusBoard ?: library.rankBoard]?.requestFocus() ?: navFor(tab).requestFocus()
                else navFor(tab).requestFocus()
            }
            val requestTab=tab; val requestPage=page; val requestQuery=query; val requestType=tabContentType(); val requestBoard=library.rankBoard
            val requestTheme=themeSlug; val requestThemeObj=if(requestTheme.isBlank()) null else themesByType[requestType]?.firstOrNull { it.slug==requestTheme }
            work({
                // The home tab fetches every content type at once so its shelves
                // (热门发现·短剧 / 漫剧 / AI剧) refresh together.
                val pages=when(requestTab) {
                    0 -> Triple(repository.home(requestPage,ContentType.SHORT), repository.home(requestPage,ContentType.COMIC), repository.home(requestPage,ContentType.AI))
                    TAB_RECOMMEND -> Triple(
                        repository.recommendations(requestPage),
                        CatalogPage(emptyList(),false),
                        CatalogPage(emptyList(),false),
                    )
                    1 -> if(requestThemeObj!=null) Triple(repository.themeCatalog(ContentType.SHORT,requestThemeObj,requestPage), CatalogPage(emptyList(),false), CatalogPage(emptyList(),false))
                        else Triple(repository.home(requestPage,ContentType.SHORT), CatalogPage(emptyList(),false), CatalogPage(emptyList(),false))
                    // The triple is (shortResult, comicResult, aiResult); tabs 2/3 read
                    // their own slot: a comic/AI theme's list must go there, not the first.
                    2 -> if(requestThemeObj!=null) Triple(CatalogPage(emptyList(),false), repository.themeCatalog(ContentType.COMIC,requestThemeObj,requestPage), CatalogPage(emptyList(),false))
                        else Triple(CatalogPage(emptyList(),false), repository.home(requestPage,ContentType.COMIC), CatalogPage(emptyList(),false))
                    3 -> if(requestThemeObj!=null) Triple(CatalogPage(emptyList(),false), CatalogPage(emptyList(),false), repository.themeCatalog(ContentType.AI,requestThemeObj,requestPage))
                        else Triple(CatalogPage(emptyList(),false), CatalogPage(emptyList(),false), repository.home(requestPage,ContentType.AI))
                    5 -> Triple(CatalogPage(emptyList(),false), CatalogPage(emptyList(),false), repository.ranking(requestBoard,requestPage))
                    else -> Triple(repository.search(requestQuery,requestPage,requestType), CatalogPage(emptyList(),false), CatalogPage(emptyList(),false))
                }
                if(requestTab==TAB_RECOMMEND) pages
                else Triple(filterPage(pages.first),filterPage(pages.second),filterPage(pages.third))
            }, { (shortResult,comicResult,aiResult) ->
                if(requestPage==1) {
                    // Session cache: remember the fetched page so tab/board switches within
                    // the TTL re-render instead of re-fetching.
                    val cacheKey=when {
                        requestTab==1 && requestThemeObj!=null -> "theme:short:${requestTheme}"
                        requestTab==2 && requestThemeObj!=null -> "theme:comic:${requestTheme}"
                        requestTab==3 && requestThemeObj!=null -> "theme:ai:${requestTheme}"
                        else -> null
                    }
                    if(cacheKey!=null) {
                        val themeResult=if(requestTab==1) shortResult else if(requestTab==2) comicResult else aiResult
                        catalogCache[cacheKey]=System.currentTimeMillis() to CatalogState(requestPage,themeResult.items,themeResult.hasMore,null)
                        // Persistent theme snapshot (7-day TTL): next app start / theme
                        // switch renders it instantly while the refresh runs in background.
                        library.cacheTheme(requestType,requestTheme,themeResult.items,themeResult.hasMore)
                    }
                    when(requestTab) {
                        1 -> if(requestThemeObj==null) catalogCache["short"]=System.currentTimeMillis() to CatalogState(requestPage,shortResult.items,shortResult.hasMore,shortResult.ranking)
                        2 -> if(requestThemeObj==null) catalogCache["comic"]=System.currentTimeMillis() to CatalogState(requestPage,comicResult.items,comicResult.hasMore,comicResult.ranking)
                        3 -> if(requestThemeObj==null) catalogCache["ai"]=System.currentTimeMillis() to CatalogState(requestPage,aiResult.items,aiResult.hasMore,aiResult.ranking)
                        5 -> catalogCache["rank:${requestBoard.storedValue}"]=System.currentTimeMillis() to CatalogState(requestPage,aiResult.items,aiResult.hasMore,aiResult.ranking)
                    }
                    if(requestTab==0) homeFetchedAt=System.currentTimeMillis()
                    when(requestTab) {
                        0 -> {
                            library.cacheHome(ContentType.SHORT,shortResult.items,shortResult.hasMore)
                            library.cacheHome(ContentType.COMIC,comicResult.items,comicResult.hasMore)
                            library.cacheHome(ContentType.AI,aiResult.items,aiResult.hasMore)
                            // The home request already fetched all three page-1 feeds;
                            // hand them to their tabs so the first tab visit paints from
                            // memory instead of showing a loading surface.
                            catalogCache["short"]=System.currentTimeMillis() to CatalogState(1,shortResult.items,shortResult.hasMore,shortResult.ranking)
                            catalogCache["comic"]=System.currentTimeMillis() to CatalogState(1,comicResult.items,comicResult.hasMore,comicResult.ranking)
                            catalogCache["ai"]=System.currentTimeMillis() to CatalogState(1,aiResult.items,aiResult.hasMore,aiResult.ranking)
                            prefetchCatalogSilently()
                        }
                        1 -> if(requestThemeObj==null) library.cacheHome(ContentType.SHORT,shortResult.items,shortResult.hasMore)
                        2 -> if(requestThemeObj==null) library.cacheHome(ContentType.COMIC,comicResult.items,comicResult.hasMore)
                        3 -> if(requestThemeObj==null) library.cacheHome(ContentType.AI,aiResult.items,aiResult.hasMore)
                    }
                }
                if(requestTab==0 && requestPage==1) {
                    homeShort=shortResult.items; homeComic=comicResult.items; homeAi=aiResult.items
                    catalog=shortResult.items+comicResult.items+aiResult.items; hasMore=shortResult.hasMore || comicResult.hasMore || aiResult.hasMore; ranking=shortResult.ranking
                    if(homeFromCache || tvTools.showing || updater.showing) {
                        homeScreen?.refresh?.text="热门已更新 · 按确认查看"
                        homeScreen?.refresh?.setOnClickListener { showCatalog() }
                    } else showCatalog()
                } else {
                    val result=if(requestTab==1) shortResult else if(requestTab==2) comicResult else if(requestTab==3) aiResult else if(requestTab==5) aiResult else shortResult
                    catalog=result.items; hasMore=result.hasMore; ranking=result.ranking
                    val keepNav=nav.any { it.hasFocus() }; val keepType=rankButtons.values.any { it.hasFocus() } || rankFocusBoard!=null
                    // Theme switch: focus is sitting on a theme button (the bar lives above
                    // the body, so it survives this rebuild) — keep it there, never push
                    // focus to the nav.
                    val keepTheme=themeFocusSlug!=null || themeButtons.values.any { it.hasFocus() }
                    body.removeAllViews(); catalogGrid(body,keepNav || focusNav,keepType || focusType || keepTheme)
                }
            }, { problem ->
                if(requestTab==0 && requestPage==1) {
                    homeScreen?.refresh?.text=if(homeShort.isNotEmpty() || homeComic.isNotEmpty() || homeAi.isNotEmpty()) "当前显示上次内容 · 联网后按确认刷新" else "热门暂时无法加载 · 按确认重试"
                    homeScreen?.refresh?.setOnClickListener { showCatalog(true) }
                    return@work
                }
                if(requestTab==TAB_RECOMMEND) {
                    Toast.makeText(this,problem.message ?: "推荐加载失败，请稍后重试",Toast.LENGTH_SHORT).show()
                }
                if(problem is SearchSessionExpiredException) {
                    catalog=emptyList(); hasMore=false; ranking=null
                    page=1; catalogFocus=""
                    Toast.makeText(this,"搜索结果已过期，已回到第 1 页刷新",Toast.LENGTH_LONG).show()
                    showCatalog(true)
                } else if((requestTab in 1..5 || requestTab==TAB_RECOMMEND) && catalog.isNotEmpty()) {
                    // Keep the cached grid on screen: a failed background refresh must
                    // not erase content that is already usable.
                    val keepNav=nav.any { it.hasFocus() }
                    val keepType=rankButtons.values.any { it.hasFocus() } || rankFocusBoard!=null
                    val keepTheme=themeFocusSlug!=null || themeButtons.values.any { it.hasFocus() }
                    body.removeAllViews()
                    catalogGrid(body,keepNav || focusNav,keepType || focusType || keepTheme)
                } else {
                    catalog=emptyList(); hasMore=false; ranking=null
                    body.removeAllViews()
                    error(body,problem) { showCatalog(true) }
                }
            })
        } else catalogGrid(body,focusNav,focusType)
    }
    private fun catalogGrid(body: LinearLayout,focusNav: Boolean,focusType: Boolean=false,loading: Boolean=false) {
        // Non-home tabs (ranking, short/comic/AI) render their loading state inside the
        // rebuilt body, so any full-screen overlay from the previous pass must be dropped
        // here. renderHome re-shows it below when it is still waiting for first data.
        hideLoading()
        if(tab==0 && page==1 && collection==null) { renderHome(body,focusNav,focusType,loading); return }
        catalogCards.clear(); cardImages.clear()
        if(collection!=null) {
            // A horizontal row() measures its own height as WRAP_CONTENT, so a title laid
            // out with lp(0,-2) and no weight had zero width: every glyph wrapped onto its
            // own line and the row grew to ~245px of invisible text between the nav bar
            // and the cards. WRAP_CONTENT width keeps the title on one line.
            val heading=row().apply { setPadding(0,0,0,dp(4)) }
            heading.addView(text(when(collection) { "later" -> "稍后观看"; "updates" -> "收藏有更新"; else -> "接着看" },26f).apply {
                typeface=TvStyle.titleTypeface(); letterSpacing=(-.02f)
            },lp().apply { width=LinearLayout.LayoutParams.WRAP_CONTENT })
            body.addView(heading)
        }
        // Infinite grids append pages in place, so their scroll key ignores the page number.
        catalogPageKey=if(tab==1 || tab==2 || tab==3 || tab==5 || tab==TAB_RECOMMEND || localCatalog()) "$tab:${collection.orEmpty()}:$themeSlug:$query" else "$tab:${collection.orEmpty()}:$page:$query"
        val preview=SeriesPreview(this); selectionPreview=preview
        preview.visibility=View.GONE
        val scroll=ScrollView(this).apply { isFillViewport=false; isVerticalScrollBarEnabled=false; clipToPadding=false }; catalogScroll=scroll
        val list=column(); scroll.addView(list); body.addView(scroll,lp(-1,0).apply { weight=1f })
        var restoringScroll=true
        val displayed=if(localCatalog()) catalog.take(page*pageSize)
            else if(tab==1 || tab==2 || tab==3 || tab==5 || tab==TAB_RECOMMEND) catalog
            else if(tab==0) catalog.filterNot { it.id in library.hidden() } else catalog.take(30)
        if(displayed.isEmpty()) {
            if(!loading) {
                message(list,when(tab) { 4 -> if(query.isBlank()) "输入关键词，用遥控器确认搜索" else "没有找到相关${library.contentType.label}，换个关键词试试"; 6 -> "在剧集详情中选择收藏，喜欢的剧就会出现在这里"; 7 -> "播放过的剧集会自动保存在这里"; 8 -> if(cloudAccount.signedIn) "手机端暂无预约，在手机红果 App 里预约的剧会出现在这里" else "登录红果账号后，这里会显示手机端的预约"; else -> "本页没有更多内容" })
                if(tab==0 && page>1) addButton(list,"上一页") { page--; showCatalog(!localCatalog()) }
                if(tab==0 && hasMore) addButton(list,"下一页") { page++; showCatalog(!localCatalog()) }
            }
            if(themeFocusSlug!=null) { val slug=themeFocusSlug; themeFocusSlug=null; themeButtons[slug]?.requestFocus() ?: navFor(tab).requestFocus() }
            // Focus already sits on a theme button (empty theme result): leave it there.
            else if((tab==1 || tab==2 || tab==3) && themeButtons.values.any { it.hasFocus() }) Unit
            else if(focusType) rankButtons[rankFocusBoard ?: library.rankBoard]?.requestFocus() ?: navFor(tab).requestFocus() else navFor(tab).requestFocus()
            return
        }
        val cards=mutableListOf<View>(); val count=7; val gap=dp(14); val width=((resources.displayMetrics.widthPixels*.92f-gap*(count-1))/count).toInt()
        // Infinite grids (short/comic/ai/ranking tabs + local lists) append pages as focus reaches the last row.
        val infiniteScroll=tab==1 || tab==2 || tab==3 || tab==5 || tab==TAB_RECOMMEND || localCatalog()
        val flatIndex=mutableMapOf<View,Int>()
        // Register the grid geometry so loadMore can append rows incrementally (no rebuild).
        if(infiniteScroll) {
            gridList=list; gridScroll=scroll; gridCards=cards; gridFlatIndex=flatIndex
            gridCount=count; gridWidth=width; gridLoadingRow=null
        }
        // Reservation strip moved to its own tab (8); tab 7 renders only the
        // watched-history grid.
        displayed.chunked(count).forEach { items -> list.addView(buildCardRow(items,cards,flatIndex,count,width,gap,scroll,list,preview,infiniteScroll,{ restoringScroll }),lp(-1,-2).apply { bottomMargin=dp(8) }) }
        if(infiniteScroll) {
            // No paging row below: every card leads to the row under it, and the last
            // row keeps focus on DOWN; the next page loads before focus reaches it.
            cards.forEachIndexed { index,card -> card.nextFocusDownId=if(index+count<cards.size) cards[index+count].id else card.id }
            if(hasMore) {
                // Loading indicator at the bottom of an infinite grid; removed once the next
                // page arrives (the grid appends the new rows in place).
                gridLoadingRow=inlineLoading()
                list.addView(gridLoadingRow)
            }
        } else {
            val paging=row(); paging.gravity=Gravity.CENTER
            if(tab<=5 || localCatalog()) {
                val prev=addButton(paging,"上一页") { if(page>1) { page--; catalogFocus=""; showCatalog(!localCatalog()) } }.apply { isEnabled=page>1; isFocusable=page>1; alpha=if(page>1) 1f else .4f }
                paging.addView(text(if(localCatalog()) "第 $page / ${maxOf(1,(catalog.size+pageSize-1)/pageSize)} 页" else if(tab==5 && ranking!=null) "第 $page / ${ranking!!.totalPages} 页" else "第 $page 页",14f,muted).apply { gravity=Gravity.CENTER },lp(dp(if(tab==5) 135 else 95),dp(44)))
                val next=addButton(paging,"下一页") { if(hasMore) { page++; catalogFocus=""; showCatalog(!localCatalog()) } }.apply { isEnabled=hasMore; isFocusable=hasMore; alpha=if(hasMore) 1f else .4f }
                list.addView(paging,lp(-1,dp(46)))
                cards.forEachIndexed { index,card ->
                    card.nextFocusDownId=if(index+count<cards.size) cards[index+count].id else if(index/count<cards.lastIndex/count) cards.last().id else next?.takeIf { it.isFocusable }?.id ?: prev?.takeIf { it.isFocusable }?.id ?: card.id
                }
            }
        }
        cards.forEachIndexed { index,card ->
            card.nextFocusLeftId=if(index%count==0) card.id else cards[index-1].id
            card.nextFocusRightId=if(index%count==count-1 || index==cards.lastIndex) card.id else cards[index+1].id
            card.nextFocusUpId=if(index<count) (themeButtons[themeSlug]?.id ?: tabRefresh?.id ?: favoriteCheck?.id ?: historyManage?.id ?: rankButtons[library.rankBoard]?.id ?: navFor(tab).id) else cards[index-count].id
        }
        nav.forEach { it.nextFocusDownId=if(infiniteScroll && tab!=5) (themeButtons[themeSlug]?.id ?: cards.first().id) else tabRefresh?.id ?: rankButtons[library.rankBoard]?.id ?: rankRefresh?.id ?: favoriteCheck?.id ?: historyManage?.id ?: cards.first().id }
        themeButtons.values.forEach { it.nextFocusDownId=cards.first().id }
        rankButtons.values.forEach { it.nextFocusDownId=cards.first().id }
        rankRefresh?.nextFocusDownId=cards.first().id
        tabRefresh?.nextFocusDownId=cards.first().id
        historyManage?.nextFocusDownId=cards.first().id
        favoriteCheck?.nextFocusDownId=cards.first().id
        when {
            homeGridFocus -> { homeGridFocus=false; cards.first().requestFocus() }
            rankFocusBoard!=null -> { val board=rankFocusBoard; rankFocusBoard=null; rankButtons[board]?.requestFocus() ?: navFor(tab).requestFocus() }
            themeFocusSlug!=null -> { val slug=themeFocusSlug; themeFocusSlug=null; themeButtons[slug]?.requestFocus() ?: navFor(tab).requestFocus() }
            // Focus already sits on a theme button (data arrived after a theme switch):
            // leave it alone — do not hand focus to the nav.
            (tab==1 || tab==2 || tab==3) && themeButtons.values.any { it.hasFocus() } -> Unit
            // In-place rebuild (refreshLibraryCards): focus sits on a control that lives
            // outside catalogBody and survived the rebuild — a nav bar button (e.g. focus
            // resting on 我的预约 while its async data lands) or a heading button
            // (管理记录/检查更新). Keep it there; an async data landing must
            // never move the user's focus.
            nav.any { it.hasFocus() } || tabRefresh?.hasFocus()==true || historyManage?.hasFocus()==true || favoriteCheck?.hasFocus()==true -> Unit
            focusNav -> navFor(tab).requestFocus()
            (tab==1 || tab==2 || tab==3) && catalogFocus.isBlank() -> navFor(tab).requestFocus()
            else -> cards[displayed.indexOfFirst { it.id==catalogFocus }.coerceAtLeast(0)].requestFocus()
        }
        val savedScroll=scrollPositions[catalogPageKey]
        scroll.post {
            if(catalogScroll!==scroll) return@post
            cards.forEach { view ->
                val card=view as LinearLayout
                val image=card.getChildAt(0)
                val target=((width-dp(6))/TvStyle.POSTER_ASPECT).toInt()
                if(image.layoutParams.height!=target) image.layoutParams=image.layoutParams.apply { height=target }
            }
            scroll.post settle@{
                if(catalogScroll!==scroll) return@settle
                savedScroll?.let { scroll.scrollTo(0,it) }
                (cards.firstOrNull { it.hasFocus() }?.parent as? View)?.let { line ->
                    val y=when {
                        line.top<scroll.scrollY -> line.top
                        line.bottom>scroll.scrollY+scroll.height -> if(line.height>=scroll.height) line.top else line.bottom-scroll.height
                        else -> scroll.scrollY
                    }
                    scroll.scrollTo(0,y.coerceAtLeast(0))
                }
                restoringScroll=false
            }
        }
    }
    private fun selectionStatus(series: Series): String {
        val progress=library.progress(series.id)
        return listOf(if(library.favorite(series.id)) "已收藏" else "",if(library.queued(series.id)) "稍后看" else "",
            if(library.watched(series.id)) "整剧已看完" else progress?.let { "上次第 ${it.episodeIndex+1} 集 · ${formatTime(it.position)}" }.orEmpty()).filter { it.isNotBlank() }.joinToString(" · ")
    }
    /** One catalog card. Extracted from the row builder so appendRows can drop new cards
     *  into a trailing partial row's empty slots: pages arrive in any size (the feed
     *  returns 5, 14, 23… rows; the local 穿越 filter thins it further), and per-page
     *  chunking would litter the grid with 1-5 card rows. The card registers itself in
     *  cards/flatIndex; the caller places it in a row.
     *  restoring is a supplier: catalogGrid flips it to false once the initial scroll
     *  settles, and the closures must observe that change (a Boolean parameter would
     *  freeze the build-time value forever). */
    private fun buildCard(item: Series,line: LinearLayout,cards: MutableList<View>,flatIndex: MutableMap<View,Int>,count: Int,width: Int,scroll: ScrollView,list: LinearLayout,preview: SeriesPreview,infiniteScroll: Boolean,restoring: () -> Boolean): View {
        val card=column(); card.setPadding(dp(3),dp(3),dp(3),dp(8)); focusStyle(card); card.contentDescription=item.title; card.tag=item.id; catalogCards[item.id]=card
        // Ranking (tab 5) and comic (tab 2) pages carry heat metadata in
        // ranking.positions; no rank badge is drawn on the artwork.
        val position=if(tab==5 || tab==2) ranking?.positions?.get(item.id) else null
        val artwork=RoundedFrameLayout(this,14f); card.addView(artwork,lp(-1,((width-dp(6))/TvStyle.POSTER_ASPECT).toInt()))
        val image=ImageView(this).apply { scaleType=ImageView.ScaleType.CENTER_CROP; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }; artwork.addView(image,FrameLayout.LayoutParams(-1,-1)); loadCover(image,item.cover); cardImages[item.id]=image to item.cover
        val artBorder=View(this).apply {
            isClickable=false; isFocusable=false; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            background=TvStyle.shape(this@MainActivity,Color.TRANSPARENT,TvStyle.outline,14)
        }
        artwork.addView(artBorder,FrameLayout.LayoutParams(-1,-1))
        card.addView(text(item.title,14f).apply { typeface=TvStyle.typeface(true); maxLines=2; minLines=2; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(3),dp(6),dp(3),0) },lp(-1,-2).apply { weight=1f })
        val progress=if(tab==7 || collection=="resume") library.progress(item.id) else null
        // Unified card badge: episode count followed by heat when available
        // (e.g. "全40集   100万热度" / "更新至80集   100万热度" / "第1集·00:10   100万热度").
        val heat=if(tab==5 || tab==2) position?.heat else null
        val episodeText=if(tab==6) library.favoriteLabel(item.id) else if(progress!=null) if(library.watched(item.id)) "整剧已看完" else "第${progress.episodeIndex+1}集·${formatTime(progress.position)}" else item.badge
        val badgeText=listOf(episodeText,heat.orEmpty()).map { it.trim() }.filter { it.isNotBlank() }.distinct().joinToString("   ")
        val badge=text(badgeText,11.5f,if(tab==6) TvStyle.brand else if(tab==5) accent else muted).apply { maxLines=1; minLines=1; minHeight=dp(18); ellipsize=TextUtils.TruncateAt.END; setPadding(dp(3),dp(1),0,0) }
        card.addView(badge,lp(-1,-2)); if(tab==6) favoriteBadges[item.id]=badge
        if(progress!=null) progressBadges[item.id]=badge
        card.setOnClickListener {
            catalogFocus=item.id
            openDetail(item,tab==TAB_RECOMMEND || tab==7 || collection=="resume" || collection=="updates")
        }
        card.setOnLongClickListener { catalogFocus=item.id; quickActions(item,card); true }
        card.setOnKeyListener { _,key,event -> if(key==KeyEvent.KEYCODE_MENU) { if(event.action==KeyEvent.ACTION_UP) { catalogFocus=item.id; quickActions(item,card) }; true } else false }
        card.setOnFocusChangeListener { _,focused ->
            card.background=TvStyle.card(this,focused)
            artBorder.background=TvStyle.shape(this,Color.TRANSPARENT,if(focused) Color.WHITE else TvStyle.outline,14,if(focused) 2f else 1f)
            if(focused) { catalogFocus=item.id; loadCover(image,item.cover); preview.show(item,selectionStatus(item));
                // Prefetch trigger: fire one row early (when focus enters the second-to-last
                // row), so the next page is usually in hand before focus reaches the bottom.
                if(infiniteScroll && hasMore && (flatIndex[card] ?: 0)+count*2>=cards.size) loadMore()
                // Row-aligned scrolling: the focused row lands at the top of the viewport
                // (same view as the first row on entry), so the previous row never peeks
                // partially under the preview bar. Rows already fully visible stay put.
                if(!restoring()) scroll.post { scroll.smoothScrollTo(0,when {
                    line.top<scroll.scrollY -> line.top
                    line.bottom>scroll.scrollY+scroll.height -> line.top.coerceAtMost((list.height-scroll.height).coerceAtLeast(0))
                    else -> scroll.scrollY }) } }
            // Focus left the cards (paging row / refresh button / nav bar): collapse
            // the title preview row again. Deferred one message: a card→card move
            // fires the old card's loss before the new card's gain.
            else if(preview.collapsible) main.post { if(!cards.any { it.hasFocus() }) preview.blank() }
        }
        cards+=card; flatIndex[card]=cards.size-1
        return card
    }
    /** One row of catalog cards, each stretched to the row's measured height so badges
     *  stay aligned. Extracted from catalogGrid so loadMore can append new rows
     *  incrementally instead of rebuilding the whole grid. */
    private fun buildCardRow(items: List<Series>,cards: MutableList<View>,flatIndex: MutableMap<View,Int>,count: Int,width: Int,gap: Int,scroll: ScrollView,list: LinearLayout,preview: SeriesPreview,infiniteScroll: Boolean,restoring: () -> Boolean): View {
        val line=row(); line.gravity=Gravity.TOP
        items.forEachIndexed { columnIndex,item ->
            line.addView(buildCard(item,line,cards,flatIndex,count,width,scroll,list,preview,infiniteScroll,restoring),lp(width,-1).apply { if(columnIndex<count-1) rightMargin=gap })
        }
        return line
    }
    /** Focus navigation for an infinite grid's cards: left/right within the row, up to
     *  the row above (or the header bar), down to the row below (self-loop on the last
     *  row — no paging row exists below an infinite grid). Runs after every append. */
    private fun patchCardNavigation(cards: List<View>,count: Int) {
        cards.forEachIndexed { index,card ->
            card.nextFocusLeftId=if(index%count==0) card.id else cards[index-1].id
            card.nextFocusRightId=if(index%count==count-1 || index==cards.lastIndex) card.id else cards[index+1].id
            card.nextFocusUpId=if(index<count) (themeButtons[themeSlug]?.id ?: tabRefresh?.id ?: favoriteCheck?.id ?: historyManage?.id ?: rankButtons[library.rankBoard]?.id ?: navFor(tab).id) else cards[index-count].id
            card.nextFocusDownId=if(index+count<cards.size) cards[index+count].id else card.id
        }
    }
    /** Infinite grids (short/comic/ranking tabs + local lists): fetch the next page and
     *  append it in place. The grid is not rebuilt — focus and scroll stay exactly where they are. */
    private fun loadMore() {
        if(!hasMore || loadingMore) return
        if(localCatalog()) {
            // Local list: page through the in-memory catalog on the UI thread, no network.
            page+=1; hasMore=catalog.size>page*pageSize
            appendRows(catalog.drop((page-1)*pageSize).take(pageSize))
            return
        }
        loadingMore=true
        val requestTab=tab; val requestBoard=library.rankBoard; val nextPage=page+1
        val requestType=tabContentType(); val requestTheme=themeSlug
        val requestThemeObj=if(requestTheme.isBlank() || (requestTab!=1 && requestTab!=2 && requestTab!=3)) null else themesByType[requestType]?.firstOrNull { it.slug==requestTheme }
        work({
            val loaded=when(requestTab) {
                TAB_RECOMMEND -> repository.recommendations(nextPage)
                1 -> if(requestThemeObj!=null) repository.themeCatalog(ContentType.SHORT,requestThemeObj,nextPage) else repository.home(nextPage,ContentType.SHORT)
                2 -> if(requestThemeObj!=null) repository.themeCatalog(ContentType.COMIC,requestThemeObj,nextPage) else repository.home(nextPage,ContentType.COMIC)
                3 -> if(requestThemeObj!=null) repository.themeCatalog(ContentType.AI,requestThemeObj,nextPage) else repository.home(nextPage,ContentType.AI)
                5 -> repository.ranking(requestBoard,nextPage)
                else -> CatalogPage(emptyList(),false)
            }
            if(requestTab==TAB_RECOMMEND) loaded else filterPage(loaded)
        }, { result ->
            loadingMore=false
            if(requestTab!=tab || screen!="catalog") return@work
            // Board/theme switched while the request was in flight: drop the stale result.
            if(requestTab==5 && requestBoard!=library.rankBoard) return@work
            if((requestTab==1 || requestTab==2 || requestTab==3) && requestTheme!=themeSlug) return@work
            // Ranking pages carry only their own heat/rank rows. Merge them before
            // appending so the newly built cards get the same badges as page 1.
            if(requestTab==5) {
                val incoming=result.ranking
                if(incoming!=null) {
                    val existing=ranking
                    ranking=if(existing==null) incoming else ComicRanking(
                        existing.positions+incoming.positions,
                        maxOf(existing.totalPages,incoming.totalPages),
                        existing.updatedText.ifBlank { incoming.updatedText })
                }
            }
            // Deduplicate against what is already on screen, then append.
            val known=catalog.map { it.id }.toHashSet()
            val fresh=result.items.filterNot { it.id in known }
            // A page that adds nothing new must end the scroll: appending nothing re-triggers
            // focus-driven loading and the grid jitters forever.
            catalog=catalog+fresh; hasMore=result.hasMore && fresh.isNotEmpty(); page=nextPage
            appendRows(fresh)
        }, { problem ->
            loadingMore=false
            if(requestTab==TAB_RECOMMEND && tab==requestTab) {
                hasMore=false
                gridLoadingRow?.let { gridList?.removeView(it) }
                gridLoadingRow=null
                Toast.makeText(this,problem.message ?: "推荐加载失败，请稍后重试",Toast.LENGTH_SHORT).show()
            }
        })
    }
    /** Append one page of items to the infinite grid in place. New cards first fill the
     *  trailing partial row's empty slots (the feed returns any number of items per
     *  page — 5, 14, 23… — and the local 穿越 filter thins it further, so per-page
     *  chunking would litter the grid with 1-5 card rows), then new rows are appended
     *  below. No view is destroyed, so the focused card keeps focus, the scroll
     *  position never jumps, and in-flight cover downloads for existing cards are not
     *  cancelled. New covers start loading the moment the page arrives. */
    private fun appendRows(items: List<Series>) {
        val list=gridList ?: return
        val scroll=gridScroll ?: return
        val cards=gridCards
        val flatIndex=gridFlatIndex
        val count=gridCount; val width=gridWidth; val gap=dp(14)
        val preview=selectionPreview ?: return
        gridLoadingRow?.let { loading -> list.removeView(loading) }; gridLoadingRow=null
        val oldSize=cards.size
        // Fill the trailing partial row first: its empty slots take as many new cards
        // as they hold, added straight into the existing row view (no view moves).
        var pending=items
        val lastRow=list.getChildAt(list.childCount-1) as? LinearLayout
        if(lastRow!=null && lastRow.childCount<count && pending.isNotEmpty()) {
            // The card that used to end the row has no right gap; restore it now that
            // siblings follow it.
            (lastRow.getChildAt(lastRow.childCount-1).layoutParams as? LinearLayout.LayoutParams)?.rightMargin=gap
            val slot=count-lastRow.childCount
            pending.take(slot).forEach { item ->
                val card=buildCard(item,lastRow,cards,flatIndex,count,width,scroll,list,preview,true,{ false })
                // The row stretches siblings to a common height: the newcomer joins as
                // a stretched sibling (MATCH_PARENT height), with the standard gap.
                lastRow.addView(card,lp(width,-1).apply { rightMargin=gap })
            }
            pending=pending.drop(slot)
        }
        // Remaining cards form new rows below (the last one may be partial — the next
        // page will fill it the same way).
        pending.chunked(count).forEach { chunk ->
            val line=buildCardRow(chunk,cards,flatIndex,count,width,gap,scroll,list,preview,true,{ false })
            list.addView(line,lp(-1,-2).apply { bottomMargin=dp(8) })
        }
        // Patch focus navigation for every card: rows above the new last row lead down,
        // the last row keeps focus on DOWN (no paging row exists below an infinite grid).
        patchCardNavigation(cards,count)
        if(hasMore) {
            gridLoadingRow=inlineLoading()
            list.addView(gridLoadingRow)
        }
        // New rows need the same poster-height pass the first rows got (the scroll view
        // measures them lazily; do it once here so the first frame after append is final).
        scroll.post {
            if(catalogScroll!==scroll) return@post
            cards.drop(oldSize).forEach { view ->
                val card=view as LinearLayout
                val image=card.getChildAt(0)
                val target=((width-dp(6))/TvStyle.POSTER_ASPECT).toInt()
                if(image.layoutParams.height!=target) image.layoutParams=image.layoutParams.apply { height=target }
            }
        }
    }
    private fun renderHome(body: LinearLayout,focusNav: Boolean,focusType: Boolean,loading: Boolean) {
        homeUpdateCount=library.updatedFavorites()
        selectionPreview=null
        val shelves=homeShelves()
        val top=navFor(0)
        val home=HomeScreen(this,top,::loadCover,{ _, _ -> },
            { item,resume -> openDetail(item,resume) },::quickActions,{ catalogFocus=it },
            null)
        homeScreen=home; body.addView(home,lp(-1,0).apply { weight=1f })
        home.render(shelves,catalogFocus,!focusNav && !focusType,null,homePosition)
        home.refresh.text="刷新热门"
        home.refresh.setOnClickListener { invalidateCatalogCache(); showCatalog(true) }
        nav.forEach { it.nextFocusDownId=home.firstId() }
        if(focusNav) navFor(0).requestFocus()
        if((homeShort.isNotEmpty() || homeComic.isNotEmpty() || homeAi.isNotEmpty()) && !homeContentLogged) {
            homeContentLogged=true
            body.post { android.util.Log.i("HongguoTV","Home content ready cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-activityStarted}") }
        }
        if(launchStarted>0) {
            val started=launchStarted; launchStarted=0
            body.post { android.util.Log.i("HongguoTV","Home displayed cached=$homeFromCache elapsedMs=${android.os.SystemClock.elapsedRealtime()-started}") }
        }
    }
    private fun homeShelves(): List<HomeScreen.Shelf> {
        val recent=library.history().filterNot { library.watched(it.series.id) }
        val hidden=library.hidden()
        val short=homeShort.filterNot { it.id in hidden }
        val comic=homeComic.filterNot { it.id in hidden }
        val ai=homeAi.filterNot { it.id in hidden }
        // Second row: the watch-later queue. It is the one shelf that must always
        // render, otherwise an empty queue has nowhere to say so and the entry point
        // into it disappears the moment the user removes the last row.
        val later=library.later()
        return listOf(
            HomeScreen.Shelf("resume","接着看",recent.take(8).map { p -> HomeScreen.Entry(p.series,
                "第 ${p.episodeIndex+1} 集 · ${if(p.completed) "接着看下一集" else formatTime(p.position)}",true,
                if(p.duration>0) (p.position*100/p.duration).toInt().coerceIn(0,100) else null) },
                if(recent.size>8) { { showCollection("resume") } } else null),
            HomeScreen.Shelf("later","稍后观看",later.take(8).map { HomeScreen.Entry(it,it.badge) },
                if(later.size>8) { { showCollection("later") } } else null,
                "还没有稍后观看的剧，长按任意剧集或播放时按菜单键可加入"),
            HomeScreen.Shelf("short","短剧",short.take(10).map { HomeScreen.Entry(it,it.badge) },
                if(short.size>10) { { switchTab(1) } } else null),
            HomeScreen.Shelf("comic","漫剧",comic.take(10).map { HomeScreen.Entry(it,it.badge) },
                if(comic.size>10) { { switchTab(2) } } else null),
            HomeScreen.Shelf("ai","AI 剧",ai.take(10).map { HomeScreen.Entry(it,it.badge) },
                if(ai.size>10) { { switchTab(3) } } else null))
    }
    private fun refreshLibraryCards(changedId: String,removed: Boolean=false) {
        if(screen!="catalog") return
        val home=homeScreen
        if(home!=null) { home.updateShelves(homeShelves(),requestFocus=true); home.refreshSelection(); return }
        if(removed && (localCatalog() || tab==0 || tab==TAB_RECOMMEND)) {
            val oldIds=catalogCards.keys.toList(); val index=oldIds.indexOf(changedId).coerceAtLeast(0)
            if(localCatalog()) {
                // Local lists are one infinite grid now: reload the in-memory list and
                // keep the current window (page*pageSize) without re-paging.
                catalog=localItems(); page=page.coerceIn(1,maxOf(1,(catalog.size+pageSize-1)/pageSize)); hasMore=catalog.size>page*pageSize
            }
            val remaining=if(localCatalog()) catalog.take(page*pageSize) else catalog.filterNot { it.id in library.hidden() }
            catalogFocus=remaining.getOrNull(index.coerceAtMost((remaining.size-1).coerceAtLeast(0)))?.id.orEmpty()
            val y=catalogScroll?.scrollY ?: 0; scrollPositions[catalogPageKey]=y
            artwork.cancelPage(); favoriteBadges.clear()
            rebuildCatalogGridInPlace()
        } else if(changedId.isBlank() && localCatalog()) {
            // Cloud sync landed (onHistoryChanged with no specific card): history merge
            // or favorite sync changed the local shelf — rebuild the visible local grid
            // (tab 6/7/8/collections) so phone-side rows appear immediately. Keep focus on
            // the same card id and the scroll position. The reservation tab's status line
            // lives above the grid and survives this rebuild — update it in place too.
            catalog=localItems(); page=page.coerceIn(1,maxOf(1,(catalog.size+pageSize-1)/pageSize)); hasMore=catalog.size>page*pageSize
            val focusedId=changedId.ifBlank { catalogCards.keys.firstOrNull { catalogCards[it]?.hasFocus()==true } ?: catalogFocus }
            val remaining=catalog.take(page*pageSize)
            catalogFocus=remaining.firstOrNull { it.id==focusedId }?.id ?: remaining.firstOrNull()?.id.orEmpty().ifBlank { catalogFocus }
            val y=catalogScroll?.scrollY ?: 0; scrollPositions[catalogPageKey]=y
            artwork.cancelPage(); favoriteBadges.clear()
            rebuildCatalogGridInPlace()
        } else {
            // Only re-show the title row while its card actually holds focus; otherwise
            // the collapsed bar would re-expand behind a dialog/nav-bar focus.
            catalog.firstOrNull { it.id==changedId }?.takeIf { catalogCards[it.id]?.hasFocus()==true }?.let { selectionPreview?.show(it,selectionStatus(it)) }
            favoriteBadges[changedId]?.text=library.favoriteLabel(changedId)
        }
    }
    /**
     * Rebuild the visible grid in place after a card was removed or synced.
     *
     * Removing the focused card lets Android hand focus to the first focusable view,
     * which is the nav bar's 首页 button — and the nav switches tabs on focus, so the
     * user would be thrown back to the home tab. Focus is therefore parked on the
     * current tab's own nav button (same index, so nothing switches) while the grid
     * is rebuilt with the nav's focus-to-switch listener suppressed, and handed back
     * to the neighbouring card afterwards.
     */
    private fun rebuildCatalogGridInPlace() {
        val body=catalogBody ?: return
        rebuildingGrid=true
        try {
            // Park focus on the current tab's own nav button first: removing the focused
            // card would otherwise let Android hand focus to the first focusable view —
            // the nav's 首页 button — whose focus listener switches tabs.
            nav.firstOrNull { it.tag?.toString()=="nav:$tab" }?.requestFocus()
            body.removeAllViews()
            catalogGrid(body,false)
        } finally { rebuildingGrid=false }
        // The nav button was only a parking spot: hand focus back to the neighbouring card.
        catalogCards[catalogFocus]?.takeIf { it.isAttachedToWindow }?.requestFocus()
    }
    private fun quickActions(series: Series,anchor: View) {
        val labels=mutableListOf(if(library.progress(series.id)!=null) "继续观看" else "直接播放",
            if(library.favorite(series.id)) "取消收藏" else "收藏这部剧",
            if(library.queued(series.id)) "移出稍后观看" else "加入稍后观看","查看剧集详情")
        if(tab==0 || tab==1 || tab==2 || tab==3 || tab==TAB_RECOMMEND || tab==TAB_AI_SERIES) labels+="不在推荐中显示"
        if(tab==7) labels+="管理观看记录"
        tvTools.choose(series.title,labels,anchor,{ choice ->
            when(choice) {
                0 -> openDetail(series,true)
                1 -> { val added=library.toggle(series); cloudAccount.pushFavorite(series,added); Toast.makeText(this,if(added) "已收藏" else "已取消收藏",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,!added && (tab==6 || collection=="updates")); if(added) favoriteMonitor.check() }
            2 -> { val added=library.toggleLater(series); Toast.makeText(this,if(added) "已加入稍后观看" else "已移出稍后观看",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,!added && collection=="later") }
                3 -> openDetail(series)
                4 -> if(tab==7) manageHistory(series,anchor) else { library.hide(series.id); Toast.makeText(this,"已隐藏热门推荐，可在设置中恢复",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,true) }
            }
        })
    }
    /**
     * 2026-12-18 (v1.1.58): 首页「接着看」and 历史 refresh their watch records every 5 s.
     *
     * Only the progress text changes while the user is on those two surfaces, so the
     * refresh is in place: no network, no grid rebuild, no focus or scroll movement. A
     * structural change (a drama appeared / disappeared / was reordered) still goes
     * through the existing rebuild path, because in-place text updates cannot express it.
     */
    private fun refreshWatchRecords() {
        if(screen!="catalog" || !library.isLoaded || tvTools.showing || updater.showing) return
        if(rebuildingGrid || loadingMore) return
        val home=if(tab==0 && page==1 && collection==null) homeScreen else null
        val history=tab==7 || collection=="resume"
        if(home==null && !history) return
        var changed=0
        if(home!=null) {
            val shelf=homeShelves().firstOrNull { it.key=="resume" }
            if(shelf!=null) {
                val shown=shelf.entries.map { it.series.id }
                val current=home.entryIds("resume")
                if(current!=shown) {
                    // Structural: a row was added, removed or reordered.
                    home.updateShelves(homeShelves(),requestFocus=home.hasFocus())
                    changed=-1
                } else {
                    shelf.entries.forEach { entry ->
                        val live=home.entryOf("resume",entry.series.id) ?: return@forEach
                        if(live.label==entry.label && live.progress==entry.progress) return@forEach
                        if(home.updateEntry("resume",live)) changed++
                    }
                }
            }
        }
        if(history) {
            // 2026-12-18 (v1.1.58): compare against the SAME source the grid is built from.
            // The old comparison used raw library.history() while catalog comes from
            // localItems(), which applies the portrait/theme filter and (for 接着看) drops
            // finished dramas - so with any filter active the two never matched and the
            // grid was rebuilt in place every 5 s, moving the user's focus. The empty
            // early-return also meant a cleared history never refreshed at all.
            val live=localItems()
            val visible=catalog.take(page*pageSize).map { it.id }
            if(visible!=live.take(page*pageSize).map { it.id }) {
                catalog=live
                page=page.coerceIn(1,maxOf(1,(catalog.size+pageSize-1)/pageSize)); hasMore=catalog.size>page*pageSize
                val y=catalogScroll?.scrollY ?: 0; scrollPositions[catalogPageKey]=y
                rebuildCatalogGridInPlace()
                changed=-1
            } else {
                progressBadges.forEach { (id,badge) ->
                    val p=library.progress(id) ?: return@forEach
                    val value=if(library.watched(id)) "整剧已看完" else "第${p.episodeIndex+1}集·${formatTime(p.position)}"
                    if(badge.text.toString()!=value) { badge.text=value; changed++ }
                }
            }
        }
        if(changed!=0) android.util.Log.i("HongguoTV","Watch records refreshed tab=$tab changed=$changed")
    }
    private fun refreshFavoriteLabels() {
        if(screen!="catalog" || !library.isLoaded) return
        favoriteBadges.forEach { (id,label) -> val value=library.favoriteLabel(id); if(label.text.toString()!=value) label.text=value }
        favoriteCheck?.text=if(favoriteMonitor.running) "正在检查…" else "检查更新"
        val home=homeScreen
        if(screen=="catalog" && tab==0 && page==1 && collection==null && home!=null && library.updatedFavorites()!=homeUpdateCount) {
            // A stable resume key can be restored without moving the user's selection.
            if(!tvTools.showing && !updater.showing && currentFocus?.tag?.toString()?.startsWith("resume:")==true) {
                homeUpdateCount=library.updatedFavorites(); home.updateShelves(homeShelves())
            } else {
                home.refresh.text="收藏更新 ${library.updatedFavorites()} 部 · 按确认查看"
                home.refresh.setOnClickListener { showCatalog() }
            }
        }
    }
    private fun settings(parent: LinearLayout) {
        val groups=row().apply { gravity=Gravity.TOP }
        val playback=column(); val device=column()
        listOf(playback,device).forEachIndexed { i,group ->
            group.setPadding(dp(16),dp(12),dp(16),dp(10)); group.background=TvStyle.panel(this,20)
            groups.addView(group,lp(0,-2).apply { weight=1f; if(i==0) rightMargin=dp(16) })
        }
        parent.addView(groups)
        fun heading(group: LinearLayout,title: String) {
            group.addView(text(title,17f).apply { typeface=TvStyle.typeface(true) })
            group.addView(Space(this),lp(1,dp(6)))
        }
        fun setting(group: LinearLayout,label: String,action: ()->Unit): TextView {
            val view=button(label,onClick=action).apply {
                gravity=Gravity.CENTER_VERTICAL; setPadding(dp(12),0,dp(12),0)
                textSize=14.5f; minHeight=dp(38)
                setCompoundDrawablesWithIntrinsicBounds(0,0,R.drawable.ic_chevron_right,0)
                compoundDrawablePadding=dp(8)
                TvStyle.paintRow(this,false)
                setOnFocusChangeListener { _,focused -> TvStyle.paintRow(this,focused) }
            }
            group.addView(view,lp(-1,-2).apply { bottomMargin=dp(2) })
            return view
        }
        heading(playback,"播放偏好")
        heading(device,"片单与设备")
        lateinit var qualityButton: TextView
        qualityButton=setting(playback,"分辨率上限  ·  ${library.maxQuality}P") { showQualityPicker(qualityButton,false) }
        lateinit var defaultSpeed: TextView
        defaultSpeed=setting(playback,"默认倍速  ·  ${PlaybackSpeed.label(library.playbackSpeed)}") { showSpeedPicker(defaultSpeed,false) }
        lateinit var frame: TextView
        frame=setting(playback,"画面模式  ·  ${library.frameMode.label}") { showFramePicker(frame,false) }
        lateinit var autoNextButton: TextView
        autoNextButton=setting(playback,"自动连播  ·  ${if(library.autoNext) "开启" else "关闭"}") {
            library.autoNext=!library.autoNext
            autoNextButton.text="自动连播  ·  ${if(library.autoNext) "开启" else "关闭"}"
        }
        lateinit var danmakuButton: TextView
        danmakuButton=setting(playback,"弹幕  ·  ${if(library.danmaku) "开启" else "关闭"}") {
            library.danmaku=!library.danmaku
            danmakuButton.text="弹幕  ·  ${if(library.danmaku) "开启" else "关闭"}"
        }
        lateinit var danmakuStyleButton: TextView
        danmakuStyleButton=setting(playback,"弹幕样式  ·  ${danmakuStyleSummary()}") { showDanmakuStylePicker(danmakuStyleButton,false) }
        lateinit var filterPortraitButton: TextView
        filterPortraitButton=setting(device,"过滤竖屏视频  ·  ${if(library.filterPortrait) "开启" else "关闭"}") {
            library.filterPortrait=!library.filterPortrait
            filterPortraitButton.text="过滤竖屏视频  ·  ${if(library.filterPortrait) "开启" else "关闭"}"
            applyContentFilterChange()
        }
        lateinit var filterThemesButton: TextView
        filterThemesButton=setting(device,"过滤系统题材  ·  ${if(library.filterThemes) "开启" else "关闭"}") {
            library.filterThemes=!library.filterThemes
            filterThemesButton.text="过滤系统题材  ·  ${if(library.filterThemes) "开启" else "关闭"}"
            applyContentFilterChange()
        }
        lateinit var account: TextView
        account=setting(device,"红果账号  ·  ${cloudAccount.accountLabel}") { cloudAccount.show() }
        accountButton=account
        lateinit var backup: TextView
        backup=setting(device,"手机备份与恢复") {
            runCatching { LibraryBackup.encode(library.snapshot()) }.onSuccess { encoded ->
                tvTools.libraryTransfer(encoded,backup) { data,restoreSettings ->
                    favoriteMonitor.stop(); library.restore(data,restoreSettings)
                    tabState.clear(); tabFocus.clear(); catalogFocus=""; page=1
                    showCatalog(); favoriteMonitor.check()
                    Toast.makeText(this,"记录已合并恢复",Toast.LENGTH_LONG).show()
                }
            }.onFailure { tvTools.info("无法生成备份","本机记录暂时无法导出，请重试。",backup) }
        }
        lateinit var hidden: TextView
        hidden=setting(device,"恢复隐藏推荐  ·  ${library.hidden().size} 部") {
            library.unhideAll(); hidden.text="恢复隐藏推荐  ·  0 部"; Toast.makeText(this,"热门推荐已恢复",Toast.LENGTH_SHORT).show()
        }
        lateinit var updates: TextView
        updates=setting(device,"版本信息  ·  ${BuildConfig.VERSION_NAME}") { showUpdateWithFeedback(updates) }
        val license=setting(device,"开源许可") {
            AlertDialog.Builder(this).setTitle("开源许可").setMessage("GPL-3.0-only\n非官方 TV 客户端 · 派生自 fyworld/hongguoTV").setPositiveButton("关闭",null).show()
        }
        val left=listOf(qualityButton,defaultSpeed,frame,autoNextButton,danmakuButton,danmakuStyleButton); val right=listOf(account,filterPortraitButton,filterThemesButton,backup,hidden,updates,license)
        listOf(left,right).forEach { items -> items.forEachIndexed { index,view ->
            view.nextFocusUpId=items.getOrNull(index-1)?.id ?: navFor(tab).id
            view.nextFocusDownId=items.getOrNull(index+1)?.id ?: view.id
        } }
        left.forEachIndexed { i,v -> v.nextFocusLeftId=v.id; v.nextFocusRightId=right[i.coerceAtMost(right.lastIndex)].id }
        right.forEachIndexed { i,v -> v.nextFocusLeftId=left[i.coerceAtMost(left.lastIndex)].id; v.nextFocusRightId=v.id }
        nav.forEach { it.nextFocusDownId=qualityButton.id }
        parent.addView(text("v${BuildConfig.VERSION_NAME}",11f,muted).apply { setPadding(dp(2),dp(10),0,dp(6)) })
        navFor(tab).requestFocus()
    }

    /** 自建 TV 版暂不内置在线更新，只显示当前版本。 */
    private fun showUpdateWithFeedback(anchor: View?) {
        AlertDialog.Builder(this).setTitle("版本信息")
            .setMessage("当前版本 ${BuildConfig.VERSION_NAME}\n红果短剧 Android TV 客户端")
            .setPositiveButton("关闭",null).show()
    }
    // ---------- System keyboard / system voice search ----------

    private fun buildTvSearchScreen(): View {
        val screen=column()
        val gap=dp(10)
        val bar=row().apply {
            gravity=Gravity.CENTER_VERTICAL
            setPadding(dp(10),dp(9),dp(10),dp(9))
            background=TvStyle.panel(this@MainActivity,20)
        }
        tvQueryView=EditText(this).apply {
            id=View.generateViewId(); setPadding(dp(13),0,dp(13),0)
            textSize=16f; setTextColor(white); setHintTextColor(muted); gravity=Gravity.CENTER_VERTICAL
            hint="搜索剧名"
            inputType=android.text.InputType.TYPE_CLASS_TEXT
            imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH or android.view.inputmethod.EditorInfo.IME_FLAG_NO_FULLSCREEN
            background=tvQueryBackground(false)
            maxLines=1; ellipsize=TextUtils.TruncateAt.END
            isFocusable=true; isFocusableInTouchMode=true
            isCursorVisible=true; setTextIsSelectable(false)
            if(tvQuery.isNotEmpty()) setText(tvQuery)
            setSelection(tvQuery.length)
            setOnClickListener { showSystemKeyboard(this) }
        }
        tvQueryView?.setOnFocusChangeListener { view,focused ->
            view.background=tvQueryBackground(focused)
            if(focused) showSystemKeyboard(view)
        }
        tvQueryView?.addTextChangedListener(object: android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?,start: Int,count: Int,after: Int) {}
            override fun onTextChanged(s: CharSequence?,start: Int,before: Int,count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val typed=s?.toString()?.trim().orEmpty()
                if(typed==tvQuery) return
                tvQuery=typed; tvSuggests=emptyList()
                tvQueryView?.background=tvQueryBackground(tvQueryView?.hasFocus()==true)
                if(typed.isEmpty() && tvResultQuery.isNotBlank()) tvClearAll()
                else { renderTvSuggests(); scheduleTvSuggests() }
            }
        })
        tvQueryView?.setOnEditorActionListener { _,actionId,event ->
            val submitted=actionId==android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                (event!=null && event.action==KeyEvent.ACTION_UP && (event.keyCode==KeyEvent.KEYCODE_ENTER || event.keyCode==KeyEvent.KEYCODE_DPAD_CENTER))
            if(submitted) { hideSystemKeyboard(); tvSubmit(); true } else false
        }
        bar.addView(tvQueryView,lp(0,dp(40)).apply { weight=1f; rightMargin=dp(8) })
        tvSearchButton=compactButton("搜索",selected=true) { hideSystemKeyboard(); tvSubmit() }.apply { gravity=Gravity.CENTER }
        tvSearchButton!!.apply {
            textSize=12.5f; setPadding(dp(10),0,dp(10),0)
            bar.addView(this,lp(dp(80),dp(TvStyle.CONTROL_COMPACT)))
            nextFocusUpId=tvQueryView?.id ?: id
            nextFocusDownId=tvQueryView?.id ?: id
            nextFocusLeftId=View.NO_ID
            nextFocusRightId=View.NO_ID
        }
        tvQueryView?.nextFocusDownId=tvSearchButton?.id ?: View.NO_ID
        tvQueryView?.nextFocusUpId=nav.getOrNull(4)?.id ?: View.NO_ID
        screen.addView(bar,lp(-1,-2).apply { bottomMargin=dp(8) })

        val body=row().apply { gravity=Gravity.TOP }
        tvMiddleColumn=column().apply {
            setPadding(dp(12),dp(10),dp(12),dp(8)); background=TvStyle.panel(this@MainActivity,20)
        }
        tvSuggestTitle=text("匹配结果",17f,white).apply { typeface=TvStyle.typeface(true); gravity=Gravity.CENTER_VERTICAL }
        tvMiddleColumn?.addView(tvSuggestTitle,lp(-1,dp(28)))
        val suggestScroll=ScrollView(this).apply { isVerticalScrollBarEnabled=false; isFocusable=false }
        tvSuggestScroll=suggestScroll
        tvSuggestList=column(); suggestScroll.addView(tvSuggestList)
        tvMiddleColumn?.addView(suggestScroll,lp(-1,0).apply { weight=1f })
        body.addView(tvMiddleColumn,lp(0,android.view.ViewGroup.LayoutParams.MATCH_PARENT).apply { weight=.8f; rightMargin=gap })

        tvRightColumn=column().apply {
            setPadding(dp(12),dp(10),dp(12),dp(8)); background=TvStyle.panel(this@MainActivity,20)
        }
        val historyHeading=row()
        tvHistoryTitle=text("搜索历史",17f,white).apply { typeface=TvStyle.typeface(true); gravity=Gravity.CENTER_VERTICAL }
        historyHeading.addView(tvHistoryTitle,lp(0,dp(28)).apply { weight=1f })
        lateinit var clearHistory: View
        clearHistory=ImageView(this).apply {
            id=View.generateViewId(); isFocusable=true; isFocusableInTouchMode=true
            setImageResource(com.hongguotv.nativeapp.R.drawable.ic_trash)
            contentDescription="清空搜索历史"
            scaleType=ImageView.ScaleType.FIT_CENTER
            setPadding(dp(5),dp(5),dp(5),dp(5))
            imageTintList=android.content.res.ColorStateList.valueOf(TvStyle.text)
            fun paint(focused: Boolean) {
                background=TvStyle.shape(this@MainActivity,if(focused) Color.WHITE else Color.TRANSPARENT,Color.TRANSPARENT,13)
                imageTintList=android.content.res.ColorStateList.valueOf(if(focused) Color.BLACK else TvStyle.text)
            }
            paint(false); setOnFocusChangeListener { _,focused -> paint(focused) }
            setOnClickListener { tvTools.confirm("清空搜索历史","清除本机保存的搜索词？",clearHistory) { library.clearSearches(); renderTvHistory() } }
        }
        tvClearHistory=clearHistory
        clearHistory.nextFocusDownId=View.NO_ID
        historyHeading.addView(clearHistory,lp(dp(28),dp(28)).apply { leftMargin=dp(6) })
        tvRightColumn?.addView(historyHeading)
        val historyScroll=ScrollView(this).apply { isVerticalScrollBarEnabled=false; isFocusable=false }
        tvHistoryScroll=historyScroll
        tvHistoryFlow=FlowLayout(this)
        historyScroll.addView(tvHistoryFlow)
        tvRightColumn?.addView(historyScroll,lp(-1,0).apply { weight=1f })
        body.addView(tvRightColumn,lp(0,android.view.ViewGroup.LayoutParams.MATCH_PARENT).apply { weight=1.2f })

        tvResultPanel=column().apply {
            visibility=View.GONE; setPadding(dp(12),dp(10),dp(12),dp(8)); background=TvStyle.panel(this@MainActivity,20)
        }
        tvResultTitle=text("",17f,white).apply {
            typeface=TvStyle.typeface(true); setPadding(0,0,0,dp(8)); isFocusable=true
        }
        tvResultPanel?.addView(tvResultTitle)
        val resultScroll=ScrollView(this).apply { isVerticalScrollBarEnabled=false; isFocusable=false }
        tvResultScroll=resultScroll
        tvResultList=column(); resultScroll.addView(tvResultList)
        tvResultPanel?.addView(resultScroll,lp(-1,0).apply { weight=1f })
        body.addView(tvResultPanel,lp(0,android.view.ViewGroup.LayoutParams.MATCH_PARENT).apply { weight=1f })
        screen.addView(body,lp(-1,0).apply { weight=1f })
        renderTvSuggests(); renderTvHistory(); applyTvLayoutMode()
        return screen
    }

    private fun applyTvLayoutMode() {
        val showingResults=tvResultQuery.isNotBlank()
        val showingSuggestions=!showingResults && tvQuery.isNotBlank() && tvSuggests.isNotEmpty()
        tvMiddleColumn?.visibility=if(showingSuggestions) View.VISIBLE else View.GONE
        tvRightColumn?.visibility=if(showingResults) View.GONE else View.VISIBLE
        tvResultPanel?.visibility=if(showingResults) View.VISIBLE else View.GONE
        wireSearchActionDown()
    }

    private fun showSystemKeyboard(view: View) {
        main.postDelayed({
            if(!view.isAttachedToWindow || !view.hasFocus()) return@postDelayed
            runCatching {
                (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .showSoftInput(view,android.view.inputmethod.InputMethodManager.SHOW_FORCED)
            }
        },180)
    }
    private fun hideSystemKeyboard() {
        runCatching {
            val view=tvQueryView ?: return
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(view.windowToken,0)
        }
    }
    private fun firstFocusableId(view: View?): Int? {
        if(view==null || view.visibility!=View.VISIBLE) return null
        if(view.isFocusable && view.id!=View.NO_ID) return view.id
        if(view is ViewGroup) for(index in 0 until view.childCount) {
            firstFocusableId(view.getChildAt(index))?.let { return it }
        }
        return null
    }
    private fun wireSearchActionDown() {
        val target=if(tvResultQuery.isNotBlank()) firstFocusableId(tvResultList)
            else if(tvMiddleColumn?.visibility==View.VISIBLE) firstFocusableId(tvSuggestList) ?: tvHistoryEntryFocus()
            else tvHistoryEntryFocus()
        listOf(tvSearchButton).forEach { view ->
            view?.nextFocusDownId=target ?: tvQueryView?.id ?: View.NO_ID
        }
    }

    /** Wipes the query box and result cards, back to the two-column search view. */
    private fun tvClearAll() {
        tvQuery=""; tvSuggests=emptyList(); tvResultQuery=""; catalog=emptyList(); hasMore=false
        updateTvQueryView(); main.removeCallbacks(tvSuggestDebounce)
        renderTvSuggests(); renderTvHistory(); applyTvLayoutMode()
        tvQueryView?.requestFocus()
    }

    private fun updateTvQueryView() {
        // EditText shows the placeholder via hint; only sync real text and keep the caret at the end.
        tvQueryView?.let { view ->
            if(view.text.toString()!=tvQuery) { view.setText(if(tvQuery.isEmpty()) "" else tvQuery); view.setSelection(tvQuery.length) }
        }
        tvQueryView?.background=tvQueryBackground(tvQueryView?.hasFocus()==true)
    }

    /** 250ms debounce, mirrors the Flutter _onQueryChanged. */
    private fun scheduleTvSuggests() {
        main.removeCallbacks(tvSuggestDebounce)
        if(tvQuery.isBlank()) { tvSuggests=emptyList(); renderTvSuggests(); return }
        main.postDelayed(tvSuggestDebounce,250)
    }

    private fun fetchTvSuggests() {
        val keyword=tvQuery.trim(); if(keyword.isBlank()) return
        tvSuggestTicket++; val ticket=tvSuggestTicket
        tvSuggestJob?.cancel(true)
        tvSuggestJob=io.submit {
            val result=runCatching { repository.suggestions(keyword) }.getOrDefault(emptyList())
            main.post { if(ticket==tvSuggestTicket && screen=="catalog" && tab==4) { tvSuggests=result; renderTvSuggests() } }
        }
    }

    private fun renderTvSuggests() {
        val list=tvSuggestList ?: return
        list.removeAllViews()
        tvSuggestTitle?.text=if(tvQuery.isBlank()) "匹配结果" else "匹配结果（${tvSuggests.size}）"
        val items=mutableListOf<View>()
        tvSuggests.forEach { name ->
            val item=button(name) { tvSubmitText(name) }.apply {
                gravity=Gravity.CENTER_VERTICAL or Gravity.START; textSize=14f; setPadding(dp(12),0,dp(12),0)
                maxLines=1; ellipsize=TextUtils.TruncateAt.END
            }
            list.addView(item,lp(-1,dp(36)).apply { bottomMargin=dp(5) }); items+=item
        }
        items.forEachIndexed { index,view ->
            view.nextFocusUpId=if(index==0) tvSearchButton?.id ?: tvQueryView?.id ?: view.id else items[index-1].id
            view.nextFocusDownId=if(index==items.lastIndex) view.id else items[index+1].id
            view.nextFocusLeftId=tvQueryView?.id ?: view.id
            view.nextFocusRightId=tvHistoryEntryFocus() ?: view.id
        }
        applyTvLayoutMode()
    }

    private fun renderTvHistory() {
        val flow=tvHistoryFlow ?: return
        flow.removeAllViews()
        val history=library.searches()
        if(history.isEmpty()) {
            tvClearHistory?.nextFocusDownId=View.NO_ID
            wireSearchActionDown()
            return
        }
        val items=mutableListOf<View>()
        history.forEach { entry ->
            val item=compactButton(entry.query) { tvSubmitText(entry.query) }
            flow.addView(item,ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,ViewGroup.LayoutParams.WRAP_CONTENT)); items+=item
        }
        items.forEachIndexed { index,view ->
            view.nextFocusLeftId=if(index==0) tvQueryView?.id ?: view.id else items[index-1].id
            view.nextFocusRightId=if(index==items.lastIndex) view.id else items[index+1].id
            view.nextFocusUpId=tvClearHistory?.id ?: view.id
            view.nextFocusDownId=view.id
        }
        tvClearHistory?.nextFocusDownId=items.firstOrNull()?.id ?: View.NO_ID
        wireSearchActionDown()
    }

    /** Right-hand target from the suggestion list: first history entry, or the clear icon
     *  when the history is empty (so → always lands somewhere meaningful). */
    private fun tvHistoryEntryFocus(): Int? {
        val flow=tvHistoryFlow ?: return null
        if(flow.childCount>0) return flow.getChildAt(0).id
        return tvClearHistory?.id
    }

    private fun renderTvResults() {
        hideLoading()
        val list=tvResultList ?: return
        if(tvResultQuery.isBlank()) { applyTvLayoutMode(); return }
        applyTvLayoutMode()
        if(catalog.isEmpty()) {
            tvResultTitle?.text="搜索结果 · $tvResultQuery"
            list.removeAllViews()
            list.addView(text("没有找到相关剧集，换个关键词试试",14f,muted).apply { setPadding(0,dp(14),0,dp(14)) })
            applyTvLayoutMode()
            tvResultTitle?.requestFocus()
            return
        }
        tvResultTitle?.text="搜索结果 · $tvResultQuery（${catalog.size}）"
        list.removeAllViews()
        val items=mutableListOf<View>()
        val count=7; val gap=dp(14)
        // The history columns are hidden in result mode, so the panel spans the full body
        // width. Use the same seven-column geometry as the main catalog; four columns here
        // made every poster roughly twice as wide as the cards on the other screens.
        val panel=tvResultPanel
        val panelWidth=panel?.width?.takeIf { it>0 }?.minus(panel.paddingLeft+panel.paddingRight)
            ?: ((resources.displayMetrics.widthPixels*.92f)-dp(30)).toInt()
        val width=((panelWidth-gap*(count-1))/count).coerceAtLeast(dp(104))
        catalog.take(40).chunked(count).forEach { rowItems ->
            val line=row(); line.gravity=Gravity.TOP
            rowItems.forEachIndexed { columnIndex,series ->
                val card=column().apply { setPadding(dp(3),dp(3),dp(3),dp(7)); focusStyle(this); contentDescription=series.title }
                val artwork=FrameLayout(this).apply { TvStyle.roundedContainer(this,14) }
                card.addView(artwork,lp(-1,((width-dp(6))/TvStyle.POSTER_ASPECT).toInt()))
                val image=ImageView(this).apply { scaleType=ImageView.ScaleType.CENTER_CROP; importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO }
                artwork.addView(image,FrameLayout.LayoutParams(-1,-1)); loadCover(image,series.cover)
                card.addView(text(series.title,14f).apply { typeface=TvStyle.typeface(true); gravity=Gravity.CENTER; maxLines=2; minLines=2; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(3),dp(6),dp(3),0) })
                val badge=series.badge.trim()
                card.addView(text(badge,11.5f,muted).apply {
                    gravity=Gravity.CENTER; maxLines=1; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(3),dp(1),dp(3),0)
                    visibility=if(badge.isBlank()) View.GONE else View.VISIBLE
                })
                card.setOnClickListener { openDetail(series) }
                card.setOnLongClickListener { quickActions(series,card); true }
                line.addView(card,lp(width,-1).apply { if(columnIndex<count-1) rightMargin=gap }); items+=card
            }
            list.addView(line,lp(-1,android.view.ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin=dp(10) })
        }
        items.forEachIndexed { index,view ->
            view.nextFocusLeftId=if(index%count==0) tvQueryView?.id ?: view.id else items[index-1].id
            view.nextFocusRightId=if(index%count==count-1 || index==items.lastIndex) view.id else items[index+1].id
            view.nextFocusUpId=if(index<count) tvSearchButton?.id ?: tvQueryView?.id ?: view.id else items[index-count].id
            view.nextFocusDownId=if(index+count<items.size) items[index+count].id else view.id
        }
        applyTvLayoutMode()
        items.firstOrNull()?.requestFocus()
    }

    /** Mirrors the Flutter _submit: pure pinyin/letters take the first suggestion's full name. */
    private fun tvSubmit() {
        var target=tvQuery.trim()
        if(target.isEmpty()) return
        if(tvSuggests.isNotEmpty() && Regex("^[a-zA-Z0-9]+$").matches(target)) target=tvSuggests.first()
        tvSubmitText(target)
    }

    /** Runs the search and shows result cards in the middle+right area (two-column mode). */
    private fun tvSubmitText(value: String) {
        val clean=value.trim(); if(clean.isEmpty() || clean.length>80) return
        tvResultQuery=clean; library.rememberSearch(clean,library.contentType); query=clean; page=1
        tvResultTitle?.text="搜索结果 · $clean"
        // Park focus on the always-visible search button BEFORE clearing the list: on
        // repeat searches focus sits on a result card, and removing that card lets
        // Android hand focus to the top nav (首页), whose focus-to-switch listener
        // leaves the search tab. The result title is still GONE at this point, so it
        // cannot take focus until applyTvLayoutMode() has shown the result panel.
        rebuildingGrid=true
        try {
            tvSearchButton?.requestFocus()
            applyTvLayoutMode()
            tvResultPanel?.requestLayout()
            tvResultTitle?.requestFocus()
        } finally { rebuildingGrid=false }
        // The panel just switched from GONE to VISIBLE, so its width is not measured yet.
        // Re-layout now so renderTvResults() can read the real panel width for card sizing.
        tvResultPanel?.requestLayout()
        work({ filterPage(repository.searchEnhanced(clean)) }, { result ->
            catalog=result.items; hasMore=result.hasMore
            if(result.warning.isNotBlank()) Toast.makeText(this,result.warning,Toast.LENGTH_LONG).show()
            renderTvResults()
        }, { problem ->
            hideLoading()
            tvResultList?.removeAllViews()
            tvResultList?.addView(text(if(problem is java.net.UnknownHostException) "无法连接内容网站" else if(problem is java.net.SocketTimeoutException) "连接超时，请重试" else "搜索失败，请重试",14f,muted).apply { setPadding(0,dp(10),0,dp(10)) })
            val retry=compactButton("重试") { tvSubmitText(clean) }
            tvResultList?.addView(retry,lp(-1,dp(TvStyle.CONTROL_REGULAR))); retry.requestFocus()
        })
    }

    private fun manageHistory(series: Series,anchor: View?) {
        tvTools.choose(series.title,listOf("继续观看",if(library.watched(series.id)) "恢复未看状态" else "标记整剧已看","删除这条记录"),anchor,{ index ->
            when(index) {
                0 -> openDetail(series,true)
                1 -> { library.setWatched(series.id,!library.watched(series.id)); catalogFocus=series.id; showCatalog() }
                2 -> tvTools.confirm("删除观看记录","删除《${series.title}》的观看进度？收藏会保留。" +
                    (if(cloudAccount.signedIn) "已登录账号时，手机端的历史也会同步删除。" else ""),anchor) {
                    library.removeHistory(series.id); cloudAccount.onLocalHistoryRemoved(setOf(series.id)); showCatalog()
                }
            }
        })
    }
    /** Favorite-page row management, mirroring manageHistory: open the detail page or
     *  remove the favorite (watch progress is kept). Reached from 管理收藏 on tab 6. */
    private fun manageFavorite(series: Series,anchor: View?) {
        tvTools.choose(series.title,listOf("打开详情","取消收藏"),anchor,{ index ->
            when(index) {
                0 -> openDetail(series,false)
                1 -> tvTools.confirm("取消收藏","取消收藏《${series.title}》？观看记录会保留。",anchor) {
                    favoriteMonitor.stop()
                    library.toggle(series)
                    cloudAccount.pushFavorite(series,false)
                    catalogFocus=""; showCatalog()
                }
            }
        })
    }
    private fun openDetail(series: Series,resume: Boolean=false,autoplay: Boolean=true) {
        // Detail is the last surface that can still surface a blocked row (deep links,
        // cached cards, related-series taps). Block it here so no path reaches a
        // filtered drama; the list surfaces already dropped it.
        if(tab!=TAB_RECOMMEND && tab!=TAB_AI_SERIES && ContentFilter.blocked(series,library.filterPortrait,library.filterThemes)) {
            tvTools.info("已过滤","《${series.title}》命中内容过滤设置（竖屏或题材），已在设置中关闭过滤后可查看。",catalogCards[series.id])
            return
        }
        // Reservation placeholders (unpublished series, reservation:xxx ids) cannot be
        // resolved by the detail API — show the reservation info instead of a dead
        // "正在加载剧集…" page.
        if(series.id.startsWith("reservation:")) {
            val publish=cloudAccount.reservationPublishText(series.id)
            tvTools.info("预约待上线","《${series.title}》\n${if(publish.isNotBlank()) publish else "上线时间待定"}\n\n上线后可在手机红果 App 观看，届时这里会显示剧集详情。",catalogCards[series.id])
            return
        }
        cancelSeriesReviews()
        pendingDetail=series; detailAutoplay=autoplay
        invalidatePage(); releaseCatalogViews(); screen="detail"; directPlayback=resume; detail=null; synopsisExpanded=false; relatedSeasons=null
        // A previously loaded detail is served at once even when the upstream
        // detail endpoint is down; the network refresh below only updates it.
        library.cachedDetail(series.id)?.let { cached ->
            detail=cached
            applyDetail(cached,resume)
            refreshDetailInBackground(series)
            return
        }
        loadDetailWithRetry(series,resume,autoplay,0)
    }
    private fun applyDetail(result: Detail,resume: Boolean) {
        library.observeFavorite(result.series.id,result.episodes.size,System.currentTimeMillis(),acknowledge=true)
        val progress=library.progress(result.series.id)
        val target=ResumePlayback.target(result.episodes,progress?.episodeId,progress?.position ?: 0,progress?.completed==true)
        episodeIndex=target.index
        episodeSection=episodeIndex/20
        if(resume) playEpisode(target.index,target.position,autoplay=detailAutoplay) else showDetail(false)
        fetchRelatedSeries(result.series)
    }
    /** Network refresh of an already-displayed (cached) detail; never disturbs the UI on failure. */
    private fun refreshDetailInBackground(series: Series) {
        val ticket=generation
        io.submit {
            val fresh=runCatching { repository.detail(series,series.contentType ?: tabContentType()) }.getOrNull()
            fresh?.let { library.cacheDetail(it) }
            main.post {
                if(fresh!=null && !isDestroyed && generation==ticket && screen=="detail" && detail?.series?.id==series.id) {
                    detail=fresh
                    if(!directPlayback) showDetail(false)
                }
            }
        }
    }
    /**
     * Resolve a series silently in the background. A failed attempt never paints a
     * "接口暂时没有响应 / 立即重试" page: the quiet loading screen stays up while the
     * next attempt is scheduled, so the viewer only ever sees a spinner or the
     * finished page. Back leaves the screen; leaving cancels the pending attempt.
     */
    private fun loadDetailWithRetry(series: Series,resume: Boolean,autoplay: Boolean,attempt: Int) {
        if(attempt==0) {
            val body=base(series.title)
            body.addView(text("正在获取剧集…",18f).apply { typeface=TvStyle.typeface(true); setPadding(0,dp(20),0,dp(6)) },lp(-2,-2))
            body.addView(TvLoadingUi.inline(this,""),lp(-2,-2))
        }
        work({ repository.detail(series,series.contentType ?: tabContentType()) }, { result ->
            library.cacheDetail(result)
            detail=result; library.observeFavorite(series.id,result.episodes.size,System.currentTimeMillis(),acknowledge=true)
            val progress=library.progress(series.id)
            val target=ResumePlayback.target(result.episodes,progress?.episodeId,progress?.position ?: 0,progress?.completed==true)
            episodeIndex=target.index
            episodeSection=episodeIndex/20
            if(resume) playEpisode(target.index,target.position,autoplay=detailAutoplay) else showDetail(false)
            fetchRelatedSeries(result.series)
        }, { problem ->
            val next=attempt+1
            val delay=com.hongguotv.core.ContentRetry.delayMs(next)
            android.util.Log.w(
                "HongguoTV",
                "Detail retry in ${delay}ms (attempt $next) series=${series.id}: ${problem.javaClass.simpleName}: ${problem.message?.take(120)}",
            )
            val retryNow=Runnable {
                detailRetryRunnable=null
                if(screen=="detail" && pendingDetail?.id==series.id) loadDetailWithRetry(series,resume,autoplay,next)
            }
            detailRetryRunnable?.let { main.removeCallbacks(it) }
            detailRetryRunnable=retryNow
            main.postDelayed(retryNow,delay)
        })
    }
    private fun showDetail(focusEpisode: Boolean) {
        invalidatePage(); releaseCatalogViews(); screen="detail"; val data=detail ?: return showCatalog()
        currentReviewSeriesId=null; currentReviewPanel=null; currentLastRowEpisodes=emptyList()
        val body=base("剧集详情")
        val scroll=ScrollView(this).apply { isVerticalScrollBarEnabled=false }; val content=column(); scroll.addView(content); body.addView(scroll,lp(-1,0).apply { weight=1f })
        val hero=row().apply {
            gravity=Gravity.TOP; setPadding(dp(18),dp(14),dp(18),dp(14)); background=TvStyle.panel(this@MainActivity,20)
        }
        val image=ImageView(this).apply { TvStyle.artwork(this,16) }; hero.addView(image,lp(dp(128),(dp(128)/TvStyle.POSTER_ASPECT).toInt()).apply { rightMargin=dp(18) }); loadCover(image,data.series.cover)
        val info=column(); hero.addView(info,lp(0,-2).apply { weight=1f })
        info.addView(text(data.series.title,28f).apply { typeface=TvStyle.titleTypeface(); letterSpacing=(-.02f); maxLines=2; ellipsize=TextUtils.TruncateAt.END })
        val metaLine=row().apply { setPadding(0,dp(6),0,dp(6)) }
        val previewOnly=data.episodes.all { it.startsWith("v1_") }
        val episodeSummary=if(previewOnly) "可播放${data.episodes.size}集" else "全${data.episodes.size}集"
        metaLine.addView(text(if(previewOnly) "可播放 ${data.episodes.size} 集" else "全 ${data.episodes.size} 集",11.5f,TvStyle.accent).apply {
            setPadding(dp(10),dp(4),dp(10),dp(4)); background=TvStyle.shape(this@MainActivity,TvStyle.accent,Color.TRANSPARENT,10)
            this.background.alpha=36
        })
        val tags=data.series.tags.trim()
        metaLine.addView(text(tags,12.5f,muted).apply {
            maxLines=1; ellipsize=TextUtils.TruncateAt.END; setPadding(dp(10),0,0,0)
            visibility=if(tags.isBlank()) View.GONE else View.VISIBLE
        },lp(0,-2).apply { weight=1f })
        info.addView(metaLine)
        val description=data.series.description.trim()
        val synopsis=if(description.isNotBlank()) text(description,14f,muted).apply {
            maxLines=if(synopsisExpanded) 20 else 2; ellipsize=TextUtils.TruncateAt.END; setLineSpacing(0f,1.18f)
        }.also { info.addView(it) } else null
        val actions=row(); actions.setPadding(0,dp(10),0,0); info.addView(actions)
        val progress=library.progress(data.series.id)
        val resumeIndex=progress?.let { data.episodes.indexOf(it.episodeId).takeIf { n -> n>=0 } } ?: 0
        val resumePosition=progress?.takeIf { !it.completed && resumeIndex==it.episodeIndex }?.position ?: 0
        val watched=library.watched(data.series.id)
        val play=addButton(actions,if(watched) "重新观看" else if(progress!=null && !progress.completed) "继续第 ${resumeIndex+1} 集" else "开始观看",true) { playEpisode(if(watched) 0 else if(progress?.completed==true) (resumeIndex+1).coerceAtMost(data.episodes.lastIndex) else resumeIndex,if(watched) 0 else resumePosition) }.apply {
            textSize=15f; setPadding(dp(18),dp(7),dp(18),dp(7)); minHeight=dp(TvStyle.CONTROL_PRIMARY)
        }
        lateinit var favorite: TextView
        favorite=addButton(actions,if(library.favorite(data.series.id)) "已收藏" else "收藏") {
            favoriteMonitor.stop()
            val saved=library.toggle(data.series)
            cloudAccount.pushFavorite(data.series,saved)
            if(saved) library.observeFavorite(data.series.id,data.episodes.size,System.currentTimeMillis(),acknowledge=true)
            favorite.text=if(saved) "已收藏" else "收藏"
        }
        if(synopsis!=null) {
            lateinit var synopsisButton: TextView
            synopsisButton=addButton(actions,if(synopsisExpanded) "收起简介" else "完整简介") {
                synopsisExpanded=!synopsisExpanded
                synopsis.maxLines=if(synopsisExpanded) 20 else 2
                synopsisButton.text=if(synopsisExpanded) "收起简介" else "完整简介"
                synopsisButton.post { synopsisButton.requestRectangleOnScreen(android.graphics.Rect(0,0,synopsisButton.width,synopsisButton.height),false) }
            }
        }
        content.addView(hero,lp(-1,-2).apply { bottomMargin=dp(10) })
        val seasonSlot=column()
        content.addView(seasonSlot,lp(-1,-2))
        content.addView(text("选集",20f).apply { typeface=TvStyle.titleTypeface(); setPadding(dp(2),0,0,dp(5)) })
        if(previewOnly) content.addView(text("完整目录正在后台重试，当前可直接播放前 ${data.episodes.size} 集",12f,muted).apply { setPadding(dp(2),0,0,dp(6)) })
        val sections=data.episodes.indices.toList().chunked(20)
        episodeSection=episodeSection.coerceIn(0,sections.lastIndex)
        val sectionRow=row()
        val sectionButtons=sections.mapIndexed { index,section ->
            val tab=compactButton("第 ${section.first()+1}—${section.last()+1} 集",index==episodeSection) {
                if(index!=episodeSection) { episodeSection=index; showDetail(true) }
            }.apply { tag="detail-episode-nav" }
            sectionRow.addView(tab,lp().apply { width=LinearLayout.LayoutParams.WRAP_CONTENT; if(index<sections.lastIndex) rightMargin=dp(6) })
            tab
        }
        // A plain horizontal LinearLayout squeezes the first partially visible group
        // into a sliver; its wrapped text then makes the whole row hundreds of dp tall
        // (351 episodes = 18 groups). Keep natural chip widths and let the row scroll.
        val sectionScroll=HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled=false
            isFocusable=false
            isFocusableInTouchMode=false
            clipToPadding=false
        }
        sectionScroll.addView(sectionRow,FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ))
        content.addView(sectionScroll,lp(-1,-2))
        sectionScroll.post {
            val selected=sectionButtons.getOrNull(episodeSection) ?: return@post
            sectionScroll.scrollTo((selected.left-dp(8)).coerceAtLeast(0),0)
        }
        val section=sections[episodeSection]
        val episodes=mutableListOf<View>()
        var lastRowViews: List<View> = emptyList()
        section.chunked(10).forEach { numbers ->
            val line=row()
            val rowItems=mutableListOf<View>()
            numbers.forEach { index ->
                val item=button("${index+1}",index==episodeIndex) { playEpisode(index,if(progress?.episodeId==data.episodes[index] && !progress.completed) progress.position else 0) }.apply {
                    textSize=13.5f; setPadding(0,0,0,0)
                    tag="detail-episode-nav"
                }
                item.contentDescription="第 ${index+1} 集"; line.addView(item,lp(0,dp(TvStyle.CONTROL_REGULAR)).apply { weight=1f; rightMargin=dp(6) }); episodes+=item; rowItems+=item
            }
            repeat(10-numbers.size) { line.addView(Space(this),lp(0,dp(TvStyle.CONTROL_REGULAR)).apply { weight=1f; rightMargin=dp(6) }) }
            content.addView(line,lp(-1,dp(TvStyle.CONTROL_PRIMARY)).apply { bottomMargin=dp(1) })
            lastRowViews=rowItems
        }
        episodes.forEachIndexed { i,v -> v.nextFocusLeftId=if(i%10==0) v.id else episodes[i-1].id; v.nextFocusRightId=if(i%10==9 || i==episodes.lastIndex) v.id else episodes[i+1].id; if(i>=10) v.nextFocusUpId=episodes[i-10].id; v.nextFocusDownId=if(i+10<episodes.size) episodes[i+10].id else v.id }
        sectionButtons.forEachIndexed { i,tab ->
            tab.nextFocusLeftId=sectionButtons[if(i==0) i else i-1].id
            tab.nextFocusRightId=sectionButtons[if(i==sectionButtons.lastIndex) i else i+1].id
            tab.nextFocusDownId=episodes[0].id
        }
        episodes.take(10).forEach { item -> item.nextFocusUpId=sectionButtons[episodeSection].id }
        renderDetailSeries={ seasons ->
            showDetailSeries(seasonSlot,seasons,data.series.id,episodeSummary,actions,sectionButtons,episodeSection)
        }
        relatedSeasons?.let { renderDetailSeries?.invoke(it) }
        val localIndex=if(episodeIndex in section) episodeIndex-section.first() else 0
        val reviewPanel=SeriesReviewPanel(
            this,
            loadAvatar={ image,url -> artwork.load(image,url,ArtworkLoader.PRIORITY_VISIBLE) },
            onToggleExpand={ reviewId ->
                reviewCache[data.series.id]?.let { state ->
                    val expanded=if(reviewId in state.expandedIds) state.expandedIds-reviewId else state.expandedIds+reviewId
                    reviewCache[data.series.id]=state.copy(expandedIds=expanded)
                    renderSeriesReviewsIfVisible(data.series.id)
                }
            },
            onLoadMore={ loadSeriesReviews(data.series.id) },
            onRetry={ loadSeriesReviews(data.series.id) },
        )
        val initialReviews=reviewCache[data.series.id] ?: SeriesReviewPanel.State(
            emptyList(),0L,0.0,0L,true,false,false,emptySet()
        )
        reviewPanel.render(initialReviews)
        content.addView(reviewPanel,lp(-1,-2).apply { topMargin=dp(22) })
        currentReviewSeriesId=data.series.id
        currentReviewPanel=reviewPanel
        currentReviewSectionAnchor=sectionButtons.getOrNull(episodeSection)?.id ?: View.NO_ID
        currentLastRowEpisodes=lastRowViews
        startSeriesReviewsIfNeeded(data.series.id)
        bindEpisodeReviewNavigation()
        if(focusEpisode) episodes.getOrNull(localIndex)?.requestFocus() else play.requestFocus()
    }
    private fun fetchRelatedSeries(series: Series) {
        relatedJob?.cancel(true)
        val scope=RequestScope()
        val local=localSeriesCandidates(series)
        relatedJob=io.submit {
            try {
                val seasons=scope.run { repository.seriesSeasons(series,local) }
                android.util.Log.i("HongguoTV","Detail seasons for ${series.id}: "+seasons.joinToString { "${it.season}/${it.series.id}/${it.group.ifBlank { "-" }}" })
                main.post {
                    if(isDestroyed || detail?.series?.id!=series.id) return@post
                    relatedSeasons=seasons
                    if(screen=="detail") renderDetailSeries?.invoke(seasons)
                }
            } catch(problem: Exception) {
                if(!Thread.currentThread().isInterrupted) {
                    android.util.Log.w("HongguoTV","Detail seasons unavailable for ${series.id}",problem)
                }
            }
        }
    }

    private fun localSeriesCandidates(series: Series): List<Series> =
        library.cachedHome(series.contentType ?: ContentType.SHORT)?.items.orEmpty() +
            library.history().map { it.series } + library.favorites()

    private var relatedJob: java.util.concurrent.Future<*>?=null
    private var relatedSeasons: List<RelatedWork>?=null
    private val reviewWorker=Executors.newSingleThreadExecutor()
    private var reviewScope: RequestScope?=null
    private var reviewFuture: java.util.concurrent.Future<*>?=null
    private var reviewGeneration=0
    private val reviewCache=object: LinkedHashMap<String,SeriesReviewPanel.State>(8,.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String,SeriesReviewPanel.State>?)=size>16
    }
    private var currentReviewSeriesId: String?=null
    private var currentReviewPanel: SeriesReviewPanel?=null
    private var currentReviewSectionAnchor: Int=View.NO_ID
    private var currentLastRowEpisodes: List<View> = emptyList()

    private fun cancelSeriesReviews() {
        reviewGeneration++
        reviewScope?.cancel(); reviewScope=null
        reviewFuture?.cancel(true); reviewFuture=null
        val loadingIds=reviewCache.entries.filter { it.value.loading }.map { it.key }
        loadingIds.forEach { id -> reviewCache[id]=reviewCache[id]!!.copy(loading=false) }
    }

    private fun startSeriesReviewsIfNeeded(seriesId: String) {
        val cached=reviewCache[seriesId]
        if(cached!=null && cached.items.isNotEmpty() && !cached.error) {
            renderSeriesReviewsIfVisible(seriesId)
            return
        }
        if(cached==null || !cached.loading) loadSeriesReviews(seriesId)
    }

    private fun loadSeriesReviews(seriesId: String) {
        val current=reviewCache[seriesId]
        if(current?.loading==true) return
        val reset=current==null || current.items.isEmpty()
        reviewScope?.cancel(); reviewFuture?.cancel(true)
        val scope=RequestScope(); reviewScope=scope
        val ticket=++reviewGeneration
        val cursor=if(reset) "" else current?.cursor.orEmpty()
        reviewCache[seriesId]=if(reset) {
            val keepCurrent=current
            SeriesReviewPanel.State(
                items=emptyList(),
                total=keepCurrent?.total ?: 0L,
                rating=keepCurrent?.rating ?: 0.0,
                ratingCount=keepCurrent?.ratingCount ?: 0L,
                hasMore=true,
                loading=true,
                error=false,
                expandedIds=keepCurrent?.expandedIds.orEmpty(),
            )
        } else current!!.copy(loading=true,error=false)
        renderSeriesReviewsIfVisible(seriesId)
        reviewFuture=reviewWorker.submit {
            try {
                val page=scope.run { repository.seriesReviews(seriesId,cursor) }
                main.post {
                    if(isDestroyed || ticket!=reviewGeneration) return@post
                    val previous=reviewCache[seriesId]
                    val existing=if(reset) emptyList() else previous?.items.orEmpty()
                    val seen=existing.mapTo(HashSet()) { it.id }
                    val merged=existing + page.items.filter { seen.add(it.id) }
                    val rating=page.rating.takeIf { it>0.0 } ?: previous?.rating ?: 0.0
                    val ratingCount=if(page.ratingCount>0L) page.ratingCount else previous?.ratingCount ?: 0L
                    val reportedTotal=if(page.total>0L) page.total else previous?.total ?: 0L
                    reviewCache[seriesId]=SeriesReviewPanel.State(
                        items=merged,
                        total=maxOf(reportedTotal,merged.size.toLong()),
                        rating=rating,
                        ratingCount=ratingCount,
                        hasMore=page.hasMore,
                        loading=false,
                        error=false,
                        expandedIds=previous?.expandedIds.orEmpty(),
                        cursor=page.cursor,
                    )
                    renderSeriesReviewsIfVisible(seriesId)
                }
            } catch(problem: Exception) {
                main.post {
                    if(isDestroyed || ticket!=reviewGeneration || !foreground) return@post
                    if(scope.isCancelled() || reviewScope!==scope) return@post
                    val previous=reviewCache[seriesId]
                    reviewCache[seriesId]=if(previous!=null && previous.items.isNotEmpty()) {
                        previous.copy(loading=false,error=true)
                    } else {
                        SeriesReviewPanel.State(emptyList(),0L,0.0,0L,true,false,true,emptySet())
                    }
                    android.util.Log.w("HongguoTV","Series reviews failed series=$seriesId: ${problem.javaClass.simpleName} ${problem.message}")
                    renderSeriesReviewsIfVisible(seriesId)
                }
            }
        }
    }

    private fun renderSeriesReviewsIfVisible(seriesId: String) {
        if(screen!="detail" || detail?.series?.id!=seriesId || currentReviewSeriesId!=seriesId) return
        val panel=currentReviewPanel ?: return
        val state=reviewCache[seriesId] ?: return
        panel.render(state)
        bindEpisodeReviewNavigation()
    }

    private fun bindEpisodeReviewNavigation() {
        val lastRow=currentLastRowEpisodes
        val panel=currentReviewPanel
        val firstReview=panel?.firstFocusView()
        lastRow.forEach { view ->
            view.nextFocusDownId=if(firstReview!=null) firstReview.id else view.id
        }
        if(panel!=null) {
            val previous=root.findViewById<View>(lastEpisodeNavFocusId)?.takeIf {
                it.tag=="detail-episode-nav" && it.isFocusable
            }
            val anchor=previous?.id ?: lastRow.firstOrNull()?.id ?: currentReviewSectionAnchor
            panel.upTargetId=if(anchor!=View.NO_ID) anchor else View.NO_ID
        }
    }


    private fun showDetailSeries(
        slot: LinearLayout,
        seasons: List<RelatedWork>,
        currentId: String,
        currentEpisodeSummary: String,
        heroActions: LinearLayout,
        episodeSectionButtons: List<View>,
        selectedEpisodeSection: Int,
    ) {
        slot.removeAllViews()
        if(seasons.size<2) return

        val header=row().apply { gravity=Gravity.CENTER_VERTICAL }
        header.addView(text("系列剧",20f).apply { typeface=TvStyle.titleTypeface() })
        val released=seasons.count { !it.upcoming }
        val upcoming=seasons.size-released
        val summary=if(upcoming>0) "已上线 $released 季 · $upcoming 季待上线" else "共 $released 季"
        header.addView(text(summary,12f,muted),lp(-2,-2).apply { leftMargin=dp(12) })
        slot.addView(header,lp(-1,-2).apply { bottomMargin=dp(5) })

        val strip=HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled=false
            isFocusable=false
            isFocusableInTouchMode=false
        }
        val line=row()
        strip.addView(line,FrameLayout.LayoutParams(-2,-2))
        slot.addView(strip,lp(-1,-2).apply { bottomMargin=dp(10) })

        val selectedSeason=seasons.indexOfFirst { it.series.id==currentId }.coerceAtLeast(0)
        val chips=seasons.map { work ->
            val current=work.series.id==currentId
            val status=when {
                current -> "本剧 · $currentEpisodeSummary"
                work.upcoming -> "待上线"
                else -> work.series.badge.trim().replace(" ","").ifBlank { "集数未知" }
            }
            val label="${work.season} · $status"
            compactButton(label,current) {
                if(!current && !work.upcoming) openDetail(work.series)
            }.apply {
                contentDescription="$label，${work.series.title}"
                line.addView(this,lp(-2,-2).apply { rightMargin=dp(6) })
            }
        }
        val heroButton=heroActions.getChildAt(0)
        val episodeButton=episodeSectionButtons[selectedEpisodeSection]
        val currentChip=chips[selectedSeason]
        for(index in 0 until heroActions.childCount) heroActions.getChildAt(index).nextFocusDownId=currentChip.id
        episodeSectionButtons.forEach { it.nextFocusUpId=currentChip.id }
        chips.forEachIndexed { index,chip ->
            chip.nextFocusUpId=heroButton.id
            chip.nextFocusDownId=episodeButton.id
            chip.nextFocusLeftId=chips[(index-1).coerceAtLeast(0)].id
            chip.nextFocusRightId=chips[(index+1).coerceAtMost(chips.lastIndex)].id
        }
    }
    private fun playEpisode(index: Int,position: Long=0,autoplay: Boolean=true,recovering: Boolean=false,autoDowngrade: Boolean=false,saveCurrent: Boolean=true,qualityOverride: Int?=null) {
        cancelSeriesReviews()
        // A RIGHT hold outlives the switch: the next episode keeps fast-forwarding
        // until the key is released.
        suspendRightHold()
        updater.interrupt()
        val request=++playbackRequest
        cancelCatalogPrefetch()
        val forceBest=forceBestOnNextPlay
        forceBestOnNextPlay=false
        val data=detail ?: return
        firstFrameWatchdog?.let { main.removeCallbacks(it) }
        firstFrameWatchdog=null
        val playbackStarted=android.os.SystemClock.elapsedRealtime()
        val previewKeyTime=if(recommendationFeedMode) recommendationKeyTime else 0L
        recommendationKeyTime=0L
        val inPlayer=screen=="player"
        val reuse=shouldReusePlaybackPlayer(
            inPlayer,player!=null,playerView!=null,recommendationFeedMode,recovering,playError,
        )
        stopDanmakuFetch()
        // 2026-12-18: a recommendation switch measures ~1 frame. Everything below that
        // does not serve the first frame is deferred to a later main-thread turn so
        // the handoff is never queued behind library/account bookkeeping.
        val hotPreview=recommendationFeedMode
        if(hotPreview) main.post { library.setWatched(data.series.id,false) }
        else library.setWatched(data.series.id,false)
        val selectedIndex=index.coerceIn(0,data.episodes.lastIndex)
        val playQuality=qualityOverride ?: if(recommendationFeedMode) recommendationQuality else library.maxQuality
        val selectedKey="${data.episodes[selectedIndex]}:$playQuality"
        // Recommendation prefetch owns preparedEpisodes; stopPrefetch() here would
        // close the stream the user is about to claim on DOWN.
        val handoff=pendingEpisode?.takeIf {
            reuse && !recommendationFeedMode && !forceBest && !autoDowngrade &&
                it.matches(selectedKey) && selectedKey !in preparedEpisodes
        }
        if(!recommendationFeedMode && handoff==null) stopPrefetch()
        if(!recommendationFeedMode) clearAiSeriesWarm()
        if(selectedIndex!=data.episodes.lastIndex) {
            nextSeasonRetryRunnable?.let { main.removeCallbacks(it) }
            nextSeasonRetryRunnable=null
            nextSeasonRetryAttempt=0
            nextSeasonJob?.cancel(true); nextSeasonJob=null
            nextSeasonPrepared=null; nextSeasonPreparedFor=null; nextSeasonProbedFor=null
            nextSeasonStarting=false; nextSeasonAwaitingStart=false
        }
        var prepared=if(!recovering) preparedEpisodes.remove(selectedKey) else null
        val prefetched=prepared?.opened
        val hot=if(reuse && prefetched!=null) listOfNotNull(standby,previousPreview).firstOrNull {
            it.video===prefetched.video && it.ready() &&
                (position==it.position || (it===previousPreview && kotlin.math.abs(position-it.position)<150L))
        } else null
        // 2026-12-19 (S621 measured): a rapid press lands before the next row's standby has
        // rendered its first frame (450 ms cadence: "rendered=false state=2" 30 ms after
        // prepare). Throwing that player away and starting a brand new one paid 463-645 ms
        // for a cold pre-decode plus 999-1024 ms to the preview frame. The standby is already
        // the right stream at the right position and is actively decoding, so adopt it
        // instead: activate its surface and let the frame it is already producing show.
        val adopt=if(hot==null && reuse && prefetched!=null) standby?.takeIf {
            it.video===prefetched.video && it.position==position && it.player.playbackState!=Player.STATE_IDLE
        } else null
        if(recommendationFeedMode && prefetched!=null && adopt==null) {
            android.util.Log.i(
                "HongguoTV",
                "Adopt skipped index=$selectedIndex reuse=$reuse hot=${hot!=null} standby=${standby!=null} " +
                    "video=${standby?.video===prefetched.video} pos=${standby?.position==position} " +
                    "state=${standby?.player?.playbackState}",
            )
        }
        // 2026-12-18 (S621 measured): a cached stream that still pays a cold pre-decode is
        // the last gap between "cached=true" and an instant switch. Log exactly which
        // condition failed so the next device run names the blocker instead of guessing.
        if(hot==null && recommendationFeedMode && prefetched!=null) {
            android.util.Log.i(
                "HongguoTV",
                "Hot handoff missed index=$selectedIndex standby=${standby!=null} previous=${previousPreview!=null} "+
                    "standbyVideo=${standby?.video===prefetched.video} previousVideo=${previousPreview?.video===prefetched.video} "+
                    "standbyReady=${standby?.ready()==true} previousReady=${previousPreview?.ready()==true} "+
                    "position=$position warmed=${prefetched.video.warmed} "+
                    "standbyPos=${standby?.position} previousPos=${previousPreview?.position} "+
                    "standbyDetail=[${standby?.readyDetail()}] previousDetail=[${previousPreview?.readyDetail()}]",
            )
        }
        // 2026-12-18: a missed hot handoff must NOT throw the parked pre-decoded
        // previews away. Rapid DOWN presses used to destroy them here and pay a full
        // cold pre-decode (~350ms) on the very next press. Keep the ones that still
        // own a stream we can hand over and only drop the leftovers.
        // 2026-12-18 (S621 measured): "still own a stream we can hand over" is not only the
        // stream we just selected. A pre-decoded preview whose stream is still in the cache
        // is a hot handoff for ANOTHER row (an UP press, or the row after a rapid second
        // press), and releasing it here made the very next press cold again
        // ("Hot handoff missed ... standby=false previous=false" in hg_b1).
        if(hot==null) {
            val keepVideo=prepared?.opened?.video
            standby?.takeIf { it.video!==keepVideo && !ownsPreparedStream(it.video) }?.let(::releasePreview)
            previousPreview?.takeIf { it.video!==keepVideo && !ownsPreparedStream(it.video) }?.let(::releasePreview)
        }
        if(saveCurrent) {
            if(hotPreview) main.post { saveProgress(); library.flush() }
            else { saveProgress(); library.flush() }
        }
        invalidatePage(cancelArtwork=!hotPreview); favoriteMonitor.stop(); releaseCatalogViews()
        // Episode switches keep the current decoder and its last rendered frame alive
        // until the next source is ready. Stopping the player up-front was the source
        // of the black screen between episodes.
        clearPlaybackPoster()
        if(reuse) {
            cancelRecovery(); tvTools.close()
            playerSidebar?.dismiss(); playerSidebar=null; speedDialog?.dismiss(); speedDialog=null
            playerListener?.let { player?.removeListener(it) }; playerListener=null
            player?.pause()
            main.removeCallbacks(seekRunnable); pendingSeek=null
        } else releasePlayer(keepRightHold=true,keepFeedCache=recommendationFeedMode)
        val previousVideo=video
        val previousHttp=playbackHttp
        // Keep the actual stream identity across rapid switches, even when an
        // intermediate request never opened. The old DataSource owns its own reads.
        val previousKey=activeEpisodeKey
        val previousTier=currentTier
        val keep=if(recommendationFeedMode) recommendationWindow().mapNotNullTo(mutableSetOf(),::recommendationStreamKey)
            else prefetchTargets(data,selectedIndex,playQuality).toSet()
        val previousStream=if(reuse && !playError && (playbackReady || recommendationFeedMode) &&
            previousVideo!=null && previousTier!=null && previousKey!=null && previousKey in keep)
            PreparedEpisode(OpenedStream(previousVideo,previousTier,currentTiers,currentTrack),previousHttp)
        else null
        activeEpisodeKey=null
        if(!hotPreview) artwork.cancelPage(clearMemory=true)
        var firstReady=true; var firstFrame=true
        // A switch that is not a hot handoff owns no handoff window, whatever the
        // previous switch left behind.
        previewHandoffActive=false
        if(!recovering) recovery.reset()
        autoRecovery=false; recoveryStableSince=0L
        readySince=0; standbyNextAt=0L; startPosition=position.coerceAtLeast(0); requestedAutoplay=autoplay
        retryPosition=startPosition
        if(autoplay) sleepStopped=false
        screen="player"; episodeIndex=selectedIndex; episodeSection=selectedIndex/20
        skipGuard.reset(); skipIntroSuppressed=false
        panel=false; playError=false; playbackReady=false; quality=""; pausedForLifecycle=!autoplay
        danmakuDurationMs=0L; danmakuPlayheadMs=0L
        // A fresh episode resets the downgrade budget; automatic/recovery retries keep it.
        if(!recovering && !autoDowngrade) {
            autoDowngrades=0
            autoQualityFallbacks=0
        }
        attemptedQuality=0; currentTrack=null; currentTier=null; currentTiers=emptyList()
        failureLearnedForAttempt=false; capabilityConfirmedForAttempt=false
        val retryWindow=if(recommendationFeedMode) emptyList() else prefetchTargets(data,selectedIndex,playQuality)
        episodeRetries.switchTo(retryWindow, selectedIndex<data.episodes.lastIndex)
        prefetchNextAt=0
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if(!reuse) {
            root.removeAllViews(); root.setBackgroundColor(Color.BLACK)
            val view=newPlaybackView(playbackSurfaceKind(Build.MODEL))
            playerView=view; root.addView(view,FrameLayout.LayoutParams(-1,-1))
            val poster=ImageView(this).apply {
                scaleType=ImageView.ScaleType.CENTER_CROP
                background=TvStyle.backdrop()
                importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            if(data.series.cover.isNotBlank()) loadCover(poster,data.series.cover)
            playbackPoster=poster
            root.addView(poster,FrameLayout.LayoutParams(-1,-1))
            if(library.danmaku) {
                danmakuOverlay=DanmakuOverlay(this).apply { restyle(currentDanmakuParams()) }
                root.addView(danmakuOverlay,danmakuLayoutParams())
            }
            playbackSpinner=TvLoadingUi.player(this)
            root.addView(playbackSpinner,FrameLayout.LayoutParams(dp(58),dp(38),Gravity.CENTER))
            hud=column().apply {
                setPadding(dp(widthDp()*.042f),dp(34),dp(widthDp()*.042f),dp(34)); background=TvStyle.playerShade()
                visibility=View.GONE
            }
            val titleRow=row()
            playbackTitle=text("",25f,Color.WHITE).apply {
                maxLines=1; ellipsize=TextUtils.TruncateAt.END
                typeface=TvStyle.titleTypeface(); letterSpacing=(-.02f)
                setShadowLayer(dp(10).toFloat(),0f,dp(3).toFloat(),Color.argb(210,0,0,0))
            }
            titleRow.addView(playbackTitle,lp(0,-2).apply { weight=1f })
            episodeBadge=text("",15f,Color.argb(238,255,255,255)).apply {
                typeface=TvStyle.typeface(true); letterSpacing=.01f
                setShadowLayer(dp(7).toFloat(),0f,dp(2).toFloat(),Color.argb(190,0,0,0))
            }
            titleRow.addView(episodeBadge,lp().apply { width=LinearLayout.LayoutParams.WRAP_CONTENT; leftMargin=dp(14) })
            hud.addView(titleRow)
            playbackSynopsis=text("",13.5f,Color.argb(226,255,255,255)).apply {
                setPadding(0,dp(8),0,0); maxLines=1; ellipsize=TextUtils.TruncateAt.END
                setShadowLayer(dp(7).toFloat(),0f,dp(2).toFloat(),Color.argb(175,0,0,0))
            }; hud.addView(playbackSynopsis)
            playbackText=text("",12.5f,Color.argb(225,244,239,228)).apply {
                setPadding(0,dp(8),0,dp(8)); visibility=View.GONE
            }; hud.addView(playbackText)
            controls=column().apply {
                setPadding(0,dp(14),0,0)
                visibility=View.GONE
            }; hud.addView(controls,lp(-1,-2))
            root.addView(ScrollView(this).apply { isVerticalScrollBarEnabled=false; addView(hud) },FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
            playerChannelButtons.clear()
            playerChannelNav=buildOverlayChannelNav(tab,playerChannelButtons,onSelect=::openChannelTab).apply {
                visibility=View.GONE
            }
            root.addView(playerChannelNav,overlayChannelNavLayout())
            // Added last so the fast-forward hint floats above video, danmaku and HUD.
            speedHint=text("",15f,Color.argb(245,255,255,255)).apply {
                gravity=Gravity.CENTER
                typeface=TvStyle.typeface(false); letterSpacing=.02f
                setShadowLayer(dp(3).toFloat(),0f,dp(1).toFloat(),Color.argb(215,0,0,0))
                visibility=View.GONE
                isFocusable=false; isClickable=false
                importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            // Top centre: a bare line of text, no box. Subtitles sit low on some
            // episodes and covered the hint when it lived in the bottom band.
            root.addView(speedHint,FrameLayout.LayoutParams(-2,dp(36),Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin=dp(16)
            })
        }
        playbackTitle.text=data.series.title
        playbackSynopsis.text=data.series.description.trim().ifBlank { data.series.tags.trim() }
        episodeBadge.text="第 ${episodeIndex+1} 集 / 共 ${data.episodes.size} 集"
        playbackText.text=if(reuse) "正在准备第 ${episodeIndex+1} 集…" else "正在获取播放地址…"
        playbackText.visibility=View.GONE
        // 2026-12-18: the controls must exist in EVERY mode - progressBar and
        // playbackPosition are lateinit and the READY callback / updatePlaybackText
        // write them unconditionally. The recommendation feed only keeps the HUD
        // hidden (showHud returns early while recommendationFeedMode), so building
        // them here costs nothing on screen and stops the feed's first frame from
        // killing the process (S621: UninitializedPropertyAccessException).
        // 2026-12-18: a HOT feed handoff already owns a built controls row (the HUD
        // stays hidden there). Rebuilding it inflated six views and re-ran focus
        // wiring on the switch turn for a control nobody can see; the frame-commit
        // callback rebuilds it afterwards, so the lateinit fields are still bound
        // before the next non-feed episode uses them.
        if(!reuse || !hotPreview || !::progressBar.isInitialized) buildPlaybackControls()
        val fastHotPreview=(hot!=null || adopt!=null) && hotPreview
        if(reuse) {
            hidePlaybackOverlay()
            playbackSpinner?.visibility=View.GONE
        }
        else { hidePlaybackOverlay(); playbackSpinner?.visibility=View.VISIBLE }
        if(fastHotPreview) {
            main.post { if(playbackRequest==request && screen=="player") showRecommendationInfo(data) }
        } else if(recommendationFeedMode) showRecommendationInfo(data) else hideRecommendationInfo()
        if(!fastHotPreview) {
            syncMediaSession()
            // 弹幕：切集重置，清空 overlay 待发射队列（旧集残余），重新拉取本集弹幕
            danmakuOverlay?.shutdown()
            if(library.danmaku && danmakuOverlay!=null) startDanmakuFetch()
        }
        val requestedId=data.episodes[episodeIndex]; val maxQuality=playQuality; val ticket=generation
        // Batched playback read (2026-11-06 event): pass the next two episodes so one
        // POST covers them; switching then costs no fresh request (the server grants
        // each identity ~1 request per host path - request economy keeps playback alive).
        val ahead=data.episodes.drop(episodeIndex+1).take(2)
        // Capability-first selection (upstream 2026-11-14 port): ONE model request yields
        // every tier; each candidate's MP4 header is read and its coded size checked
        // against the device's real decoder capabilities BEFORE the player sees it.
        // This fixes "some episodes play only ~10 seconds": boxes advertise AVC sizes
        // (portrait 1080x1920 > the 1088 height cap) they cannot actually decode.
        fun onOpened(opened: OpenedStream) {
            // Plan D: the list payloads carry no orientation, but the playback model's
            // coded size (already read from the MP4 header by openStream for the decoder
            // capability check) is the ground truth. Reject a portrait stream here, before
            // the player is created or the surface switches, so no vertical frame is ever
            // rendered; the verdict is cached so the next list load hides the drama.
            val codedWidth=opened.track?.width?.takeIf { it>0 } ?: opened.info.width
            val codedHeight=opened.track?.height?.takeIf { it>0 } ?: opened.info.height
            if(recommendationFeedMode && opened.blockedByRecommendationOrientation(library.filterPortrait)) {
                opened.close()
                closeTransport(prepared?.http)
                previousVideo?.close()
                closeTransport(previousHttp)
                skipPortrait(recommendationFeedIndex,opened,background=false)
                return
            }
            if(!recommendationFeedMode && !recommendationReturnToPreview && tab!=TAB_RECOMMEND &&
                library.filterPortrait && ContentFilter.isPortrait(codedWidth,codedHeight)) {
                opened.close()
                closeTransport(prepared?.http)
                android.util.Log.i("HongguoTV","Playback blocked portrait series=${data.series.id} size=${codedWidth}x${codedHeight}")
                library.markPortrait(data.series.id)
                val flagged=data.copy(series=data.series.copy(landscape=false))
                detail=flagged
                library.cacheDetail(flagged)
                releasePlayer()
                showDetail(true)
                tvTools.info("已过滤","《${data.series.title}》的画面为 ${codedWidth}×${codedHeight} 竖屏，已按设置拦截播放；该剧已从列表隐藏，可在设置中关闭“过滤竖屏视频”后查看。",catalogCards[data.series.id])
                return
            }
            val remote=opened.video
            video=remote
            activeEpisodeKey=if(autoDowngrade || qualityOverride!=null) null else selectedKey
            playbackHttp=prepared?.http
            quality=when {
                opened.info.isFallback -> "${opened.info.quality}（网页兜底）"
                opened.info.qualityValue>maxQuality -> "${opened.info.quality}（兼容资源）"
                else -> opened.info.quality
            }
            attemptedQuality=opened.info.qualityValue
            currentTrack=opened.track; currentTier=opened.info; currentTiers=opened.tiers
            val surfaceKind=playbackSurfaceKind(Build.MODEL)
            if(playerView?.tag!=surfaceKind) {
                android.util.Log.i(
                    "HongguoTV",
                    "Playback surface: $surfaceKind model=${Build.MODEL} " +
                        "fallback=${opened.info.isFallback} size=${opened.track?.width}x${opened.track?.height}",
                )
            }
            if(hot!=null || adopt!=null) {
                val oldPlayer=player
                val oldView=playerView
                val oldPrevious=previousPreview
                val oldStandby=standby
                analyticsListener?.let { oldPlayer?.removeAnalyticsListener(it) }
                analyticsListener=null
                val target=adopt ?: hot!!
                standby=null
                previousPreview=null
                when {
                    oldPrevious===target -> oldStandby?.let(::parkRecyclableStandby)
                    oldStandby===target -> oldPrevious?.let(::parkRecyclableStandby)
                    else -> {
                        oldPrevious?.let(::releasePreview)
                        oldStandby?.let(::releasePreview)
                    }
                }
                // The adopted decoder has not rendered yet and its view sits below the
                // active one, so hiding the active view now would expose a black frame.
                // Keep it on top until the new frame is committed (showFirstFrame()).
                val held=oldView?.takeIf {
                    adopt!=null && handoffFrame==null && root.indexOfChild(it)>root.indexOfChild(target.view)
                }
                if(adopt!=null) {
                    // 2026-12-25: name the reason whenever an adopted standby does NOT keep the
                    // outgoing frame on top; that is exactly the case that shows black.
                    android.util.Log.i(
                        "HongguoTV",
                        "Handoff frame ${if(held!=null) "held" else "skipped"} episode=${episodeIndex+1} " +
                            "oldIndex=${oldView?.let { root.indexOfChild(it) } ?: -1} " +
                            "newIndex=${root.indexOfChild(target.view)} holding=${handoffFrame!=null}",
                    )
                }
                if(held!=null) {
                    oldPlayer?.playWhenReady=false
                    retiringPlayers.add(held to oldPlayer)
                    handoffFrame=held
                    handoffFrameHeldAt=android.os.SystemClock.elapsedRealtime()
                }
                // 2026-12-25: a rapid second press keeps the frame the previous switch was
                // already holding, so the safety timeout must restart for EVERY switch that
                // runs while a frame is held - not only an adopt. Otherwise an earlier
                // press's timeout expires while the newest source is still resolving and
                // exposes black again.
                if(handoffFrame!=null) {
                    val frame=handoffFrame!!
                    handoffFrameTimeout?.let { main.removeCallbacks(it) }
                    val timeout=Runnable {
                        if(handoffFrame===frame) {
                            clearHandoffFrame()
                            drainRetiringPlayers()
                        }
                    }
                    handoffFrameTimeout=timeout
                    main.postDelayed(timeout,HANDOFF_FRAME_TIMEOUT_MS)
                }
                when {
                    held!=null -> Unit
                    recommendationFeedMode && previewReuseEnabled && previousStream!=null &&
                        oldPlayer!=null && oldView!=null &&
                        oldPlayer.playbackState!=Player.STATE_IDLE &&
                        oldView.tag==PlaybackSurfaceKind.TEXTURE_VIEW -> {
                        val ready=oldPlayer.playbackState==Player.STATE_READY
                        val parked=EpisodeStandby(
                            previousStream.opened.video,
                            oldView,
                            oldPlayer,
                            oldPlayer.currentPosition,
                            ready,
                        )
                        if(ready) {
                            oldView.visibility=View.GONE
                            previousPreview=parked
                            oldPlayer.addListener(parked)
                        } else {
                            parkRecyclableStandby(parked)
                        }
                    }
                    else -> retirePlayer(oldView,oldPlayer)
                }
                target.activate(frameResizeMode())
                player=target.player
                playerView=target.view
            } else replacePlaybackView(surfaceKind)
            val p=player ?: run {
                buildEpisodePlayer(false).also {
                    player=it; playerView?.player=it
                    it.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),true)
                    it.setHandleAudioBecomingNoisy(true)
                }
            }
            // A RIGHT hold that is still down keeps fast-forwarding in the new episode.
            val appliedSpeed=rightHold.speed(library.playbackSpeed)
            p.setPlaybackSpeed(appliedSpeed)
            if(rightHold.fastForwarding) {
                android.util.Log.i(
                    "HongguoTV",
                    "Right hold active on episode ${episodeIndex+1}: playback speed $appliedSpeed",
                )
                // A rebuilt player view starts with the hint hidden; keep it up for the hold.
                showSpeedHint(rightHoldLabel())
            }
            if(analyticsListener==null) {
                val analytics=object: AnalyticsListener {
                    override fun onVideoInputFormatChanged(
                        eventTime: AnalyticsListener.EventTime,
                        format: Format,
                        decoderReuseEvaluation: DecoderReuseEvaluation?,
                    ) {
                        val frameRate=format.frameRate
                        android.util.Log.i(
                            "HongguoTV",
                            "Video input ${format.codecs}/${format.width}x${format.height}@${frameRate}fps",
                        )
                        if(frameRate>0f) main.post {
                            // 2026-12-18: rewriting window attributes re-configures the
                            // display (S621 logged a DisplayDeviceRepository change ~186ms
                            // later). Never do it while the handoff frame still waits for
                            // its commit.
                            if(player===p && generation==ticket && !previewCommitPending)
                                applyPlaybackDisplayMode(frameRate)
                        }
                    }
                    override fun onVideoFrameProcessingOffset(
                        eventTime: AnalyticsListener.EventTime,
                        totalProcessingOffsetUs: Long,
                        frameCount: Int,
                    ) {
                        android.util.Log.i(
                            "HongguoTV",
                            "Frame offset us=$totalProcessingOffsetUs frames=$frameCount",
                        )
                    }
                    override fun onDroppedVideoFrames(
                        eventTime: AnalyticsListener.EventTime,
                        droppedFrames: Int,
                        elapsedMs: Long,
                    ) {
                        if(droppedFrames>0) {
                            android.util.Log.w("HongguoTV","Dropped video frames=$droppedFrames elapsedMs=$elapsedMs")
                        }
                    }
                    override fun onAudioUnderrun(
                        eventTime: AnalyticsListener.EventTime,
                        bufferSize: Int,
                        bufferSizeMs: Long,
                        elapsedSinceLastFeedMs: Long,
                    ) {
                        android.util.Log.w(
                            "HongguoTV",
                            "Audio underrun size=$bufferSize bufferedMs=$bufferSizeMs sinceFeedMs=$elapsedSinceLastFeedMs",
                        )
                    }
                }
                analyticsListener=analytics
                p.addAnalyticsListener(analytics)
            }
            val watchdog=Runnable {
                if(player!==p || generation!=ticket || p.currentMediaItem?.mediaId!=requestedId) return@Runnable
                // This runnable is the current watchdog; clear it even when playback
                // is paused, so resuming can arm a fresh 12s window.
                firstFrameWatchdog=null
                if(firstFrame && playbackReady && !playError && p.playbackState==Player.STATE_READY &&
                    p.isPlaying && p.currentPosition>startPosition+500) {
                    android.util.Log.w(
                        "HongguoTV",
                        "First video frame watchdog fired position=${p.currentPosition} "+
                            "state=${p.playbackState}",
                    )
                    playerFailure(PlaybackException(
                        "视频画面长时间未出现",
                        null,
                        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    ))
                }
            }
            val listener=object: Player.Listener {
                private fun active()=player===p && generation==ticket && p.currentMediaItem?.mediaId==requestedId
                private var bufferingSince=0L
                override fun onPlaybackStateChanged(state: Int) {
                    if(!active()) return
                    if(state==Player.STATE_READY) {
                        if(bufferingSince>0) {
                            android.util.Log.i(
                                "HongguoTV",
                                "Playback buffering ended stalledMs=${android.os.SystemClock.elapsedRealtime()-bufferingSince} "+
                                    "position=${p.currentPosition} buffered=${p.bufferedPosition}",
                            )
                            bufferingSince=0
                        }
                        if(!p.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
                            playerFailure(PlaybackException("资源没有可解码的视频轨道",null,PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
                            return
                        }
                        playbackReady=true
                        if(::progressBar.isInitialized) progressBar.visibility=View.VISIBLE
                        if(firstReady) { skipGuard.reset(); skipIntroSuppressed=false }
                        main.post { pollSkip() }
                        danmakuDurationMs=p.duration.takeIf { it>0 && it!=C.TIME_UNSET } ?: 0L
                        if(!recommendationFeedSwitching) playbackSpinner?.visibility=View.GONE
                        if(firstFrame && firstFrameWatchdog==null) {
                            firstFrameWatchdog=watchdog
                            main.postDelayed(watchdog, 12_000L)
                        }
                        if(firstReady) { firstReady=false; readySince=android.os.SystemClock.elapsedRealtime(); android.util.Log.i("HongguoTV","Playback ready episode=${episodeIndex+1} preloaded=${prepared!=null} reused=$reuse elapsedMs=${readySince-playbackStarted}") }
                        if(episodeIndex==data.episodes.lastIndex) prefetchNextSeason(data)
                        main.post {
                            if(recommendationFeedMode) {
                                upgradeRecommendationWarm()
                                prefetchRecommendationFeedStream()
                            } else prefetchAhead()
                        }
                        if(hud.visibility==View.VISIBLE) updatePlaybackText()
                    }
                    if(state==Player.STATE_BUFFERING) {
                        val wasPrefetching=prefetchJob?.isDone==false ||
                            recommendationStreamJobs.values.any { !it.isDone }
                        if(bufferingSince==0L) {
                            bufferingSince=android.os.SystemClock.elapsedRealtime()
                            android.util.Log.i(
                                "HongguoTV",
                                "Playback buffering started position=${p.currentPosition} buffered=${p.bufferedPosition} "+
                                    "prefetching=$wasPrefetching",
                            )
                        }
                        // 2026-12-18 (S621 measured): showFirstFrame() runs BEFORE this
                        // callback on the hot path and clears `firstFrame`, so the old
                        // `hot!=null && firstFrame` test was ALWAYS false: every handoff's
                        // first BUFFERING tick threw the next pre-decoded standby away and
                        // armed a 15s cooldown, so the next press paid a cold pre-decode
                        // (keyMs 2926 instead of ~196). The window is owned by
                        // previewHandoffActive instead.
                        if(recommendationFeedMode) {
                            // The feed's own background reader is the only thing preparing
                            // the next rows; buffering must never pause it or the standby.
                            if(wasPrefetching) android.util.Log.i(
                                "HongguoTV",
                                "Feed buffering kept prefetch: position=${p.currentPosition} buffered=${p.bufferedPosition} handoff=$previewHandoffActive",
                            )
                        } else {
                            if(!previewHandoffActive) {
                                discardStandby()
                                if(!firstReady) standbyNextAt=android.os.SystemClock.elapsedRealtime()+PREFETCH_BUFFER_PAUSE_MS
                            }
                            stopPrefetch()
                            if(!firstReady || wasPrefetching) {
                                prefetchNextAt=android.os.SystemClock.elapsedRealtime()+PREFETCH_BUFFER_PAUSE_MS
                            }
                            if(wasPrefetching) android.util.Log.i(
                                "HongguoTV",
                                "Paused episode prefetch while buffering: position=${p.currentPosition} buffered=${p.bufferedPosition}",
                            )
                        }
                    }
                    syncMediaSession()
                    if(state==Player.STATE_ENDED) {
                        saveProgress(true)
                        if(sleepTimer.episodeEnded()) stopForSleep()
                        else if(recommendationFeedMode) {
                            if(recommendationFeedSwitching || recommendationFeedPendingDirection!=0) return
                            if(!foreground || !requestedAutoplay || pausedForLifecycle ||
                                !switchRecommendationFeed(1,android.os.SystemClock.uptimeMillis())) {
                                requestedAutoplay=false; p.pause(); playbackText.text="推荐视频已播放完"
                                if(hud.visibility==View.VISIBLE) updatePlaybackText()
                                else Toast.makeText(this@MainActivity,"推荐视频已播放完",Toast.LENGTH_SHORT).show()
                            }
                        }
                        else if(foreground && requestedAutoplay && !pausedForLifecycle && autoNextEnabled() && episodeIndex<data.episodes.lastIndex) playEpisode(episodeIndex+1)
                        else if(foreground && requestedAutoplay && !pausedForLifecycle && autoNextEnabled()) continueNextSeason(p)
                        else {
                            requestedAutoplay=false; p.pause(); playbackText.text="本集已结束"
                            if(hud.visibility==View.VISIBLE) updatePlaybackText()
                            else Toast.makeText(this@MainActivity,"本集已结束",Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                override fun onRenderedFirstFrame() = showFirstFrame()
                fun showFirstFrame() {
                    if(!active()) return
                    firstFrameWatchdog?.let { main.removeCallbacks(it) }
                    firstFrameWatchdog=null
                    if(firstFrame) {
                        firstFrame=false
                        if(!recommendationFeedSwitching) playbackSpinner?.visibility=View.GONE
                        revealPlaybackVideo()
                        val event=if(hot!=null) "predecoded handoff" else if(adopt!=null) "adopted standby" else "first frame"
                        if(recommendationFeedMode) {
                            val index=recommendationFeedIndex
                            val commitToken=previewCommitToken
                            // 2026-12-18: record by the series that actually rendered, not
                            // by the row at this index. A skipped/removed row shifts the
                            // list, so the index lookup marked the WRONG drama as shown
                            // and the real one came back on a later page.
                            recommendationFeedItems.firstOrNull { it.id==data.series.id }?.let { row ->
                                library.saveShownRecommendations(recommendationQueue.recordShown(row))
                            }
                            val report=Runnable {
                                // 2026-12-18: the frame is committed now, so the main
                                // thread is free again. Only here may the next standby
                                // player be built.
                                val released=releasePreviewCommitGate(commitToken)
                                if(released) previewHandoffActive=false
                                if(active() && recommendationFeedMode) {
                                    val elapsed=if(previewKeyTime>0L) android.os.SystemClock.uptimeMillis()-previewKeyTime else -1L
                                    android.util.Log.i(
                                        "HongguoTV",
                                        "Preview frame index=$index series=${data.series.id} video=$requestedId " +
                                            "hot=${hot!=null||adopt!=null} predecoded=${hot!=null} " +
                                            "adopted=${adopt!=null} keyMs=$elapsed",
                                    )
                                }
                                // A stale callback (the user already pressed again) must
                                // not touch the newer switch's state.
                                if(!released) return@Runnable
                                // 2026-12-25: a newer press may still be waiting for its own
                                // first frame. Clearing the frame it is holding on top would
                                // expose black again, so only the newest switch may release it.
                                if(request==playbackRequest) clearHandoffFrame()
                                main.post {
                                    if(active() && recommendationFeedMode) {
                                        prefetchRecommendationFeedStream()
                                        if(standby!=null || recyclableStandby!=null) drainRetiringPlayers()
                                    } else drainRetiringPlayers()
                                    // 2026-12-18: the display mode was held back until the
                                    // handoff frame was committed; apply it now that the
                                    // panel reconfiguration cannot delay the switch.
                                    if(fastHotPreview && active()) {
                                        val rate=p.videoFormat?.frameRate?.takeIf { it>0f }
                                        if(rate!=null) applyPlaybackDisplayMode(rate)
                                    }
                                    // 2026-12-18: the hot switch skipped rebuilding the
                                    // controls row to keep the switch turn short. Bind the
                                    // lateinit transport views here, once the frame is up.
                                    if(fastHotPreview && active() && screen=="player" && !::progressBar.isInitialized)
                                        buildPlaybackControls()
                                    if(fastHotPreview && active()) {
                                        syncMediaSession()
                                        danmakuOverlay?.shutdown()
                                        if(library.danmaku && danmakuOverlay!=null) startDanmakuFetch()
                                    }
                                }
                            }
                            if(Build.VERSION.SDK_INT>=29 && root.isHardwareAccelerated) {
                                root.viewTreeObserver.registerFrameCommitCallback(report)
                                root.invalidate()
                            } else root.postOnAnimation(report)
                        } else if(hot!=null || adopt!=null || handoffFrame!=null) {
                            root.postOnAnimation {
                                main.post {
                                    // 2026-12-25: same guard as the feed branch. A rapid second
                                    // press must keep the frame it is holding until ITS source
                                    // has rendered; this older callback must not drop it.
                                    if(request==playbackRequest) {
                                        clearHandoffFrame()
                                        drainRetiringPlayers()
                                    }
                                    if(screen=="player" && !recommendationFeedMode) prefetchAhead()
                                }
                            }
                        }
                        android.util.Log.i("HongguoTV","Playback $event episode=${episodeIndex+1} preloaded=${prepared!=null} warmed=${prepared?.opened?.video?.warmed==true} reused=$reuse elapsedMs=${android.os.SystemClock.elapsedRealtime()-playbackStarted}")
                        if(!panel) hidePlaybackOverlay()
                    }
                }
                override fun onIsPlayingChanged(playing: Boolean) {
                    if(!active()) return
                    if(playing) schedulePlaybackControlsAutoHide() else cancelPlaybackControlsAutoHide()
                    recoveryStableSince=if(playing && recovery.attempts>0) android.os.SystemClock.elapsedRealtime() else 0L
                    if(playing && firstFrame && firstFrameWatchdog==null) {
                        firstFrameWatchdog=watchdog
                        main.postDelayed(watchdog, 12_000L)
                    }
                    // 2026-12-18: prefetch was only re-armed on STATE_READY and the
                    // first frame, so the short BUFFERING window after a hot handoff
                    // left the feed idle. Re-arm as soon as playback really runs.
                    if(playing) main.post {
                        // 2026-12-18: keep the handoff frame's commit callback as the only
                        // re-arm point. A second call on the next main turn was still
                        // building the standby player before the frame was on screen.
                        if(active() && recommendationFeedMode && !previewCommitPending)
                            prefetchRecommendationFeedStream()
                    }
                    if(hud.visibility==View.VISIBLE) updatePlaybackText()
                    syncMediaSession()
                }
                override fun onPlaybackParametersChanged(parameters: PlaybackParameters) { if(active()) syncMediaSession() }
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,newPosition: Player.PositionInfo,reason: Int) { if(active()) syncMediaSession() }
                override fun onPlayerError(error: PlaybackException) { if(active()) playerFailure(error) }
            }
            playerListener=listener; p.addListener(listener)
            val shouldPlay=foreground && requestedAutoplay && !pausedForLifecycle && playerSidebar==null
            if(hot!=null || adopt!=null) {
                p.playWhenReady=shouldPlay
                // 2026-12-18: from here until the handoff frame is committed nothing may
                // construct a player or touch the display mode. showFirstFrame() clears
                // the gate inside the frame-commit callback; the failsafe releases it if
                // that callback never arrives.
                if(recommendationFeedMode) {
                    // 2026-12-18: the BUFFERING tick that follows a handoff must know it
                    // is still inside the handoff window. showFirstFrame() below clears
                    // `firstFrame` first, so the listener cannot tell from that flag.
                    previewHandoffActive=true
                    armPreviewCommitGate()
                }
                // A hot handoff already has its frame on screen, so it is committed
                // immediately. An adopted standby is still decoding: let its own
                // onRenderedFirstFrame report the real switch latency instead of
                // claiming the frame at press time.
                if(hot!=null) listener.showFirstFrame()
                listener.onPlaybackStateChanged(p.playbackState)
                val frameRate=p.videoFormat?.frameRate?.takeIf { it>0f }
                (hot ?: adopt)!!.view.postOnAnimation {
                    if(player===p) {
                        android.util.Log.i("HongguoTV","Episode handoff nextVsyncMs=${android.os.SystemClock.elapsedRealtime()-playbackStarted}")
                        // 2026-12-18: switching the display mode rewrites window
                        // attributes and re-configures the panel. It used to run on the
                        // first vsync after the switch, i.e. before the handoff frame was
                        // committed. Defer it behind the commit gate.
                        if(!previewCommitPending)
                            (frameRate ?: p.videoFormat?.frameRate?.takeIf { it>0f })?.let(::applyPlaybackDisplayMode)
                    }
                }
            } else {
                p.setMediaSource(playbackSource(remote,requestedId),position.coerceAtLeast(0))
                p.playWhenReady=shouldPlay
                p.prepare()
            }
            // The new source owns the surface now. Only then detach the previous
            // stream; until this point its decoded frame stayed visible on screen.
            prunePreparedEpisodes(keep)
            if(previousStream!=null && previousKey!=null && foreground) {
                cachePreparedStream(previousKey,previousStream)
            } else {
                previousVideo?.close()
                closeTransport(previousHttp)
            }
        }
        val onFailed: (Throwable)->Unit={ problem ->
            video=null; playbackHttp=null
            previousVideo?.close()
            closeTransport(previousHttp)
            playerFailure(problem)
        }
        fun openNormally()=work({
            openStream(repository.http,repository,requestedId,maxQuality,data.contentType,
                    supportsTier={ CodecCapabilities.supports(it) },
                    metadataAhead=ahead,
                    supportsTrack={ it==null || CodecCapabilities.supports(it) },
                    learnedFailure={ CodecCapabilities.learnedFailure(it) },
                    retryLearned=forceBest,
                    seriesId=data.series.id)
                ?: throw java.io.IOException("没有电视可播放的清晰度，请稍后再试或选择其他剧集")
        }, ::onOpened, onFailed)
        if(prefetched!=null) onOpened(prefetched)
        else if(handoff==null) openNormally()
        else {
            pendingEpisode=null
            claimedEpisode=handoff
            handoff.claim { result ->
                if(claimedEpisode===handoff) claimedEpisode=null
                val discard={ result?.opened?.close(); closeTransport(result?.http) }
                val deliver={
                    if(result==null) openNormally()
                    else { prepared=result; onOpened(result.opened) }
                }
                if(isDestroyed || generation!=ticket || request!=playbackRequest || screen!="player" || detail!==data || playError ||
                    episodeIndex!=selectedIndex) discard()
                else if(foreground) deliver()
                else deferredWork=DeferredUi(deliver,discard)
            }
        }
    }
    private fun closeTransport(http: okhttp3.OkHttpClient?) {
        if(http==null) return
        // Closing an idle TLS connection can write close_notify; keep it off the UI thread.
        networkCleanup.execute { http.dispatcher.cancelAll(); http.connectionPool.evictAll(); http.dispatcher.executorService.shutdown() }
    }
    /**
     * Match the display cadence to the decoded stream. S621 exposes only 50/60Hz;
     * 25fps content on 60Hz gets a visible 3:2 cadence judder, while 50Hz is exact.
     */
    private fun applyPlaybackDisplayMode(frameRate: Float) {
        if(screen!="player" || !foreground || player==null || isFinishing || isDestroyed) return
        val targets=displayRefreshTargets(frameRate)
        if(targets.isEmpty()) { clearPlaybackDisplayMode(); return }
        @Suppress("DEPRECATION")
        val currentDisplay=if(Build.VERSION.SDK_INT>=Build.VERSION_CODES.R) display else windowManager.defaultDisplay
        val modes=currentDisplay?.supportedModes?.toList().orEmpty()
        val mode=targets.firstNotNullOfOrNull { target ->
            modes.filter { kotlin.math.abs(it.refreshRate-target)<=0.6f }
                .minByOrNull { kotlin.math.abs(it.refreshRate-target) }
        }
        if(mode==null) { clearPlaybackDisplayMode(); return }
        val attrs=window.attributes
        if(attrs.preferredDisplayModeId==mode.modeId) return
        attrs.preferredDisplayModeId=mode.modeId
        window.attributes=attrs
        android.util.Log.i("HongguoTV","Display mode ${mode.refreshRate}Hz for ${frameRate}fps video")
    }
    private fun clearPlaybackDisplayMode() {
        val attrs=window.attributes
        if(attrs.preferredDisplayModeId==0) return
        attrs.preferredDisplayModeId=0
        window.attributes=attrs
        android.util.Log.i("HongguoTV","Display mode restored to system default")
    }
    private fun prefetchKey(id: String,quality: Int)="$id:$quality"
    private fun revealPlaybackVideo() {
        val poster=playbackPoster ?: return
        val reveal=Runnable { if(playbackPoster===poster) clearPlaybackPoster() }
        if(Build.VERSION.SDK_INT>=29 && root.isHardwareAccelerated) {
            root.viewTreeObserver.registerFrameCommitCallback(reveal)
            root.invalidate()
        }
        // A paused first frame may not trigger another hardware commit by itself.
        root.postOnAnimation { root.postOnAnimation(reveal) }
    }
    private fun clearPlaybackPoster() {
        val poster=playbackPoster ?: return
        playbackPoster=null
        poster.animate().cancel()
        if(::artwork.isInitialized) artwork.cancel(poster)
        poster.setImageDrawable(null)
        (poster.parent as? android.view.ViewGroup)?.removeView(poster)
    }
    private fun newPlaybackView(kind: PlaybackSurfaceKind): PlayerView {
        val layout=if(kind==PlaybackSurfaceKind.TEXTURE_VIEW) R.layout.tv_player_texture_view else R.layout.tv_player_surface_view
        return (layoutInflater.inflate(layout,root,false) as PlayerView).apply {
            useController=false; resizeMode=frameResizeMode(); isFocusable=false
            setBackgroundColor(Color.BLACK)
            setKeepContentOnPlayerReset(true); setShutterBackgroundColor(Color.BLACK); setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
            tag=kind
        }
    }
    private fun replacePlaybackView(kind: PlaybackSurfaceKind) {
        val old=playerView
        if(old?.tag==kind) return
        val replacement=newPlaybackView(kind)
        val index=old?.let { root.indexOfChild(it).coerceAtLeast(0) } ?: 0
        old?.player=null
        if(old!=null) root.removeView(old)
        playerView=replacement
        root.addView(replacement,index,FrameLayout.LayoutParams(-1,-1))
        replacement.player=player
    }
    private fun prefetchTargets(data: Detail,index: Int,quality: Int): List<String> =
        episodeWindow(data.episodes,index,quality,VIDEO_CACHE_LIMIT)
    private inner class EpisodeStandby(var video: RemoteVideo,val view: PlayerView,val player: ExoPlayer,var position: Long,
                                       private var rendered: Boolean=false): Player.Listener {
        override fun onRenderedFirstFrame() {
            if(standby!==this) return
            rendered=true
            noteStandbyReady()
            android.util.Log.i("HongguoTV","Standby first frame preview=$recommendationFeedMode position=$position")
        }
        override fun onPlayerError(error: PlaybackException) {
            if(previousPreview===this) {
                previewReuseEnabled=false
                android.util.Log.w("HongguoTV","Previous preview disabled: ${error.errorCodeName}")
                releasePreview(this)
                return
            }
            if(recyclableStandby===this) {
                recyclableStandby=null
                previewReuseEnabled=false
                android.util.Log.w("HongguoTV","Recycled standby failed: ${error.errorCodeName}")
                releasePreview(this)
                return
            }
            if(standby!==this) return
            val hadParked=previousPreview!=null
            if(hadParked) previewReuseEnabled=false else noteStandbyFailure()
            android.util.Log.w("HongguoTV","Standby failure: ${error.errorCodeName}")
            discardStandby()
            if(hadParked && recommendationFeedMode) main.post {
                drainRetiringPlayers()
                prepareRecommendationStandby()
            }
        }
        /**
         * 2026-12-18 (v1.1.58, S621 measured): requiring STATE_READY rejected a standby that
         * had ALREADY rendered its first frame. hg_f1 index=3 logged
         * "rendered=true state=2 videoTrack=true" and still missed, while index=6 hit
         * hot=true only because its press landed 0.6 s later. A standby at position 0 keeps
         * loading towards the LoadControl's 3 s predecode target, so it sits in BUFFERING
         * long after the frame the handoff actually needs is on screen. A rendered frame
         * with a selected video track IS the instant handoff: activate() only has to show
         * the surface and let it play on.
         */
        fun ready()=rendered && player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
        /** 2026-12-18 (v1.1.58): the three ready() conditions, for the miss diagnosis. */
        fun readyDetail()="rendered=$rendered state=${player.playbackState} "+
            "videoTrack=${player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)} "+
            "buffered=${player.bufferedPosition} pos=${player.currentPosition}"
        fun reset(video: RemoteVideo,position: Long) {
            this.video=video
            this.position=position
            rendered=false
        }
        fun activate(mode: Int) {
            player.removeListener(this)
            view.visibility=View.VISIBLE
            view.alpha=1f
            view.resizeMode=mode
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),true)
            player.setHandleAudioBecomingNoisy(true)
        }
    }
    private fun retirePlayer(view: PlayerView?,old: ExoPlayer?) {
        view?.visibility=View.GONE
        old?.playWhenReady=false
        if(view!=null || old!=null) retiringPlayers.add(view to old)
    }
    private fun clearHandoffFrame() {
        val view=handoffFrame ?: return
        handoffFrame=null
        handoffFrameTimeout?.let { main.removeCallbacks(it) }
        handoffFrameTimeout=null
        view.visibility=View.GONE
        android.util.Log.i(
            "HongguoTV",
            "Handoff frame released heldMs=${android.os.SystemClock.elapsedRealtime()-handoffFrameHeldAt}",
        )
    }
    private fun drainRetiringPlayers() {
        if(retiringPlayers.isEmpty()) return
        val held=handoffFrame
        val batch=retiringPlayers.filter { held==null || it.first!==held }
        if(batch.isEmpty()) return
        retiringPlayers.removeAll(batch)
        for((view,old) in batch) {
            view?.player=null
            view?.let { root.removeView(it) }
            old?.release()
        }
    }
    private fun releaseRecyclableStandby() {
        val old=recyclableStandby ?: return
        recyclableStandby=null
        old.player.removeListener(old)
        old.view.player=null
        root.removeView(old.view)
        old.player.release()
    }
    private fun parkRecyclableStandby(old: EpisodeStandby) {
        if(!recommendationFeedMode || !foreground || isDestroyed ||
            old.view.tag!=PlaybackSurfaceKind.TEXTURE_VIEW) {
            if(previousPreview===old) previousPreview=null
            if(standby===old) standby=null
            old.player.removeListener(old)
            old.view.player=null
            root.removeView(old.view)
            old.player.release()
            return
        }
        if(old===previousPreview) previousPreview=null
        if(old===standby) standby=null
        releaseRecyclableStandby()
        old.player.removeListener(old)
        old.player.playWhenReady=false
        old.view.visibility=View.GONE
        old.view.player=old.player
        recyclableStandby=old
        android.util.Log.i(
            "HongguoTV",
            "Standby parked id=${old.video} position=${old.position}",
        )
    }
    private fun takeRecyclableStandby(): EpisodeStandby? {
        val slot=recyclableStandby ?: return null
        recyclableStandby=null
        slot.view.visibility=View.GONE
        slot.player.playWhenReady=false
        return slot
    }
    private fun discardStandby() {
        standby?.let(::releasePreview)
        previousPreview?.let(::releasePreview)
        releaseRecyclableStandby()
    }
    private fun releasePreview(old: EpisodeStandby) {
        if(standby===old) standby=null
        if(previousPreview===old) previousPreview=null
        if(recyclableStandby===old) recyclableStandby=null
        old.player.removeListener(old)
        if(recommendationFeedMode && foreground && !isDestroyed) {
            retirePlayer(old.view,old.player)
        } else {
            old.view.player=null
            root.removeView(old.view)
            old.player.release()
        }
    }
    private fun buildEpisodePlayer(predecode: Boolean): ExoPlayer {
        val renderers=androidx.media3.exoplayer.DefaultRenderersFactory(this).setEnableDecoderFallback(true)
        val load=object: DefaultLoadControl(
            androidx.media3.exoplayer.upstream.DefaultAllocator(true,C.DEFAULT_BUFFER_SEGMENT_SIZE),
            20000,40000,500,4000,24*1024*1024,
            DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS,DEFAULT_BACK_BUFFER_DURATION_MS,
            DEFAULT_RETAIN_BACK_BUFFER_FROM_KEYFRAME
        ) {
            private var waiting=predecode
            override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
                if(!parameters.playWhenReady && parameters.bufferedDurationUs>=3_000_000L && (waiting || parameters.playbackPositionUs>0)) false
                else {
                    if(parameters.playWhenReady) waiting=false
                    super.shouldContinueLoading(parameters)
                }
        }
        return ExoPlayer.Builder(this,renderers).setLoadControl(load).build()
    }
    private fun prepareStandby(remote: RemoteVideo,id: String,position: Long=0L,drainRetired: Boolean=true) {
        try {
            val recyclable=if(recommendationFeedMode) {
                takeRecyclableStandby() ?: previousPreview?.also {
                    previousPreview=null
                }
            } else null
            if(recyclable!=null) {
                val view=recyclable.view
                val next=recyclable.player
                val slot=recyclable
                try {
                    next.removeListener(slot)
                    slot.reset(remote,position)
                    standby=slot
                    view.player=next
                    next.addListener(slot)
                    next.setMediaSource(playbackSource(remote,id),position)
                    next.prepare()
                    android.util.Log.i(
                        "HongguoTV",
                        "Standby recycled id=$id position=$position warmed=${remote.warmed} "+
                            "retired=${retiringPlayers.size} rendered=${slot.ready()}",
                    )
                    drainRetiringPlayers()
                    return
                } catch(error: RuntimeException) {
                    next.removeListener(slot)
                    if(standby===slot) standby=null
                    retirePlayer(view,next)
                    android.util.Log.w("HongguoTV","Standby recycle failed; rebuilding",error)
                    drainRetiringPlayers()
                }
            }
            // 2026-12-19 (S621 measured): the MediaTek GRM exposes only 3 hardware video
            // decoder instances. Keeping the current player, the parked previous preview
            // AND a pre-decoded standby alive made the next standby's allocation fail
            // ("AcquireVdecHw no video decoder resource can be used") and ExoPlayer fell
            // back to c2.android.hevc.decoder (software), turning a 0.4 s first frame
            // into 2.2-2.8 s. The parked preview is the least valuable of the three: the
            // row it serves is already in preparedEpisodes, so UP still plays from the
            // warmed cache. Release it and any retiring player before claiming a decoder.
            previousPreview?.let(::releasePreview)
            releaseRecyclableStandby()
            drainRetiringPlayers()
            if(drainRetired) drainRetiringPlayers()
            val view=newPlaybackView(PlaybackSurfaceKind.TEXTURE_VIEW)
            val next=buildEpisodePlayer(true)
            val slot=EpisodeStandby(remote,view,next,position)
            // 2026-12-18 (v1.1.58): a READY standby that is silently replaced is the
            // difference between hot=true and a cold pre-decode. Log every build so a
            // device run can see whether the standby was rebuilt before the press.
            android.util.Log.i(
                "HongguoTV",
                "Standby prepare id=$id position=$position warmed=${remote.warmed} "+
                    "replacedReady=${standby?.ready()==true} replacedSameVideo=${standby?.video===remote}",
            )
            standby=slot
            root.addView(view,0,FrameLayout.LayoutParams(-1,-1))
            view.player=next
            next.addListener(slot)
            next.setMediaSource(playbackSource(remote,id),position)
            next.prepare()
        } catch(error: RuntimeException) {
            noteStandbyFailure()
            discardStandby()
            drainRetiringPlayers()
            android.util.Log.w("HongguoTV","Standby unavailable (failures=$standbyFailures)",error)
        }
    }
    /**
     * 2026-12-18: pre-decode failures cool down and retry (30s/60s/120s) instead of
     * turning the optimization off for the rest of the session. A successful standby
     * clears the counter.
     */
    private fun noteStandbyFailure() {
        standbyFailures=(standbyFailures+1).coerceAtMost(3)
        standbyDisabled=true
        standbyNextAt=android.os.SystemClock.elapsedRealtime()+when(standbyFailures) {
            1 -> 30_000L
            2 -> 60_000L
            else -> 120_000L
        }
    }
    private fun noteStandbyReady() {
        standbyFailures=0
        standbyDisabled=false
        // 2026-12-18 (v1.1.58): previewReuseEnabled had no path back to true, so a single
        // parked-preview error disabled the "park the stream we just left" optimization for
        // the rest of the Activity's life and every UP press stayed cold. A standby that
        // decoded proves the decoder and the surface are healthy again.
        previewReuseEnabled=true
    }
    private fun stopPrefetch() {
        val claimed=claimedEpisode
        claimedEpisode=null
        pendingEpisode=null
        prefetchEpoch++
        prefetchScope?.cancel(); prefetchScope=null
        prefetchJob?.cancel(true); prefetchJob=null
        if(claimed!=null) main.post { claimed.deliver(null) }
    }
    private fun cachePreparedStream(key: String,stream: PreparedEpisode) {
        if(key in preparedEpisodes) {
            stream.opened.close()
            closeTransport(stream.http)
            return
        }
        if(preparedEpisodes.size>=VIDEO_CACHE_LIMIT) {
            val oldest=preparedEpisodes.keys.first()
            prunePreparedEpisodes(preparedEpisodes.keys-oldest)
        }
        preparedEpisodes[key]=stream
        android.util.Log.i("HongguoTV","Cached prepared stream key=$key channel=${stream.opened.info.channel} " +
            "quality=${stream.opened.info.quality} cached=${preparedEpisodes.size}")
    }
    /** True while a cached stream still owns [video]; such a preview is a future hot handoff. */
    private fun ownsPreparedStream(video: RemoteVideo): Boolean =
        preparedEpisodes.values.any { it.opened.video===video }
    private fun prunePreparedEpisodes(keep: Set<String>) {
        // 2026-12-18 (S621 measured): a stream a pre-decoded preview still owns must NEVER be
        // released here. Releasing it destroyed the standby/previous preview together with
        // its stream, which is what turned a hot handoff into a cold pre-decode
        // ("Hot handoff missed ... standby=false previous=false" in hg_b1).
        val pinned=preparedEpisodes.entries.filter { entry ->
            standby?.video===entry.value.opened.video || previousPreview?.video===entry.value.opened.video ||
                recyclableStandby?.video===entry.value.opened.video
        }.mapTo(mutableSetOf()) { it.key }
        val iterator=preparedEpisodes.entries.iterator()
        var released=0
        while(iterator.hasNext()) {
            val entry=iterator.next()
            if(entry.key in keep || entry.key in pinned) continue
            iterator.remove()
            entry.value.opened.close()
            closeTransport(entry.value.http)
            released++
        }
        if(released>0) android.util.Log.i(
            "HongguoTV",
            "Pruned prepared streams released=$released cached=${preparedEpisodes.size} pinned=${pinned.size} keep=${keep.size}",
        )
    }
    private fun cancelPrefetch() {
        android.util.Log.i(
            "HongguoTV",
            "Prefetch cancelled feed=$recommendationFeedMode screen=$screen foreground=$foreground cached=${preparedEpisodes.size}",
        )
        discardStandby()
        drainRetiringPlayers()
        stopPrefetch()
        cancelRecommendationStreamPrefetch()
        prunePreparedEpisodes(emptySet())
        episodeRetries.switchTo(emptyList()); prefetchNextAt=0
    }
    /**
     * 2026-12-18 (S621 measured): a memory-pressure trim inside the recommendation feed.
     * Only rows the next presses cannot reach are released; the adjacent rows, the parked
     * previous row and the pre-decoded standby stay, because they are the whole point of
     * the feed's instant switch. Cancelling everything here turned "cached=5" into
     * "cached=0" and made every following press cold.
     */
    private fun trimRecommendationCache() {
        val keep=mutableSetOf<String>()
        val current=recommendationFeedIndex
        for(index in listOf(current,current+1,current-1,current+2)) {
            recommendationStreamKey(index)?.let(keep::add)
        }
        recommendationStreamScopes.keys.toList().forEach { key ->
            if(key !in keep) cancelRecommendationStreamForKey(key)
        }
        prunePreparedEpisodes(keep)
        // A trim is not a user action: re-arm the reader so the rows we just freed are
        // prepared again instead of waiting for the next first-frame callback.
        main.post { if(recommendationFeedMode && screen=="player" && foreground) prefetchRecommendationFeedStream() }
    }
    private fun recordPrefetch(success: Boolean) {
        val delay=prefetchBackoff.record(success,android.os.SystemClock.elapsedRealtime())
        if(delay>0) android.util.Log.i("HongguoTV","Background prefetch paused after misses delayMs=$delay")
    }
    private fun warmPrefetch(remote: RemoteVideo,distant: Boolean) {
        remote.warmForPlayback(recommendationWarmGoal(remote,distant))
    }
    private fun prefetchAhead() {
        if(recommendationFeedMode) return
        val data=detail ?: return
        // A series already proven vertical must not keep warming episodes that will
        // never be played; the playback guard closes the ladder on the first probe.
        if(library.filterPortrait && data.series.id in library.portraitIds()) return
        val p=player ?: return
        if(screen!="player" || !foreground || playError || sleepStopped || !playbackReady) return
        if(!p.isPlaying) return
        if(connectivity.isActiveNetworkMetered || !networkAvailable()) return
        val now=android.os.SystemClock.elapsedRealtime()
        if(episodeIndex<data.episodes.lastIndex && standby==null && !standbyDisabled && retiringPlayers.isEmpty() && now>=standbyNextAt &&
            playerView?.tag==PlaybackSurfaceKind.TEXTURE_VIEW && canSparePlaybackBandwidth(p,1_000L)) {
            val nextId=data.episodes[episodeIndex+1]
            val ready=preparedEpisodes[prefetchKey(nextId,library.maxQuality)]?.opened
            if(ready?.video?.warmed==true) prepareStandby(ready.video,nextId)
        }
        if(prefetchJob!=null) return
        if(now<prefetchNextAt || readySince==0L) return
        val quality=library.maxQuality
        val targets=prefetchTargets(data,episodeIndex,quality)
        prunePreparedEpisodes(targets.toSet())
        val key=nextEpisodeToPrepare(targets,preparedEpisodes.keys,prefetchRetries,now) ?: return
        val next=targets.firstOrNull().takeIf { episodeIndex<data.episodes.lastIndex }
        val recoverNext=episodeRetries.recoverNext(key,next)
        if(!prefetchBackoff.allows(now,recoverNext || (key==next && key !in prefetchRetries))) return
        val distant=targets.indexOf(key)>=PREFETCH_NEAR
        // Do not start another long download during the short next-episode retry gap.
        if(next!=null && key!=next && episodeRetries.needsRecovery(next)) return
        val requiredBuffer=when(targets.indexOf(key)) {
            0 -> 4_000L
            in 1 until PREFETCH_NEAR -> PREFETCH_BUFFER_NEAR_MS
            else -> PREFETCH_BUFFER_FAR_MS
        }
        if(!canSparePlaybackBandwidth(p,requiredBuffer)) return
        val epoch=++prefetchEpoch
        val startIndex=episodeIndex
        val type=data.contentType
        val scope=RequestScope(); prefetchScope=scope
        val pending=EpisodeHandoff<PreparedEpisode>(key)
        pendingEpisode=pending
        prefetchJob=prefetchWorker.submit {
            var failed=false
            val id=key.substringBeforeLast(':')
            val episodePos=data.episodes.indexOf(id)
            if(episodePos<0) failed=true else {
                val http=okhttp3.OkHttpClient.Builder()
                    .connectTimeout(5,java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(8,java.util.concurrent.TimeUnit.SECONDS)
                    .callTimeout(18,java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                var opened: OpenedStream?=null
                try {
                    val source=ContentRepository(http)
                    if(recoverNext) android.util.Log.i("HongguoTV","Next episode recovery episode=${episodePos+1}")
                    opened=scope.run {
                        PlaybackBudget.run(10_000L) {
                            openStream(http,source,id,quality,type,
                                supportsTier={ CodecCapabilities.supports(it) },
                                metadataAhead=data.episodes.drop(episodePos+1).take(2),
                                speculative=!recoverNext,
                                supportsTrack={ it==null || CodecCapabilities.supports(it) },
                                learnedFailure={ CodecCapabilities.learnedFailure(it) },
                                seriesId=data.series.id)
                        } ?: throw java.io.IOException("预加载没有可用清晰度")
                    }
                    // Publish the verified header before filling the 2 MiB prefix.
                    // A switch cancels only the speculative reads. Playback can
                    // already consume the volatile prefix with its own read scope.
                    val ready=opened
                    opened=null
                    val scheduled=main.post {
                        if(pending.deliver(PreparedEpisode(ready,http))) {
                            episodeRetries.forget(key)
                            android.util.Log.i("HongguoTV","Episode handoff accepted episode=${episodePos+1} quality=${quality}P")
                            return@post
                        }
                        if(epoch!=prefetchEpoch || screen!="player" || detail!==data ||
                            episodeIndex!=startIndex || library.maxQuality!=quality ||
                            recommendationFeedMode || key in preparedEpisodes) {
                            ready.close(); closeTransport(http)
                        } else {
                            cachePreparedStream(key,PreparedEpisode(ready,http))
                            episodeRetries.forget(key)
                            android.util.Log.i("HongguoTV","Prepared episode ${episodePos+1} quality=${quality}P progress=${preparedEpisodes.size}/${targets.size}")
                        }
                    }
                    if(scheduled) runCatching { scope.run { warmPrefetch(ready.video,distant) } }
                    else { ready.close(); closeTransport(http) }
                } catch(e: Exception) {
                    failed=true
                    if(!Thread.currentThread().isInterrupted) android.util.Log.i(
                        "HongguoTV","Episode prefetch missed episode=${episodePos+1} reason=${e.javaClass.simpleName}")
                    opened?.close(); closeTransport(http)
                }
            }
            main.post {
                if(failed && pending.deliver(null)) {
                    prefetchJob=null; prefetchScope=null
                    return@post
                }
                if(epoch!=prefetchEpoch) return@post
                pendingEpisode=null
                prefetchJob=null; prefetchScope=null
                val finished=android.os.SystemClock.elapsedRealtime()
                recordPrefetch(!failed)
                if(failed) episodeRetries.missed(key,next,recoverNext,finished)
                // Fill the adjacent slots serially, then throttle distant episodes.
                val delay=episodePrefetchDelay(targets,preparedEpisodes.keys,prefetchRetries,
                    finished,PREFETCH_NEAR,PREFETCH_COOLDOWN_MS)
                prefetchNextAt=finished+delay
                if(delay==0L || key==next) prefetchAhead()
            }
        }
    }
    private fun canSparePlaybackBandwidth(p: Player, requiredBufferMs: Long): Boolean {
        val fullyBuffered=p.duration>0 && !p.isLoading && p.bufferedPosition>=p.duration
        return fullyBuffered || p.bufferedPosition-p.currentPosition>=requiredBufferMs*p.playbackParameters.speed
    }
    private fun networkAvailable(): Boolean = connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)==true
    private fun currentPosition(): Long = pendingSeek ?: player?.currentPosition?.takeIf { playbackReady } ?: startPosition
    private fun playbackSource(remote: RemoteVideo,id: String) =
        ProgressiveMediaSource.Factory { VideoDataSource(remote) }
            .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy(1) {
                override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
                    if(needsFreshPlaybackUrl(info.exception)) C.TIME_UNSET
                    else super.getRetryDelayMsFor(info)
            })
            .createMediaSource(
                MediaItem.Builder()
                    .setMediaId(id)
                    .setUri("hongguotv://episode/$id")
                    .setMimeType(MimeTypes.VIDEO_MP4)
                    .build(),
            )
    /** Rebuild decoder/network state on the existing RemoteVideo without an error screen. */
    private fun retryPlaybackInPlace(): Boolean {
        if(!foreground || screen!="player" || !networkAvailable()) return false
        val p=player ?: return false
        val remote=video ?: return false
        val id=detail?.episodes?.getOrNull(episodeIndex) ?: return false
        firstFrameWatchdog?.let { main.removeCallbacks(it) }
        firstFrameWatchdog=null
        playError=false; autoRecovery=false; retryPending=false; recoveryStableSince=0L
        playbackReady=false
        if(panel) hidePlaybackOverlay()
        playbackText.visibility=View.GONE
        if(::progressBar.isInitialized) progressBar.visibility=View.GONE
        p.setMediaSource(playbackSource(remote,id),retryPosition.coerceAtLeast(0))
        p.playWhenReady=foreground && retryAutoplay && !sleepStopped && playerSidebar==null
        p.prepare()
        syncMediaSession()
        android.util.Log.i(
            "HongguoTV",
            "Silent playback restart at ${retryPosition}ms (attempt ${recovery.attempts}/3)",
        )
        return true
    }
    private fun cancelRecovery() {
        main.removeCallbacks(retryRunnable); main.removeCallbacks(silentRetryRunnable)
        retryPending=false; autoRecovery=false
    }
    private fun scheduleRecovery() {
        if(!foreground || screen!="player" || !playError || !autoRecovery || retryPending) return
        if(sleepStopped) {
            autoRecovery=false
            return
        }
        if(!recovery.remaining) {
            retryPending=true
            main.postDelayed(silentRetryRunnable,SILENT_RECOVERY_COOLDOWN_MS)
            return
        }
        if(!networkAvailable()) {
            if(panel) playbackText.text="网络已断开，联网后自动续播 · 第 ${episodeIndex+1} 集 ${formatTime(retryPosition)}"
            return
        }
        val delay=recovery.delayMillis ?: return
        if(panel) playbackText.text="${if(retryAutoplay) "准备恢复播放" else "准备恢复暂停位置"} · ${delay/1000f} 秒后重试 ${recovery.attempts+1}/3 · ${formatTime(retryPosition)}"
        retryPending=true; main.postDelayed(retryRunnable,delay)
    }
    private fun playerFailure(problem: Throwable) {
        // Nothing left to fast-forward: drop the hold so 2x cannot survive a failure.
        endRightHold()
        // A failed handoff owns no window any more: a later BUFFERING tick must be free
        // to drop the standby and cool the prefetch down again.
        previewHandoffActive=false
        firstFrameWatchdog?.let { main.removeCallbacks(it) }
        firstFrameWatchdog=null
        recoveryStableSince=0L
        if(playbackReady) retryPosition=currentPosition().coerceAtLeast(0)
        retryAutoplay=requestedAutoplay && !sleepStopped
        refreshPlaybackUrl=needsFreshPlaybackUrl(problem)
        player?.pause()
        saveProgress(); cancelRecovery()
        if(recommendationFeedMode && recommendationFeedSwitching) {
            activeEpisodeKey=null
            playError=true
            autoRecovery=true
            scheduleRecovery()
            return
        }
        cancelPrefetch()
        // Deterministic failure (no decodable tier on this box): retrying and
        // downgrading only reproduce it, so no auto-recovery budget / lower button.
        val noPlayableQuality=generateSequence(problem){ it.cause }.take(8).any { it is NoPlayableQualityException }
        // The scheduler already exhausted the signed sources and one identity refresh.
        // Repeating that whole round three more times only makes "playback timeout"
        // worse, so this category requires a manual retry.
        val sourceUnavailable=generateSequence(problem){ it.cause }.take(8)
            .any { it is PlaybackSourceUnavailableException }
        val decoding=problem is PlaybackException && problem.errorCode in 3000..4999
        // MediaCodecList over-reporting: the box claimed it could decode this codec/size
        // but the runtime failed. Learn the exact geometry (codec|width|height) and
        // retry one tier lower automatically instead of showing the error panel -
        // upstream 2026-11-14 capability port, fixes the ~10s-then-error episodes.
        if(!noPlayableQuality && problem is PlaybackException &&
            problem.errorCode in PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED) {
            val track=currentTrack; val tier=currentTier
            if(!failureLearnedForAttempt) {
                failureLearnedForAttempt=true
                when {
                    track!=null -> CodecCapabilities.learnFailure(track.fourcc,track.width,track.height)
                    tier!=null -> CodecCapabilities.learnFailure(tier.codec,tier.width,tier.height)
                }
            }
            if(shouldAutoDowngrade(autoDowngrades,2,currentTiers,attemptedQuality)) {
                autoDowngrades++
                android.util.Log.w("HongguoTV","Auto downgrading after decoder failure (attempt $autoDowngrades, was ${attemptedQuality}P)")
                playEpisode(episodeIndex,retryPosition,retryAutoplay,autoDowngrade=true)
                return
            }
        }
        val transient=!noPlayableQuality && !sourceUnavailable &&
            isTransientPlaybackFailure(problem) && !sleepStopped
        if(transient && recovery.remaining) {
            if(decoding && recovery.attempts>0 && autoQualityFallbacks==0) {
                val fallback=recoveryQualityFallback(attemptedQuality)
                if(fallback!=null && recovery.consume()) {
                    autoQualityFallbacks++
                    android.util.Log.w(
                        "HongguoTV",
                        "Silent quality fallback after decoder timeout: "+
                            "${attemptedQuality}P -> ${fallback}P (attempt ${recovery.attempts}/3)",
                    )
                    playEpisode(
                        episodeIndex,retryPosition,retryAutoplay,
                        recovering=true,autoDowngrade=true,qualityOverride=fallback,
                    )
                    return
                }
            }
            playError=true
            autoRecovery=true
            android.util.Log.w(
                "HongguoTV",
                "Silent playback recovery scheduled (attempt ${recovery.attempts+1}/3) "+
                    (if(problem is PlaybackException) "code=${problem.errorCodeName}" else problem.javaClass.simpleName),
            )
            scheduleRecovery()
            return
        }
        if(recommendationFeedMode && !recommendationFeedSwitching && recommendationFeedIndex>=0 &&
            foreground && requestedAutoplay && networkAvailable()) {
            skipUnavailableRecommendation(recommendationFeedIndex,problem)
            return
        }
        playError=true
        autoRecovery=true
        cancelPlaybackControlsAutoHide()
        hideRecommendationInfo()
        player?.pause(); if(::progressBar.isInitialized) progressBar.visibility=View.GONE; playbackSpinner?.visibility=View.GONE
        hidePlaybackOverlay()
        // Keep the last frame/poster on screen; no error panel or manual buttons.
        // The structured diagnostic stays in logcat for later device triage.
        val category=when {
            problem is PlaybackException -> "exo=${problem.errorCodeName}"
            sourceUnavailable -> "source-unavailable"
            problem.message?.contains("空响应")==true -> "empty${problem.message?.substringAfter("（")?.substringBefore("）")?.let { " $it" } ?: ""}"
            problem.message?.contains("注册失败")==true -> "register"
            else -> problem.javaClass.simpleName
        }
        val diag="${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} · v${BuildConfig.VERSION_NAME} · 恢复 ${recovery.attempts}/3 · $category"
        android.util.Log.w("HongguoTV","Playback failure (silent restart): ${problem.javaClass.simpleName}"+(if(problem is PlaybackException) " code=${problem.errorCodeName}" else "")+" [$diag]")
        scheduleRecovery()
    }
    private fun hidePlaybackOverlay() {
        cancelPlaybackControlsAutoHide()
        panel=false; controls.visibility=View.GONE; controls.clearFocus(); hud.visibility=View.GONE
        playerChannelNav?.visibility=if(recommendationFeedMode) View.VISIBLE else View.GONE
    }
    private fun playbackControlsMayAutoHide()=
        screen=="player" && !recommendationFeedMode && !playError && panel &&
            hud.visibility==View.VISIBLE && player?.isPlaying==true
    private fun schedulePlaybackControlsAutoHide() {
        main.removeCallbacks(autoHidePlaybackControls)
        if(playbackControlsMayAutoHide()) main.postDelayed(autoHidePlaybackControls,PLAYER_CONTROLS_AUTO_HIDE_MS)
    }
    private fun cancelPlaybackControlsAutoHide() { main.removeCallbacks(autoHidePlaybackControls) }
    /**
     * Recommendation preview stays visually separate from the normal player: title and
     * synopsis are always visible, while OK hands the current stream over to the normal
     * player HUD (episode label + MENU sidebar).
     */
    private fun showRecommendationInfo(data: Detail) {
        setPlayerChannelFocusable(false)
        val synopsis=data.series.description.trim().ifBlank { data.series.tags.trim() }
        val counts=feedCountsLine(data)
        val existing=recommendationInfo
        if(existing!=null && existing.parent===root) {
            recommendationInfoTitle?.text=data.series.title
            recommendationInfoCounts?.apply {
                text=counts
                visibility=if(counts.isBlank()) View.GONE else View.VISIBLE
            }
            recommendationInfoSynopsis?.apply {
                text=synopsis
                visibility=if(synopsis.isNotBlank()) View.VISIBLE else View.GONE
            }
            existing.visibility=View.VISIBLE
            return
        }
        existing?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        val pad=dp(widthDp()*.042f)
        val info=column().apply {
            setPadding(pad,dp(18),pad,dp(26))
            background=TvStyle.playerShade()
            isFocusable=false
            isClickable=false
        }
        // Title and counts share one line: the title takes the remaining width and
        // ellipsizes, the counts stay pinned to the right edge.
        val titleRow=row()
        val titleView=text(data.series.title,24f,Color.WHITE).apply {
            typeface=TvStyle.titleTypeface(); letterSpacing=(-.015f)
            maxLines=1; ellipsize=TextUtils.TruncateAt.END
            setShadowLayer(dp(12).toFloat(),0f,dp(3).toFloat(),Color.argb(220,0,0,0))
        }
        val countsView=text(counts,15f,Color.argb(238,255,255,255)).apply {
            maxLines=1; ellipsize=TextUtils.TruncateAt.END
            typeface=TvStyle.typeface(true); letterSpacing=.01f
            setShadowLayer(dp(8).toFloat(),0f,dp(2).toFloat(),Color.argb(190,0,0,0))
            visibility=if(counts.isBlank()) View.GONE else View.VISIBLE
        }
        val synopsisView=text(synopsis,13.5f,Color.argb(232,255,255,255)).apply {
                setPadding(0,dp(6),0,0)
                maxLines=1; ellipsize=TextUtils.TruncateAt.END
                setShadowLayer(dp(8).toFloat(),0f,dp(2).toFloat(),Color.argb(190,0,0,0))
                visibility=if(synopsis.isNotBlank()) View.VISIBLE else View.GONE
        }
        titleRow.addView(titleView,lp(0,-2).apply { weight=1f })
        titleRow.addView(countsView,lp().apply { width=LinearLayout.LayoutParams.WRAP_CONTENT; leftMargin=dp(16) })
        info.addView(titleRow)
        info.addView(synopsisView)
        root.addView(info,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        recommendationInfo=info
        recommendationInfoTitle=titleView
        recommendationInfoCounts=countsView
        recommendationInfoSynopsis=synopsisView
    }
    /**
     * Episode and season counts for the feed's info panel.
     *
     * The series channel proves the season count on the feed row and carries it here
     * through [Series.seasons]; the recommendation channel has no such proof, so it
     * shows the episode count alone rather than a guessed season number.
     */
    private fun feedCountsLine(data: Detail): String {
        val episodes=data.episodes.size
        val episodeText=if(episodes>0) "共 $episodes 集" else ""
        // The series channel proves the count on its feed row and carries it here through
        // Series.seasons; the recommendation channel has no such field, so its count
        // comes from the row's own probe. Both are proven numbers, never a guess.
        val seasons=if(data.series.seasons>0) data.series.seasons else recommendationSeasonCounts[data.series.id] ?: 0
        val seasonText=if(seasons>1) "共 $seasons 季" else ""
        return listOf(episodeText,seasonText).filter { it.isNotBlank() }.joinToString(" · ")
    }
    /**
     * Prove the season count of the row now on screen.
     *
     * One signed 相关作品 read, the same verdict the series channel uses: the cell never
     * lists the current series, so an officially tagged 第N季 sibling means this row is
     * one season of a series. A failed read proves nothing, so the count stays unknown
     * and the panel keeps showing the episode count alone.
     */
    private fun startRecommendationSeasonProbe(data: Detail) {
        val id=data.series.id
        if(data.series.seasons>0) return
        if(recommendationSeasonCounts.containsKey(id)) { refreshRecommendationCounts(data); return }
        cancelRecommendationSeasonProbe()
        val session=recommendationFeedSession
        val scope=RequestScope(); recommendationSeasonScope=scope
        recommendationSeasonJob=io.submit {
            val seasons=try {
                val rows=scope.run { repository.related(id) }
                val siblings=rows.count { it.officialSeason && it.series.id!=id }
                if(siblings>0) siblings+1 else 0
            } catch(problem: Exception) {
                android.util.Log.w("HongguoTV","Recommendation season probe failed for $id",problem)
                0
            }
            main.post {
                if(isDestroyed || session!=recommendationFeedSession || !recommendationFeedMode || screen!="player") return@post
                if(detail?.series?.id!=id) return@post
                recommendationSeasonJob=null; recommendationSeasonScope=null
                if(seasons>0) {
                    recommendationSeasonCounts[id]=seasons
                    while(recommendationSeasonCounts.size>VIDEO_CACHE_LIMIT) recommendationSeasonCounts.remove(recommendationSeasonCounts.keys.first())
                    android.util.Log.i("HongguoTV","Recommendation seasons proven id=$id seasons=$seasons")
                }
                refreshRecommendationCounts(data)
            }
        }
    }
    /** Repaint the counts line from what is proven right now; a no-op once the panel is gone. */
    private fun refreshRecommendationCounts(data: Detail) {
        val counts=feedCountsLine(data)
        recommendationInfoCounts?.apply {
            text=counts
            visibility=if(counts.isBlank()) View.GONE else View.VISIBLE
        }
    }
    private fun hideRecommendationInfo() {
        recommendationInfo?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
        recommendationInfo=null
        recommendationInfoTitle=null
        recommendationInfoCounts=null
        recommendationInfoSynopsis=null
    }
    private fun showHud() {
        if(screen!="player" || recommendationFeedMode) return
        hud.visibility=View.VISIBLE
        if(::progressBar.isInitialized) progressBar.visibility=View.VISIBLE
        playerChannelNav?.visibility=View.GONE
        updatePlaybackText()
        schedulePlaybackControlsAutoHide()
    }
    /** video-pro style transport: one play button, elapsed / scrubber / remaining. */
    private fun buildPlaybackControls() {
        controls.removeAllViews(); controls.visibility=View.GONE; sleepButton=null
        val transport=row()
        controls.addView(transport,lp(-1,dp(44)))
        val play=ImageView(this).apply {
            id=View.generateViewId(); isFocusable=true; isFocusableInTouchMode=true
            scaleType=ImageView.ScaleType.CENTER; setPadding(dp(12),dp(12),dp(12),dp(12))
            setImageResource(com.hongguotv.nativeapp.R.drawable.ic_pause)
            fun paint(focused: Boolean) {
                background=TvStyle.shape(
                    this@MainActivity,
                    if(focused) Color.WHITE else Color.argb(205,20,20,20),
                    if(focused) Color.TRANSPARENT else Color.argb(42,255,255,255),
                    22,
                )
                imageTintList=android.content.res.ColorStateList.valueOf(if(focused) Color.BLACK else Color.WHITE)
            }
            paint(false)
            setOnFocusChangeListener { _,focused -> paint(focused) }
            setOnClickListener { togglePlayback() }
        }
        transportPlay=play
        transport.addView(play,lp().apply { width=dp(44); height=dp(44) })
        playbackPosition=text("00:00",12.5f,Color.argb(232,255,255,255)).apply {
            gravity=Gravity.CENTER; setPadding(dp(16),0,0,0); typeface=TvStyle.typeface(true)
        }
        transport.addView(playbackPosition,lp().apply { width=LinearLayout.LayoutParams.WRAP_CONTENT })
        progressBar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply {
            max=1000; progressDrawable=getDrawable(com.hongguotv.nativeapp.R.drawable.tv_progress)
            progress=0; visibility=View.VISIBLE
        }
        transport.addView(progressBar,lp(0,dp(4)).apply { weight=1f; leftMargin=dp(16); rightMargin=dp(16) })
        playbackDuration=text("-00:00",12.5f,Color.argb(232,255,255,255)).apply {
            gravity=Gravity.CENTER; typeface=TvStyle.typeface(true)
        }
        transport.addView(playbackDuration,lp().apply { width=LinearLayout.LayoutParams.WRAP_CONTENT })
        val selectedChannel=playerChannelButtons.firstOrNull { it.tag=="channel:$tab" }
        play.nextFocusUpId=selectedChannel?.id ?: View.NO_ID
        playerChannelButtons.forEach { it.nextFocusDownId=play.id }
    }
    private fun updatePlaybackText() {
        val playing=player?.playWhenReady==true
        transportPlay?.setImageResource(
            if(playing) com.hongguotv.nativeapp.R.drawable.ic_pause
            else com.hongguotv.nativeapp.R.drawable.ic_play_arrow,
        )
        transportPlay?.contentDescription=if(playing) "暂停" else "播放"
        if(screen!="player" || playError) return
        playbackText.visibility=View.VISIBLE
        if(sleepStopped) { playbackText.text="定时停止已生效 · 观看位置已保存 · 按播放可继续"; return }
        if(!playbackReady) { playbackText.text=(if(!requestedAutoplay) "准备后保持暂停 · " else "")+if(video==null) "正在获取播放地址…" else "正在缓冲…"; return }
        val p=player ?: return
        val duration=p.duration.coerceAtLeast(0); val position=pendingSeek ?: p.currentPosition
        val status=mutableListOf<String>()
        if(p.playbackState==Player.STATE_BUFFERING) status+="缓冲中"
        if(p.playbackState==Player.STATE_ENDED) status+="本集已结束"
        if(sleepTimer.active) status+="定时 ${sleepTimer.label()}"
        playbackText.text=status.joinToString("  ·  ")
        playbackText.visibility=if(status.isEmpty()) View.GONE else View.VISIBLE
        playbackPosition.text=formatTime(position)
        playbackDuration.text="-"+formatTime((duration-position).coerceAtLeast(0))
        if(::progressBar.isInitialized)
            progressBar.progress=if(duration>0) (position*1000/duration).toInt().coerceIn(0,1000) else 0
    }
    private fun requestPlayback(play: Boolean) {
        requestedAutoplay=play; pausedForLifecycle=!play
        if(play) sleepStopped=false
        if(!play) { player?.pause(); retryAutoplay=false; saveProgress() }
        else if(playError) { playEpisode(episodeIndex,retryPosition,true); return }
        else if(playerSidebar==null && playerListener!=null) { if(player?.playbackState==Player.STATE_ENDED) player?.seekTo(0); player?.play() }
        if(!play) cancelPlaybackControlsAutoHide()
        if(!play) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if(hud.visibility==View.VISIBLE) updatePlaybackText()
        syncMediaSession()
    }
    private fun togglePlayback()=requestPlayback(!(if(playbackReady) player?.playWhenReady ?: requestedAutoplay else requestedAutoplay))
    private fun seekTo(position: Long) {
        val p=player ?: return; if(!playbackReady || p.duration<=0) return
        main.removeCallbacks(seekRunnable); pendingSeek=null
        val skip=currentSkipSettings()
        if(skip!=null && skip.introMs>0 && position<skip.introMs) skipIntroSuppressed=true
        p.seekTo(position.coerceIn(0,(p.duration-500).coerceAtLeast(0))); updatePlaybackText(); syncMediaSession()
    }

    /** Effective skip config for the episode on screen, or null when it should not run. */
    private fun currentSkipSettings(): com.hongguotv.core.SkipSettings? {
        val data=detail ?: return null
        if(screen!="player" || recommendationFeedMode || playError) return null
        val settings=library.skipSettings(data.series.id)
        return settings.takeIf { it.enabled }
    }

    /** Called when the episode or its skip settings change: re-arm and act on the current position. */
    private fun applySkipWindow() {
        skipGuard.reset()
        val p=player ?: return
        if(!playbackReady || p.duration<=0) return
        val skip=currentSkipSettings() ?: return
        val duration=p.duration
        val intro=if(skipIntroSuppressed) null else skipGuard.introTarget(p.currentPosition,duration,skip.segments())
        if(intro!=null) {
            p.seekTo(intro)
            Toast.makeText(this,"已跳过片头 ${com.hongguotv.core.SkipSegments.describe(skip.introMs)}",Toast.LENGTH_SHORT).show()
            return
        }
        if(skipGuard.outroDue(p.currentPosition,duration,skip.segments())) finishEpisode()
    }

    /** Intro skip check, run from the 1s tick; deliberately cheap and idempotent. */
    private fun pollSkip() {
        val p=player ?: return
        if(!playbackReady || playError || p.playbackState!=Player.STATE_READY) return
        val duration=p.duration; if(duration<=0) return
        val skip=currentSkipSettings() ?: return
        val position=p.currentPosition
        if(!skipIntroSuppressed) {
            val target=skipGuard.introTarget(position,duration,skip.segments())
            if(target!=null) {
                p.seekTo(target)
                if(hud.visibility==View.VISIBLE) updatePlaybackText()
                Toast.makeText(this,"已跳过片头 ${com.hongguotv.core.SkipSegments.describe(skip.introMs)}",Toast.LENGTH_SHORT).show()
                return
            }
        }
        if(skipGuard.outroDue(position,duration,skip.segments())) finishEpisode()
    }

    /** Outro reached: behave exactly like a natural episode end. */
    private fun finishEpisode() {
        val p=player ?: return
        saveProgress(true)
        if(sleepTimer.episodeEnded()) { stopForSleep(); return }
        val data=detail ?: return
        if(foreground && requestedAutoplay && !pausedForLifecycle && autoNextEnabled() && episodeIndex<data.episodes.lastIndex) {
            playEpisode(episodeIndex+1)
        } else if(foreground && requestedAutoplay && !pausedForLifecycle && autoNextEnabled() && episodeIndex==data.episodes.lastIndex) {
            continueNextSeason(p)
        } else {
            requestedAutoplay=false; p.pause(); playbackText.text="本集已结束"
            if(hud.visibility==View.VISIBLE) updatePlaybackText()
            else Toast.makeText(this,"本集已结束",Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Auto-advance is on when the setting is on, or while a RIGHT hold is
     * fast-forwarding: holding the key through the end of an episode must move on
     * to the next one without releasing it.
     */
    private fun autoNextEnabled()=rightHold.autoAdvances(library.autoNext)
    /** Last episode ended: only a unique official next season is auto-started. */
    private fun continueNextSeason(p: Player) {
        if(nextSeasonStarting) return
        val data=detail ?: return
        val prepared=nextSeasonPrepared
        if(prepared!=null && nextSeasonPreparedFor==data.series.id) {
            startNextSeason(prepared)
            return
        }
        nextSeasonStarting=true
        p.pause()
        playbackText.text="本季已结束 · 正在查找下一季…"
        if(hud.visibility==View.VISIBLE) updatePlaybackText()
        else Toast.makeText(this,"本季已结束，正在查找下一季…",Toast.LENGTH_SHORT).show()
        if(nextSeasonJob?.isDone==false) {
            nextSeasonAwaitingStart=true
            return
        }
        // The lookup may still need a silent retry; the season must start as soon
        // as one attempt succeeds, not only when the first one does.
        nextSeasonAwaitingStart=true
        resolveNextSeason(data,attempt=0)
    }
    /**
     * Look up the next season without ever showing an error surface. A failed
     * attempt used to end the lookup for good, so one stalled route silently
     * killed the automatic season switch. It now re-schedules itself in the
     * background until the upstream answers, the series changes, or the user
     * leaves; only a definitive "no next season" answer stops the season.
     */
    private fun resolveNextSeason(data: Detail,attempt: Int) {
        val seriesId=data.series.id
        val contentType=data.contentType
        nextSeasonProbedFor=seriesId
        nextSeasonRetryRunnable?.let { main.removeCallbacks(it) }
        nextSeasonRetryRunnable=null
        nextSeasonJob?.cancel(true)
        nextSeasonJob=null
        nextSeasonJob=relatedWorker.submit {
            val outcome=runCatching {
                val work=repository.nextSeason(data.series)
                work?.let { repository.detail(it.series,contentType) }
            }
            if(Thread.currentThread().isInterrupted) return@submit
            main.post {
                if(isDestroyed || detail?.series?.id!=seriesId) return@post
                val next=outcome.getOrNull()
                if(next==null) {
                    val problem=outcome.exceptionOrNull()
                    // A real answer ("this season has no next season") is final; a
                    // failed lookup is not, so retry it quietly.
                    if(problem==null) {
                        nextSeasonProbedFor=null
                        nextSeasonRetryAttempt=0
                        if(nextSeasonAwaitingStart) {
                            nextSeasonAwaitingStart=false
                            nextSeasonStarting=false
                            requestedAutoplay=false
                            playbackText.text="本季已结束"
                            if(hud.visibility==View.VISIBLE) updatePlaybackText()
                            else Toast.makeText(this,"本季已结束",Toast.LENGTH_SHORT).show()
                        }
                        return@post
                    }
                    val delay=com.hongguotv.core.ContentRetry.delayMs(attempt+1)
                    nextSeasonRetryAttempt=attempt+1
                    nextSeasonProbedFor=null
                    android.util.Log.w(
                        "HongguoTV",
                        "Next season retry in ${delay}ms (attempt ${attempt+1}) series=$seriesId: "+
                            "${problem.javaClass.simpleName}: ${problem.message?.take(120)}",
                    )
                    val retry=Runnable {
                        nextSeasonRetryRunnable=null
                        if(isDestroyed || screen!="player" || detail?.series?.id!=seriesId || !autoNextEnabled() || !foreground) {
                            // Nothing to resume into (left the player, backgrounded, or
                            // auto-next switched off): release the "looking for next
                            // season" latch so the next playback starts a fresh lookup
                            // instead of waiting on a retry that will never come.
                            nextSeasonRetryAttempt=0
                            nextSeasonProbedFor=null
                            nextSeasonStarting=false
                            nextSeasonAwaitingStart=false
                            return@Runnable
                        }
                        resolveNextSeason(data,attempt+1)
                    }
                    nextSeasonRetryRunnable?.let { main.removeCallbacks(it) }
                    nextSeasonRetryRunnable=retry
                    main.postDelayed(retry,delay)
                    return@post
                }
                nextSeasonRetryRunnable?.let { main.removeCallbacks(it) }
                nextSeasonRetryRunnable=null
                nextSeasonRetryAttempt=0
                if(nextSeasonPreparedFor==seriesId) return@post
                nextSeasonPrepared=next
                nextSeasonPreparedFor=seriesId
                android.util.Log.i("HongguoTV","Next season ready series=${next.series.id} title=${next.series.title}")
                if(nextSeasonAwaitingStart) {
                    nextSeasonAwaitingStart=false
                    startNextSeason(next)
                }
            }
        }
    }
    /** Resolve the next season while the final episode is still playing. */
    private fun prefetchNextSeason(data: Detail) {
        if(!autoNextEnabled() || nextSeasonStarting || nextSeasonAwaitingStart) return
        if(nextSeasonPreparedFor==data.series.id && nextSeasonPrepared!=null) return
        if(nextSeasonProbedFor==data.series.id) return
        if(nextSeasonRetryRunnable!=null) return
        if(nextSeasonJob?.isDone==false) return
        nextSeasonProbedFor=data.series.id
        resolveNextSeason(data,attempt=nextSeasonRetryAttempt)
    }
    private fun startNextSeason(next: Detail) {
        nextSeasonAwaitingStart=false
        if(next.episodes.isEmpty()) {
            nextSeasonProbedFor=null
            nextSeasonStarting=false
            requestedAutoplay=false
            playbackText.text="本季已结束"
            if(hud.visibility==View.VISIBLE) updatePlaybackText()
            return
        }
        if(!foreground || !requestedAutoplay || pausedForLifecycle || !autoNextEnabled()) {
            nextSeasonStarting=false
            playbackText.text="本季已结束"
            if(hud.visibility==View.VISIBLE) updatePlaybackText()
            return
        }
        android.util.Log.i("HongguoTV","Next season autoplay series=${next.series.id} title=${next.series.title} episodes=${next.episodes.size}")
        nextSeasonRetryRunnable?.let { main.removeCallbacks(it) }
        nextSeasonRetryRunnable=null
        nextSeasonRetryAttempt=0
        nextSeasonJob?.cancel(true); nextSeasonJob=null
        nextSeasonPrepared=null; nextSeasonPreparedFor=null; nextSeasonProbedFor=null
        nextSeasonStarting=false; nextSeasonAwaitingStart=false
        pendingDetail=next.series; detailAutoplay=true
        detail=next
        library.cacheDetail(next)
        episodeIndex=0; episodeSection=0
        directPlayback=true
        requestedAutoplay=true
        playEpisode(0,autoplay=true,saveCurrent=false)
    }
    private fun skipEpisode(direction: Int,keyTime: Long=0L) {
        if(!foreground || screen!="player") return
        if(recommendationFeedMode) { switchRecommendationFeed(direction,keyTime); return }
        val count=detail?.episodes?.size ?: return
        val target=episodeIndex+direction
        if(target !in 0 until count) {
            Toast.makeText(this,if(direction<0) "已经是第一集" else "已经是最后一集",Toast.LENGTH_SHORT).show()
            return
        }
        playEpisode(target)
    }
    private fun syncMediaSession() {
        if(!foreground || screen!="player") { mediaSession.deactivate(); return }
        val data=detail ?: return; val p=player
        val state=when {
            playError -> android.media.session.PlaybackState.STATE_ERROR
            sleepStopped || !requestedAutoplay || (p!=null && !p.playWhenReady) -> android.media.session.PlaybackState.STATE_PAUSED
            p==null || !playbackReady || p.playbackState==Player.STATE_BUFFERING -> android.media.session.PlaybackState.STATE_BUFFERING
            p.playbackState==Player.STATE_ENDED -> android.media.session.PlaybackState.STATE_STOPPED
            p.isPlaying -> android.media.session.PlaybackState.STATE_PLAYING
            else -> android.media.session.PlaybackState.STATE_PAUSED
        }
        val hasPrevious=if(recommendationFeedMode) recommendationFeedIndex>0 else episodeIndex>0
        val hasNext=if(recommendationFeedMode) recommendationFeedIndex<recommendationFeedItems.lastIndex || recommendationFeedHasMore else episodeIndex<data.episodes.lastIndex
        mediaSession.update(data.series.title,episodeIndex,p?.duration?.coerceAtLeast(0) ?: 0,currentPosition(),library.playbackSpeed,state,hasPrevious,hasNext)
    }
    private fun stopForSleep() {
        sleepStopped=true; requestedAutoplay=false; retryAutoplay=false; pausedForLifecycle=true
        cancelRecovery(); player?.pause(); saveProgress()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        playbackText.text="定时停止已生效 · 观看位置已保存 · 按播放可继续"
        if(hud.visibility==View.VISIBLE) updatePlaybackText()
        syncMediaSession()
        Toast.makeText(this,"定时停止已生效",Toast.LENGTH_LONG).show()
    }
    private fun showSleepPicker(anchor: TextView) {
        val labels=listOf("关闭定时停止","15 分钟后","30 分钟后","60 分钟后","90 分钟后","本集播完","再播完 3 集","再播完 5 集")
        tvTools.choose("定时停止 · ${sleepTimer.label()}",labels,anchor,{ choice ->
            when(choice) { 0 -> sleepTimer.cancel(); in 1..4 -> sleepTimer.afterMinutes(listOf(15,30,60,90)[choice-1]); else -> sleepTimer.afterEpisodes(listOf(1,3,5)[choice-5]) }
            if(anchor.tag!="playback-settings") anchor.text="定时 ${sleepTimer.label()}"; updatePlaybackText()
        })
    }
    private fun frameResizeMode()=when(library.frameMode) {
        VideoFrameMode.FIT -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        VideoFrameMode.ZOOM -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        VideoFrameMode.FILL -> androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
    }
    private fun showFramePicker(anchor: TextView,inPlayer: Boolean) {
        tvTools.choose("全局画面模式",listOf("完整画面 · 保留比例与全部内容","等比铺满 · 会裁掉部分画面与字幕","拉伸铺满 · 画面比例会改变"),anchor,{ index ->
            library.frameMode=VideoFrameMode.entries[index]; playerView?.resizeMode=frameResizeMode()
            if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "画面 " else "画面模式  ·  ")+library.frameMode.label
        })
    }
    private fun seek(direction: Int,repeat: Int) {
        val p=player ?: return; if(!playbackReady) return
        val duration=p.duration; if(duration<=0) return
        val step=if(repeat>4) 30000 else 10000
        pendingSeek=((pendingSeek ?: p.currentPosition)+direction*step).coerceIn(0,(duration-500).coerceAtLeast(0))
        main.removeCallbacks(seekRunnable); main.postDelayed(seekRunnable,250); updatePlaybackText()
    }
    private fun startRightHold() {
        cancelRightHoldTimer()
        rightHold.press()
        val runnable=Runnable {
            rightHoldRunnable=null
            if(!rightHold.fire()) return@Runnable
            if(screen!="player" || playError || recommendationFeedMode) {
                // Nothing to speed up (left the player / failed / preview feed):
                // drop the gesture so a later ACTION_UP settles as a plain tap.
                rightHold.cancel()
                return@Runnable
            }
            // Mid-switch (no player yet): keep the hold, the new episode picks up
            // 2x when its source opens.
            val p=player ?: return@Runnable
            if(panel) hidePlaybackOverlay()
            p.setPlaybackSpeed(RightHold.SPEED)
            showSpeedHint(rightHoldLabel())
            android.util.Log.i("HongguoTV","Right long-press: playback speed 2x")
        }
        rightHoldRunnable=runnable
        main.postDelayed(runnable,RightHold.DELAY_MS)
    }
    private fun cancelRightHoldTimer() {
        rightHoldRunnable?.let { main.removeCallbacks(it) }
        rightHoldRunnable=null
    }
    private fun rightHoldLabel()="▶▶ ${PlaybackSpeed.label(RightHold.SPEED)} 快进"
    /**
     * Bare text at the top centre while fast-forwarding. It stays for the whole
     * hold (including episode switches) and fades out on release.
     */
    private fun showSpeedHint(label: String) {
        val hint=speedHint ?: return
        hint.text=label
        hint.animate().cancel()
        hint.alpha=1f
        hint.visibility=View.VISIBLE
        main.removeCallbacks(hideSpeedHint)
    }
    private fun fadeOutSpeedHint() {
        val hint=speedHint ?: return
        if(hint.visibility!=View.VISIBLE) return
        hint.animate().alpha(0f).setDuration(220).withEndAction {
            if(hint.alpha==0f) hint.visibility=View.GONE
        }.start()
    }
    private fun clearSpeedHint() {
        main.removeCallbacks(hideSpeedHint)
        speedHint?.animate()?.cancel()
        speedHint?.visibility=View.GONE
    }
    /**
     * Abandon the gesture without restoring speed: the player is going away or is
     * not usable, so there is nothing left to restore.
     */
    private fun cancelRightHold() {
        cancelRightHoldTimer()
        rightHold.cancel()
        clearSpeedHint()
    }
    /**
     * Episode/season switch: the gesture (pending timer or active 2x) stays alive
     * while RIGHT is still down, so the next episode starts at 2x and keeps
     * fast-forwarding until release.
     */
    private fun suspendRightHold() {
        if(rightHold.fastForwarding) android.util.Log.i("HongguoTV","Right hold carried over episode switch: ${RightHold.SPEED}x")
    }
    private fun restoreRightHoldSpeed() {
        val p=player ?: return
        p.setPlaybackSpeed(library.playbackSpeed)
        showSpeedHint("已恢复 ${PlaybackSpeed.label(library.playbackSpeed)} 倍速")
        main.removeCallbacks(hideSpeedHint)
        main.postDelayed(hideSpeedHint,SPEED_HINT_RESTORE_MS)
        android.util.Log.i("HongguoTV","Right long-press released: playback speed ${library.playbackSpeed}")
    }
    private fun endRightHold() {
        cancelRightHoldTimer()
        val wasFastForwarding=rightHold.fastForwarding
        rightHold.cancel()
        if(wasFastForwarding) restoreRightHoldSpeed()
    }
    /** ACTION_UP: true when the press must settle as a +10s tap. */
    private fun releaseRightHold(): Boolean {
        cancelRightHoldTimer()
        val wasFastForwarding=rightHold.fastForwarding
        val tap=rightHold.release()
        if(wasFastForwarding) restoreRightHoldSpeed()
        return tap
    }
    private fun showPanel() {
        if(playError) return
        endRightHold()
        panel=true
        controls.visibility=View.VISIBLE
        playerChannelNav?.visibility=if(recommendationFeedMode) View.VISIBLE else View.GONE
        showHud()
        transportPlay?.requestFocus()
    }
    /** Hand the preview stream to the normal player without reopening the source. */
    private fun enterNormalPlaybackFromRecommendation() {
        if(!recommendationFeedMode || screen!="player") return
        recommendationFeedMode=false
        recommendationReturnToPreview=true
        previewHandoffActive=false
        cancelRecommendationSelection()
        discardStandby()
        // Keep the recommendation page/detail jobs alive: cancelling an in-flight
        // next-page request would advance the server cursor without appending its
        // items, and BACK must return to an intact feed.
        cancelRecommendationStreamPrefetch()
        cancelRecommendationForeground()
        hideRecommendationInfo()
        buildPlaybackControls()
        setPlayerChannelFocusable(true)
        if(library.danmaku && danmakuOverlay!=null && danmakuJob?.isDone!=false) startDanmakuFetch()
        showPanel()
        syncMediaSession()
    }
    /** Restore the preview chrome for the feed item that is still playing. */
    private fun returnToRecommendationPreview() {
        val data=detail ?: run { exitRecommendationFeed(); return }
        recommendationReturnToPreview=false
        recommendationFeedMode=true
        recommendationFeedLoading=false
        previewHandoffActive=false
        stopPrefetch()
        discardStandby()
        recommendationNavigation.clear()
        recommendationFeedPendingDirection=0
        playbackSpinner?.visibility=View.GONE
        hidePlaybackOverlay()
        showRecommendationInfo(data)
        syncMediaSession()
        prefetchRecommendationFeedWindow()
    }
    /** 弹幕开关（播放中即时生效：开=挂层+拉真实数据，关=卸层）。 */
    private fun toggleDanmakuInPlayer() {
        library.danmaku=!library.danmaku
        if(library.danmaku) {
            if(danmakuOverlay==null) {
                danmakuOverlay=DanmakuOverlay(this).apply { restyle(currentDanmakuParams()) }
                root.addView(danmakuOverlay,root.indexOfChild(hud.parent as View).coerceAtLeast(1),danmakuLayoutParams())
                startDanmakuFetch()
            }
            Toast.makeText(this,"弹幕已开启",Toast.LENGTH_SHORT).show()
        } else {
            stopDanmakuFetch()
            danmakuOverlay?.let { root.removeView(it) }
            danmakuOverlay=null
            Toast.makeText(this,"弹幕已关闭",Toast.LENGTH_SHORT).show()
        }
    }
    /** 弹幕只绘制在顶部的数行内；限制 View 高度，避免透明层每帧参与全屏合成。 */
    private fun danmakuLayoutParams()=FrameLayout.LayoutParams(-1,(resources.displayMetrics.heightPixels*.45f).toInt(),Gravity.TOP)
    /** 后台持续拉取真实弹幕：同时跟随时间与服务端列表游标，网络失败重试不退出。
     *  旧实现一次性预取全部窗口后 break——短剧 7.5s 拉完就再无新弹幕（播到一半弹幕消失）、
     *  一页失败整个循环退出（有时没弹幕）、切集瞬间在途数据被丢（开局弹幕闪现即失）。 */
    private fun startDanmakuFetch() {
        val data=detail ?: return
        val videoId=data.episodes.getOrNull(episodeIndex) ?: return
        val seriesId=data.series.id
        stopDanmakuFetch()
        android.util.Log.i("HongguoTV","Danmaku fetch start episode=$videoId series=$seriesId")
        danmakuJob=io.submit {
            Thread.interrupted()
            android.util.Log.i("HongguoTV","Danmaku job running thread=${Thread.currentThread().name} episode=$videoId")
            val fetchPlan=DanmakuFetchPlan()
            val seen=mutableSetOf<String>()
            val seenTexts=DanmakuTextDeduper()
            var failures=0
            var emptyPageRetries=0
            try {
                while(!Thread.currentThread().isInterrupted) {
                    val duration=danmakuDurationMs
                    if(duration<=0L) {
                        Thread.sleep(500L)
                        continue
                    }
                    val request=fetchPlan.request()
                    val page=try {
                        repository.danmakuPage(videoId,seriesId,request.timeMs,duration,request.cursor,emptyPageRetries)
                    } catch(e: Exception) {
                        if(emptyPageRetries in 1 until DANMAKU_EMPTY_PAGE_RETRIES) emptyPageRetries++
                        failures++
                        val delayMs=minOf(15_000L,2_000L*failures)
                        android.util.Log.w(
                            "HongguoTV",
                            "Danmaku retry episode=$videoId window=${request.timeMs/1000}s attempt=$failures in=${delayMs}ms ${e.javaClass.simpleName}: ${e.message}",
                            if(failures==1) e else null,
                        )
                        Thread.sleep(delayMs)
                        continue
                    }
                    failures=0
                    // The comment API can answer HTTP 200 with an empty data_list while
                    // common_list_info.total still reports comments. Treating that as
                    // the end of the episode makes the whole danmaku layer disappear
                    // until the next episode. Retry the same window before advancing.
                    if(page.isEmptyButHasComments() && emptyPageRetries<DANMAKU_EMPTY_PAGE_RETRIES) {
                        emptyPageRetries++
                        val delayMs=minOf(8_000L,1_000L shl (emptyPageRetries-1))
                        android.util.Log.w(
                            "HongguoTV",
                            "Danmaku empty page episode=$videoId window=${request.timeMs/1000}s "+
                                "total=${page.total} retry=$emptyPageRetries/$DANMAKU_EMPTY_PAGE_RETRIES "+
                                "in=${delayMs}ms",
                        )
                        Thread.sleep(delayMs)
                        continue
                    }
                    emptyPageRetries=0
                    val fresh=buildList {
                        for(item in page.items) {
                            if(!seen.add(item.id)) continue
                            if(!seenTexts.isNew(item.text)) continue
                            add(item)
                        }
                    }
                    if(fresh.size<page.items.size) android.util.Log.i("HongguoTV","Danmaku deduplicated raw=${page.items.size} unique=${fresh.size}")
                    if(fresh.isNotEmpty()) {
                        val batch=fresh.map { it.timeMs to it.text }
                        android.util.Log.i("HongguoTV","Danmaku append episode=$videoId count=${batch.size} range=${batch.minOf { it.first }/1000}..${batch.maxOf { it.first }/1000}s")
                        main.post {
                            if(danmakuOverlay!=null && screen=="player" && detail?.series?.id==seriesId &&
                                detail?.episodes?.getOrNull(episodeIndex)==videoId) {
                                danmakuOverlay?.append(batch)
                            }
                        }
                    }
                    val advance=fetchPlan.next(page,danmakuPlayheadMs,duration)
                    android.util.Log.i("HongguoTV","Danmaku window=${request.timeMs/1000}s items=${fresh.size} next=${page.nextCursorMs/1000}s cursor=${page.cursor.isNotEmpty()} more=${page.hasMore} duration=${duration/1000}s")
                    if(advance==null) {
                        android.util.Log.i("HongguoTV","Danmaku fetch reached duration episode=$videoId window=${request.timeMs/1000}s duration=${duration/1000}s")
                        break
                    }
                    if(advance.waitMs>0) Thread.sleep(advance.waitMs)
                }
            } catch(e: InterruptedException) {
            } catch(e: Throwable) {
                android.util.Log.e("HongguoTV","Danmaku worker failed episode=$videoId",e)
            } finally {
                Thread.interrupted()
            }
        }
    }
    private fun stopDanmakuFetch() {
        danmakuJob?.cancel(true); danmakuJob=null
    }
    /** 弹幕样式摘要（设置页与菜单共用）。 */
    private fun danmakuStyleSummary() =
        "${DanmakuPrefs.sizeLabel(library.danmakuSize)} · ${DanmakuPrefs.speedLabel(library.danmakuSpeed)} · ${DanmakuPrefs.rowsLabel(library.danmakuRows)} · ${DanmakuPrefs.alphaLabel(library.danmakuAlpha)}"
    private fun currentDanmakuParams() =
        DanmakuOverlay.Params(DanmakuPrefs.size(library.danmakuSize),DanmakuPrefs.travelSec(library.danmakuSpeed),DanmakuPrefs.rows(library.danmakuRows),library.danmakuAlpha)
    /** 弹幕样式一页式面板（设置页与播放菜单共用）：四项同屏，点档位即时生效，面板不关闭。 */
    private fun showDanmakuStylePicker(anchor: TextView,inPlayer: Boolean) {
        tvTools.close()
        val content=column().apply { setPadding(dp(6),dp(2),dp(6),dp(4)) }
        content.addView(text("选择后立即生效，按完成退出。",12f,muted).apply { setPadding(dp(2),0,0,dp(4)) })
        val titles=mutableListOf<TextView>()
        val lines=mutableListOf<LinearLayout>()
        fun addRow(title: String,count: Int,current: Int,label: (Int)->String,pick: (Int)->Unit): List<TextView> {
            val heading=text(title,14f,muted).apply { setPadding(0,dp(10),0,dp(6)) }
            titles+=heading; content.addView(heading)
            val line=row(); lines+=line; content.addView(line)
            var selected=current
            val views=mutableListOf<TextView>()
            fun repaint()=views.forEachIndexed { i,v ->
                TvStyle.paintChip(v,v.isFocused,i==selected)
            }
            // 行首占位（1 份）：与行尾对称保持整组居中；标题左缘对齐到它。
            line.addView(View(this),LinearLayout.LayoutParams(0,1,1f))
            for(index in 0 until count) {
                val view=text(label(index),13.5f).apply { gravity=Gravity.CENTER; setPadding(dp(10),dp(5),dp(10),dp(5)); minHeight=dp(TvStyle.CONTROL_COMPACT) }
                view.id=View.generateViewId(); view.isFocusable=true
                view.setOnFocusChangeListener { _,_ -> repaint() }
                view.setOnClickListener { if(selected!=index) { selected=index; pick(index); repaint() } }
                // 按钮间隔 12dp 固定边距；权重 6 维持收窄后的按钮宽度量级。
                line.addView(view,LinearLayout.LayoutParams(0,-2,6f).apply { if(index>0) leftMargin=dp(8) })
                views+=view
            }
            line.addView(View(this),LinearLayout.LayoutParams(0,1,1f))
            repaint()
            return views
        }
        val sizeRow=addRow("字号",DanmakuPrefs.textSizes.size,library.danmakuSize,{ DanmakuPrefs.sizeLabel(it) }) { library.danmakuSize=it; afterDanmakuStyleChange(anchor,inPlayer) }
        addRow("速度",DanmakuPrefs.travelSecs.size,library.danmakuSpeed,{ DanmakuPrefs.speedLabel(it) }) { library.danmakuSpeed=it; afterDanmakuStyleChange(anchor,inPlayer) }
        addRow("行数",DanmakuPrefs.rowCounts.size,library.danmakuRows,{ DanmakuPrefs.rowsLabel(it) }) { library.danmakuRows=it; afterDanmakuStyleChange(anchor,inPlayer) }
        addRow("透明度",DanmakuPrefs.alphas.size,library.danmakuAlpha,{ DanmakuPrefs.alphaLabel(it) }) { library.danmakuAlpha=it; afterDanmakuStyleChange(anchor,inPlayer) }
        val dialog=AlertDialog.Builder(this).setTitle("弹幕样式")
            .setView(ScrollView(this).apply { isVerticalScrollBarEnabled=false; addView(content) })
            .setPositiveButton("完成",null).create()
        dialog.setOnDismissListener { if(anchor.isAttachedToWindow) { anchor.requestFocus(); if(inPlayer) showHud() } }
        dialog.show()
        // 标题与按钮组左缘对齐：测量行首占位实际宽度，统一设为标题左 padding。
        content.post {
            val lead=lines.firstOrNull()?.getChildAt(0)?.width ?: 0
            if(lead>0) titles.forEach { it.setPadding(lead,dp(10),0,dp(6)) }
        }
        sizeRow[library.danmakuSize.coerceIn(0,sizeRow.lastIndex)].requestFocus()
    }
    /** 档位变化后：热更新渲染层 + 刷新设置页摘要。 */
    private fun afterDanmakuStyleChange(anchor: TextView,inPlayer: Boolean) {
        danmakuOverlay?.restyle(currentDanmakuParams())
        if(anchor.tag!="playback-settings" && anchor.isAttachedToWindow) anchor.text="弹幕样式  ·  ${danmakuStyleSummary()}"
        if(inPlayer) showHud()
    }
    private fun showSpeedPicker(anchor: TextView,inPlayer: Boolean=true) {        if(speedDialog!=null) return
        val speeds=PlaybackSpeed.options
        val selected=speeds.indexOf(library.playbackSpeed)
        val dialog=TvDialogUi.choice(this,"全局默认倍速",speeds.map(PlaybackSpeed::label),selected,onChoice={ index ->
                library.playbackSpeed=speeds[index]
                if(inPlayer) player?.setPlaybackSpeed(library.playbackSpeed)
                if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "倍速 " else "默认倍速  ·  ")+PlaybackSpeed.label(library.playbackSpeed)
                if(inPlayer) updatePlaybackText()
            })
        speedDialog=dialog
        dialog.setOnDismissListener {
            speedDialog=null
            if(anchor.isAttachedToWindow) { anchor.requestFocus(); if(inPlayer) showHud() }
        }
        dialog.show()
    }
    private fun showQualityPicker(anchor: TextView,inPlayer: Boolean) {
        val options=PlaybackQuality.options
        val dialog=TvDialogUi.choice(this,"分辨率上限（清晰度还取决于片源码率）",options.map { "${it}P" },options.indexOf(library.maxQuality),onChoice={ index ->
                val target=options[index]; val changed=library.maxQuality!=target
                library.maxQuality=target
                if(anchor.tag!="playback-settings") anchor.text=(if(inPlayer) "画质 " else "分辨率上限  ·  ")+"${target}P"
                if(changed) {
                    forceBestOnNextPlay=true
                    if(inPlayer) playEpisode(episodeIndex,currentPosition(),player?.playWhenReady ?: requestedAutoplay)
                }
            })
        dialog.setOnDismissListener { if(anchor.isAttachedToWindow) anchor.requestFocus() }
        dialog.show()
    }
    private fun actualQualityText(): String {
        return actualQualityLabel(quality,currentTrack,currentTier)
    }
    private fun showPlayerSidebar(
        anchor: View?,
        initial: PlayerSidebarTab,
        overlayWasVisible: Boolean=hud.visibility==View.VISIBLE,
    ) {
        endRightHold()
        val data=detail ?: return
        if(playerSidebar!=null) return
        val ticket=generation
        requestedAutoplay=player?.playWhenReady ?: requestedAutoplay
        player?.pause(); saveProgress()
        var resumeOnClose=true
        val next=PlayerSidebar(this,PlayerSidebarState(
            data.series.title,data.series.cover,
            data.series.description.ifBlank { data.series.tags },
            data.episodes.size,episodeIndex,
            library.playbackSpeed,library.maxQuality,actualQualityText(),library.frameMode,
            library.danmaku,library.danmakuSize,library.danmakuSpeed,library.danmakuRows,library.danmakuAlpha,
            sleepTimer.label(),library.skipSettings(data.series.id),data.series.id,
            favorite=library.favorite(data.series.id),queued=library.queued(data.series.id),
        ),::loadCover,
            { current,view,located -> tvTools.episodePicker(data.episodes.size,current,view,located) },
            { selected ->
                if(selected==episodeIndex) playerSidebar?.dismiss()
                else { resumeOnClose=false; playerSidebar?.dismiss(); playEpisode(selected,autoplay=requestedAutoplay) }
            },
            { work,anchor ->
                when {
                    work.upcoming -> tvTools.info(
                        "待上线",
                        "《${work.series.title}》\n${work.season.ifBlank { "本剧" }}尚未上线，上线后可从手机红果 App 观看。",
                        anchor,
                    )
                    work.series.id==data.series.id -> playerSidebar?.dismiss()
                    else -> {
                        resumeOnClose=false
                        playerSidebar?.dismiss()
                        openDetail(work.series,resume=true,autoplay=requestedAutoplay)
                    }
                }
            },
            // The sidebar's library actions return the new state so the panel can
            // repaint its own label without a re-render (which would move focus).
            { togglePlaybackFavorite(data) },
            {
                val added=library.toggleLater(data.series)
                Toast.makeText(this,if(added) "已加入稍后观看" else "已移出稍后观看",Toast.LENGTH_SHORT).show()
                added
            },
            { value ->
                library.playbackSpeed=value; player?.setPlaybackSpeed(value); updatePlaybackText()
            },
            { value ->
                if(library.maxQuality!=value) {
                    val position=currentPosition()
                    val autoplay=requestedAutoplay
                    resumeOnClose=false
                    playerSidebar?.dismiss()
                    library.maxQuality=value
                    forceBestOnNextPlay=true
                    playEpisode(episodeIndex,position,autoplay)
                }
            },
            { mode ->
                library.frameMode=mode; playerView?.resizeMode=frameResizeMode()
            },
            { enabled ->
                if(library.danmaku!=enabled) toggleDanmakuInPlayer()
            },
            { index ->
                library.danmakuSize=index
                danmakuOverlay?.restyle(currentDanmakuParams())
            },
            { index ->
                library.danmakuSpeed=index
                danmakuOverlay?.restyle(currentDanmakuParams())
            },
            { index ->
                library.danmakuRows=index
                danmakuOverlay?.restyle(currentDanmakuParams())
            },
            { index ->
                library.danmakuAlpha=index
                danmakuOverlay?.restyle(currentDanmakuParams())
            },
            { value ->
                val next=value.normalized()
                val changed=library.skipSettings(data.series.id)!=next
                library.setSkipSettings(data.series.id,next)
                if(changed) {
                    skipIntroSuppressed=false
                    applySkipWindow()
                }
            },
            { intro,anchor,done ->
                val current=currentPosition()
                val skip=library.skipSettings(data.series.id)
                skipDialog?.dismiss()
                skipDialog=SkipTimeDialog.show(this,intro,if(intro) skip.introMs else skip.outroMs,
                    if(intro) current else (player?.duration?.takeIf { it>0 && it!=C.TIME_UNSET }?.let { d -> (d-current).coerceAtLeast(0) } ?: 0L)
                ) { value ->
                    library.setSkipSettings(data.series.id,skip.let { if(intro) it.copy(introMs=value) else it.copy(outroMs=value) })
                    done(value)
                    skipIntroSuppressed=false
                    applySkipWindow()
                    if(anchor.isAttachedToWindow) anchor.requestFocus()
                }.apply {
                    setOnDismissListener {
                        skipDialog=null
                        if(anchor.isAttachedToWindow) anchor.requestFocus()
                    }
                    show()
                }
            },
            { view -> if(view is TextView) showSleepPicker(view) },
            {
                resumeOnClose=false
                playerSidebar?.dismiss()
                seekTo(0)
                hidePlaybackOverlay()
                requestPlayback(true)
            },
            {
                val count=CodecCapabilities.learnedCount()
                CodecCapabilities.resetLearned()
                android.util.Log.i("HongguoTV","Decoder capability lessons reset ($count entries)")
                playbackText.text=if(count>0) "已清除 $count 条设备能力记录，重新按解码器实际能力选流" else "暂无设备能力记录"
            },
            {
                playerSidebar=null
                if(resumeOnClose && foreground && generation==ticket && screen=="player") {
                    if(requestedAutoplay && !sleepStopped && !pausedForLifecycle) player?.play()
                    if(anchor?.isAttachedToWindow==true) anchor.requestFocus() else transportPlay?.takeIf { it.isAttachedToWindow }?.requestFocus()
                    if(overlayWasVisible) {
                        panel=true; controls.visibility=View.VISIBLE; showHud()
                        transportPlay?.takeIf { it.isAttachedToWindow }?.requestFocus()
                    } else hidePlaybackOverlay()
                }
            }
        )
        playerSidebar=next; next.show(initial)
        playerSeriesJob?.cancel(true)
        val current=data.series.copy(contentType=data.contentType)
        val local=localSeriesCandidates(current)
        playerSeriesJob=relatedWorker.submit {
            val seasons=try {
                repository.seriesSeasons(current,local)
            } catch(problem: Exception) {
                android.util.Log.w("HongguoTV","Player series fetch failed for ${data.series.id}",problem)
                emptyList()
            }
            android.util.Log.i("HongguoTV","Player seasons for ${data.series.id}: "+seasons.joinToString { "${it.season}/${it.series.id}/${it.group.ifBlank { "-" }}" })
            main.post {
                if(isDestroyed || playerSidebar!==next || screen!="player" || detail?.series?.id!=data.series.id) return@post
                next.updateSeries(seasons)
            }
        }
    }
    private fun formatTime(millis: Long): String { val seconds=(millis.coerceAtLeast(0)/1000); return "%02d:%02d".format(seconds/60,seconds%60) }
    private fun saveProgress(completed: Boolean=false) {
        val p=player ?: return; val data=detail ?: return; if(!playbackReady || episodeIndex !in data.episodes.indices) return
        val duration=p.duration.takeIf { it!=C.TIME_UNSET }?.coerceAtLeast(0) ?: 0
        library.save(WatchProgress(data.series,data.episodes[episodeIndex],episodeIndex,p.currentPosition.coerceAtLeast(0),duration,completed || p.playbackState==Player.STATE_ENDED,System.currentTimeMillis()))
        // Logged-in sessions mirror the same checkpoint to the account (upstream 0.1.26):
        // throttled to one upload per 30s while playing, forced on pause/exit/episode end.
        cloudAccount.upload(
            CloudProgress(data.series,data.episodes[episodeIndex],episodeIndex,p.currentPosition.coerceAtLeast(0),duration,System.currentTimeMillis()),
            data.episodes.size,
            completed || !p.isPlaying || !foreground,
        )
    }
    /**
     * @param keepRightHold true only for an episode switch that rebuilds the player:
     * a RIGHT hold that is still down must survive it.
     * @param keepFeedCache true only for a feed episode switch. playEpisode deliberately
     * never calls stopPrefetch() in the feed (:3659), so tearing the old player down must
     * not run cancelPrefetch() either: it pruned every prepared stream and left the very
     * next press cold ("Prefetch cancelled feed=true screen=feed ... cached=0"). The rows
     * the feed still needs are pruned by prefetchRecommendationFeedWindow() instead.
     */
    private fun releasePlayer(keepRightHold: Boolean=false,keepFeedCache: Boolean=false) {
        // 2026-12-18: the player is gone, so a pending handoff frame can never commit.
        // Never leave the prefetch gate closed behind it.
        previewCommitPending=false
        previewHandoffActive=false
        previewCommitFailsafe?.let { main.removeCallbacks(it) }
        previewCommitFailsafe=null
        if(!keepRightHold) cancelRightHold()
        else clearSpeedHint()
        clearHandoffFrame()
        drainRetiringPlayers()
        cancelRecovery()
        if(!keepFeedCache) cancelPrefetch()
        cancelPlaybackControlsAutoHide(); mediaSession.deactivate(); tvTools.close()
        firstFrameWatchdog?.let { main.removeCallbacks(it) }
        firstFrameWatchdog=null
        hideRecommendationInfo()
        clearPlaybackDisplayMode()
        val wasForeground=foreground; foreground=false
        val oldPanel=playerSidebar; playerSidebar=null; oldPanel?.dismiss(); foreground=wasForeground
        playerSeriesJob?.cancel(true); playerSeriesJob=null
        nextSeasonRetryRunnable?.let { main.removeCallbacks(it) }
        nextSeasonRetryRunnable=null
        nextSeasonRetryAttempt=0
        nextSeasonJob?.cancel(true); nextSeasonJob=null
        nextSeasonPrepared=null; nextSeasonPreparedFor=null; nextSeasonProbedFor=null
        nextSeasonStarting=false; nextSeasonAwaitingStart=false
        speedDialog?.dismiss(); speedDialog=null
        main.removeCallbacks(seekRunnable); pendingSeek=null
        playerListener?.let { player?.removeListener(it) }; playerListener=null
        analyticsListener?.let { player?.removeAnalyticsListener(it) }; analyticsListener=null
        clearPlaybackPoster()
        activeEpisodeKey=null
        video?.close(); video=null; playerView?.player=null; playerView=null; stopDanmakuFetch(); danmakuOverlay?.shutdown(); danmakuOverlay=null; player?.release(); player=null; playbackReady=false; playbackSpinner=null; transportPlay=null; sleepButton=null
        playerChannelNav=null; playerChannelButtons.clear()
        closeTransport(playbackHttp); playbackHttp=null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
    private fun returnToDetail() {
        endRightHold()
        if(recommendationReturnToPreview && detail!=null && recommendationFeedItems.isNotEmpty()) {
            returnToRecommendationPreview()
            return
        }
        if(recommendationFeedMode) { exitRecommendationFeed(); return }
        sleepTimer.cancel(); sleepStopped=false; saveProgress(); library.flush(); invalidatePage(); releasePlayer()
        // Back from playback always lands on the episode detail page first
        // (even when playback was entered directly via resume cards);
        // backing out of detail then returns to the originating page.
        directPlayback=false; showDetail(true)
    }
    /** Back-to-home always lands on the initial home state (page 1, no saved focus/scroll). */
    private fun resetHomeState() {
        tabState.remove(0); tabFocus.remove(0)
        homePosition=null; discardHomePosition=true; scrollPositions.clear()
    }
    private fun confirmExit() {
        if(exitArmed) {
            exitArmed=false
            main.removeCallbacks(disarmExit)
            finishAndRemoveTask()
            return
        }
        exitArmed=true
        Toast.makeText(this,"再按一次退出",Toast.LENGTH_SHORT).show()
        main.removeCallbacks(disarmExit)
        main.postDelayed(disarmExit,2000)
    }
    private fun goBack() {
        if(!library.isLoaded) { confirmExit(); return }
        when(screen) {
            "feed" -> exitRecommendationFeed()
            "player" -> if(!playError && panel) hidePlaybackOverlay() else returnToDetail()
            "detail" -> if(tab==4) {
                // Leaving a drama opened from search results: back to the fresh three-column
                // search layout, focus on the top nav "搜索" tab, query text dropped.
                tvResultQuery=""; catalog=emptyList(); hasMore=false; tvQuery=""; tvSuggests=emptyList()
                showCatalog(focusNav=true)
            } else showCatalog()
            else -> if(collection!=null) { leaveCollection(); showCatalog() }
            else if(tab==0 && page>1) {
                // Backing out of the home paged grid returns to page 1 (home shelves).
                page=1; catalogFocus=""; homePosition=null; discardHomePosition=true; showCatalog(focusNav=true)
            }
            else if(nav.any { it.hasFocus() }) {
                // Focus on the top nav of a non-home tab: back goes home (initial state).
                if(tab!=0) { resetHomeState(); switchTab(0); navFor(0).requestFocus() } else confirmExit()
            }
            else if(tab==4) {
                // Search page: one back press snaps all three scroll columns to the top
                // (suggestions / history / results, whichever is visible) and moves focus
                // up to the nav bar tab. The query and results stay as they were.
                tvSuggestScroll?.scrollTo(0,0); tvHistoryScroll?.scrollTo(0,0); tvResultScroll?.scrollTo(0,0)
                navFor(tab).requestFocus()
            }
            else if(tab==1 || tab==2 || tab==3) {
                // Short/comic/AI theme pages: two-step chain — cards → theme bar → nav bar
                // (mirrors the ranking board chain). Focus on a card (or the list
                // scrolled): back snaps the list to the top and puts focus on the
                // current theme button; focus already on the theme bar: back moves
                // focus up to the nav bar tab.
                if(themeButtons[themeSlug]?.hasFocus()!=true) {
                    catalogScroll?.scrollTo(0,0)
                    scrollPositions.remove(catalogPageKey)
                    catalogFocus=catalog.firstOrNull()?.id.orEmpty()
                    themeButtons[themeSlug]?.requestFocus() ?: navFor(tab).requestFocus()
                } else navFor(tab).requestFocus()
            }
            else if(tab==6 || tab==7 || tab==8 || tab==9) {
                // Card/settings pages: one back press does both — snap the page back to
                // the top and move focus up to the nav bar tab. scrollTo (not smooth)
                // so long lists jump instantly; the saved scroll position is cleared so
                // a later grid rebuild (tab switch / loadMore) does not restore the
                // deep scroll offset again.
                catalogScroll?.scrollTo(0,0); settingsScroll?.scrollTo(0,0)
                scrollPositions.remove(catalogPageKey)
                catalogFocus=catalog.firstOrNull()?.id.orEmpty()
                navFor(tab).requestFocus()
            }
            else if(tab==5) {
                // Ranking: three-step chain — cards → board bar → nav bar → home.
                // Focus on a card (or the list scrolled): back snaps the list to the
                // top and puts focus on the current board button; focus already on a
                // board button: back moves focus up to the nav bar tab.
                if(rankButtons[library.rankBoard]?.hasFocus()!=true) {
                    catalogScroll?.scrollTo(0,0)
                    scrollPositions.remove(catalogPageKey)
                    catalogFocus=catalog.firstOrNull()?.id.orEmpty()
                    rankButtons[library.rankBoard]?.requestFocus() ?: navFor(tab).requestFocus()
                } else navFor(tab).requestFocus()
            }
            else if(homeResetDone) {
                if(tab!=0) { resetHomeState(); switchTab(0); navFor(0).requestFocus() }
                else {
                    homeResetDone=true; catalogFocus=""; homePosition=null; discardHomePosition=true
                    scrollPositions.clear(); showCatalog(focusNav=true); confirmExit()
                }
            }
            else if(tab!=0) { resetHomeState(); switchTab(0); navFor(0).requestFocus() }
            else {
                // Focus on a home card: reset to the initial home state and arm exit on
                // this first press, so a second back press always removes the task.
                homeResetDone=true
                catalogFocus=""; homePosition=null; discardHomePosition=true; scrollPositions.clear(); showCatalog(focusNav=true)
                confirmExit()
            }
        }
    }
    @Deprecated("TV remote back is handled through the activity")
    override fun onBackPressed()=goBack()
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if(screen=="player" && panel && event.action==KeyEvent.ACTION_DOWN) schedulePlaybackControlsAutoHide()
        if(event.action==KeyEvent.ACTION_DOWN && event.keyCode!=KeyEvent.KEYCODE_BACK) {
            exitArmed=false
            main.removeCallbacks(disarmExit)
        }
        if(screen=="player") {
            val key=event.keyCode
            // 2026-12-25: device verification must be able to tell a real remote press from an
            // ADB-injected one (`input keyevent` reports deviceId -1).
            if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0 &&
                key in listOf(KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT)) {
                android.util.Log.i(
                    "HongguoTV",
                    "Key ${KeyEvent.keyCodeToString(key)} deviceId=${event.deviceId} feed=$recommendationFeedMode",
                )
            }
            if(key==KeyEvent.KEYCODE_BACK) { if(event.action==KeyEvent.ACTION_UP) goBack(); return true }
            // A RIGHT hold must always settle on release, even when playback failed or
            // the preview feed took over while the key was down: otherwise 2x sticks.
            if(key==KeyEvent.KEYCODE_DPAD_RIGHT && event.action==KeyEvent.ACTION_UP && rightHold.pressed) {
                val tap=releaseRightHold()
                if(tap && !playError && !recommendationFeedMode && !focusInside(playerChannelNav)) {
                    if(panel) hidePlaybackOverlay()
                    seek(1,0)
                }
                return true
            }
            if(key==KeyEvent.KEYCODE_MENU) {
                // The preview has no player sidebar; MENU is only meaningful after OK
                // hands the stream over to the normal player.
                if(recommendationFeedMode) return true
                if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) {
                    if(playerSidebar==null && !recommendationFeedMode) {
                        val restoreOverlay=panel || hud.visibility==View.VISIBLE
                        if(panel) hidePlaybackOverlay()
                        showPlayerSidebar(episodeBadge,PlayerSidebarTab.EPISODES,restoreOverlay)
                    }
                }
                return true
            }
            if(key in listOf(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,KeyEvent.KEYCODE_MEDIA_PLAY,KeyEvent.KEYCODE_MEDIA_PAUSE,KeyEvent.KEYCODE_MEDIA_NEXT,KeyEvent.KEYCODE_MEDIA_PREVIOUS,KeyEvent.KEYCODE_MEDIA_STOP,KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,KeyEvent.KEYCODE_MEDIA_REWIND)) {
                if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) when(key) {
                    KeyEvent.KEYCODE_MEDIA_PLAY -> requestPlayback(true)
                    KeyEvent.KEYCODE_MEDIA_PAUSE -> requestPlayback(false)
                    KeyEvent.KEYCODE_MEDIA_NEXT -> skipEpisode(1,event.eventTime)
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skipEpisode(-1,event.eventTime)
                    KeyEvent.KEYCODE_MEDIA_STOP -> returnToDetail()
                    KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seek(1,0)
                    KeyEvent.KEYCODE_MEDIA_REWIND -> seek(-1,0)
                    else -> togglePlayback()
                }
                return true
            }
            if(recommendationFeedMode && (key==KeyEvent.KEYCODE_DPAD_UP || key==KeyEvent.KEYCODE_DPAD_DOWN)) {
                if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) {
                    clearPlayerChannelFocus()
                    if(foreground) switchRecommendationFeed(if(key==KeyEvent.KEYCODE_DPAD_UP) -1 else 1,event.eventTime)
                }
                return true
            }
            if(!playError) {
                if(key==KeyEvent.KEYCODE_DPAD_CENTER || key==KeyEvent.KEYCODE_ENTER) {
                    if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) {
                        if(recommendationFeedMode) enterNormalPlaybackFromRecommendation()
                        else if(panel) {
                            if(!focusInside(playerChannelNav)) togglePlayback()
                        }
                        else showPanel()
                    }
                    if(focusInside(playerChannelNav)) return super.dispatchKeyEvent(event)
                    return true
                }
                if(recommendationFeedMode && (key==KeyEvent.KEYCODE_DPAD_LEFT || key==KeyEvent.KEYCODE_DPAD_RIGHT)) {
                    if(event.action==KeyEvent.ACTION_DOWN && event.repeatCount==0) {
                        clearPlayerChannelFocus()
                        switchPreviewChannel(if(key==KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                    }
                    return true
                }
                // Normal player: a short RIGHT press still seeks +10s, while holding it
                // switches to 2x playback until release (speed restored to the setting);
                // the hold survives an episode switch, the release is settled above.
                if(key==KeyEvent.KEYCODE_DPAD_RIGHT && !focusInside(playerChannelNav) && event.action==KeyEvent.ACTION_DOWN) {
                    if(event.repeatCount==0) startRightHold()
                    return true
                }
                if(key in listOf(KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN)) {
                    if(event.action==KeyEvent.ACTION_DOWN) when(key) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> if(!focusInside(playerChannelNav)) {
                            if(panel) hidePlaybackOverlay(); seek(-1,event.repeatCount)
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> if(event.repeatCount==0 && !focusInside(playerChannelNav)) {
                            // A recommendation confirmed into the normal player keeps the
                            // feed's episode context: UP/DOWN switch episodes immediately.
                            // Other players retain UP as the channel-bar entry.
                            if(panel && tab!=TAB_RECOMMEND && tab!=TAB_AI_SERIES) return super.dispatchKeyEvent(event)
                            hidePlaybackOverlay(); skipEpisode(-1,event.eventTime)
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> if(event.repeatCount==0 && !focusInside(playerChannelNav)) {
                            if(panel) hidePlaybackOverlay(); skipEpisode(1,event.eventTime)
                        }
                    }
                    if(focusInside(playerChannelNav)) return super.dispatchKeyEvent(event)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        endRightHold()
        if(!library.isLoaded) return
        when(screen) {
            "feed" -> enterRecommendationFeed()
            "player" -> { val position=currentPosition(); val autoplay=player?.playWhenReady==true && !pausedForLifecycle; playEpisode(episodeIndex,position,autoplay) }
            "detail" -> if(detail!=null) showDetail(false)
            else -> showCatalog()
        }
    }
    private val foregroundVoiceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!isOrderedBroadcast || !hasWindowFocus() || !trustedVoicePermission()) return
            val operation = intent.getStringExtra("operation") ?: return
            if (foreground && library.isLoaded && applyForegroundVoice(operation, intent.getStringExtra("argument"))) {
                resultCode = RESULT_OK
            }
        }
    }

    private fun applyForegroundVoice(operation: String, argument: String?): Boolean {
        when (operation) {
            "rank", "history" -> {
                val target = if (operation == "rank") 5 else 7
                if (tab != target || screen != "catalog") switchTab(target)
                return true
            }
            "search" -> {
                val title = argument?.trim()?.takeIf { it.length in 1..80 } ?: return false
                if (tab != 4 || screen != "catalog") switchTab(4)
                tvSubmitText(title)
                return true
            }
            "favorite_on", "favorite_off", "watch_later" -> {
                if (screen != "detail" && screen != "player") return false
                val current = detail ?: return false
                if (operation == "watch_later") {
                    if (!library.queued(current.series.id)) library.toggleLater(current.series)
                } else if (library.favorite(current.series.id) != (operation == "favorite_on")) {
                    togglePlaybackFavorite(current)
                }
                return true
            }
        }
        if (screen != "player") return false
        when (operation) {
            "play", "pause" -> requestPlayback(operation == "play")
            "episodes" -> {
                if (!::hud.isInitialized) return false
                showPlayerSidebar(null, PlayerSidebarTab.EPISODES)
            }
            "episode", "next", "previous" -> {
                val current = detail ?: return false
                val index = when (operation) {
                    "next" -> episodeIndex + 1
                    "previous" -> episodeIndex - 1
                    else -> (argument?.toIntOrNull()?.takeIf { it > 0 } ?: return false) - 1
                }
                if (index !in current.episodes.indices) return false
                playEpisode(index)
            }
            "seek_absolute", "seek_relative", "restart" -> {
                val duration = player?.duration?.takeIf { it > 0 } ?: return false
                val offset = if (operation == "restart") 0L else
                    argument?.toLongOrNull()?.takeIf { it in -36_000_000L..36_000_000L } ?: return false
                val target = if (operation == "seek_relative") currentPosition() + offset else offset
                seekTo(target.coerceIn(0, duration))
            }
            "speed" -> {
                val rate = argument?.toFloatOrNull()?.takeIf { it in PlaybackSpeed.options } ?: return false
                endRightHold()
                library.playbackSpeed = rate
                player?.setPlaybackSpeed(rate)
                updatePlaybackText()
            }
            "danmaku_on", "danmaku_off" -> {
                if (!::hud.isInitialized) return false
                if (library.danmaku != (operation == "danmaku_on")) toggleDanmakuInPlayer()
            }
            else -> return false
        }
        return true
    }

    private fun togglePlaybackFavorite(data: Detail): Boolean {
        favoriteMonitor.stop()
        val saved = library.toggle(data.series)
        cloudAccount.pushFavorite(data.series, saved)
        if (saved) {
            library.observeFavorite(data.series.id, data.episodes.size, System.currentTimeMillis(), acknowledge = true)
            favoriteMonitor.check()
        }
        Toast.makeText(this, if (saved) "已收藏" else "已取消收藏", Toast.LENGTH_SHORT).show()
        return saved
    }

    private fun trustedVoicePermission(): Boolean = runCatching {
        val permission = packageManager.getPermissionInfo("com.dongpiandi.voicehelper.permission.FOREGROUND_CONTROL", 0)
        permission.packageName == "com.dongpiandi.voicehelper" &&
            permission.protectionLevel == android.content.pm.PermissionInfo.PROTECTION_SIGNATURE
    }.getOrDefault(false)

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerForegroundVoiceReceiver() {
        val filter = IntentFilter("com.dongpiandi.voicehelper.action.FOREGROUND_CONTROL_V1")
        val permission = "com.dongpiandi.voicehelper.permission.FOREGROUND_CONTROL"
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(foregroundVoiceReceiver, filter, permission, null, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(foregroundVoiceReceiver, filter, permission, null)
        }
    }

    override fun onResume() {
        super.onResume(); foreground=true; main.removeCallbacks(tick); main.post(tick)
        registerForegroundVoiceReceiver()
        updater.resume()
        if(library.isLoaded) {
            if(initialCatalogPending) showCatalog(load=true,focusNav=true)
            else if(restoreStoppedPage) {
                restoreStoppedPage=false
                when(screen) {
                    "feed" -> enterRecommendationFeed()
                    "player" -> playEpisode(episodeIndex,startPosition,autoplay=false)
                    "detail" -> if(detail!=null) showDetail(false) else pendingDetail?.let { openDetail(it,resume=false,autoplay=false) } ?: showCatalog()
                    else -> showCatalog(load=!localCatalog() && catalog.isEmpty() && (tab<=3 || tab==5 || tab==TAB_RECOMMEND))
                }
            } else {
                val waiting=deferredWork; deferredWork=null; waiting?.apply?.invoke()
            }
            if(screen=="catalog") favoriteMonitor.check()
            if(screen=="player") syncMediaSession()
        } else libraryLoadError?.let(::showLibraryError)
    }
    override fun onPause() {
        unregisterReceiver(foregroundVoiceReceiver)
        endRightHold()
        updater.pause()
        // A queued next-season retry cannot run while backgrounded, and the
        // "looking for next season" latch must not outlive it: release both here
        // so resuming the last episode starts a fresh lookup.
        nextSeasonRetryRunnable?.let { main.removeCallbacks(it) }
        nextSeasonRetryRunnable=null
        if(nextSeasonAwaitingStart) {
            nextSeasonRetryAttempt=0
            nextSeasonProbedFor=null
            nextSeasonStarting=false
            nextSeasonAwaitingStart=false
        }
        foreground=false; main.removeCallbacks(tick); cancelRecovery(); cancelPrefetch(); cancelPlaybackControlsAutoHide(); mediaSession.deactivate()
        sleepTimer.cancel(); favoriteMonitor.stop(); detailAutoplay=false; requestedAutoplay=false; pausedForLifecycle=true
        player?.pause(); saveProgress(); library.flush(); super.onPause()
    }
    override fun onStop() {
        restoreStoppedPage=true; generation++; cancelWork(); cancelRecommendationFeedJobs(); cancelCatalogPrefetch(); clearAiSeriesWarm()
        cancelSeriesReviews()
        tvTools.close()
        if(screen=="player") { startPosition=currentPosition(); saveProgress(); releasePlayer() }
        artwork.cancelPage(clearMemory=true); library.flush(); super.onStop()
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if(::artwork.isInitialized) artwork.trimMemory(level)
        if(level>=android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            // 2026-12-18 (S621 measured): this box runs out of swap in the middle of a feed
            // session and delivers TRIM_MEMORY_RUNNING_CRITICAL while the user is still
            // switching (hg_b1 19:07:25.473 lowmemorykiller, 19:07:25.958 mem-pressure-event).
            // cancelPrefetch() released EVERY prepared stream, the pre-decoded standby and
            // every in-flight read, so "cached=5" became "cached=0" and the next presses were
            // all cold again. In the feed only the DISTANT rows may be released: the adjacent
            // rows and the standby are exactly what makes the next press instant.
            clearAiSeriesWarm()
            if(recommendationFeedMode && foreground && screen=="player") trimRecommendationCache()
            else cancelPrefetch()
        }
    }
    override fun onDestroy() {
        generation++; cancelWork(); cancelRecommendationFeedJobs(); clearAiSeriesWarm()
        cancelSeriesReviews()
        if(networkRegistered) connectivity.unregisterNetworkCallback(networkCallback)
        favoriteMonitor.destroy(); tvTools.destroy(); updater.destroy(); saveProgress(); releasePlayer(); library.close()
        if(::cloudAccount.isInitialized) cloudAccount.destroy()
        artwork.close(); releaseCatalogViews(); mediaSession.release(); main.removeCallbacksAndMessages(null)
        cancelCatalogPrefetch()
        io.shutdownNow(); relatedWorker.shutdownNow(); prefetchWorker.shutdownNow(); reviewWorker.shutdownNow()
        catalogPrefetchWorker.shutdownNow(); recommendationWorker.shutdownNow()
        recommendationForegroundWorker.shutdownNow(); recommendationWarmWorker.shutdownNow()
        networkCleanup.shutdown()
        Thread({ repository.http.dispatcher.cancelAll(); repository.http.connectionPool.evictAll(); repository.http.dispatcher.executorService.shutdown() },"hongguotv-network-cleanup").start()
        super.onDestroy()
    }
}

/** Simple left-to-right wrap layout: children keep their own width, wrapping to a new line when full. */
internal class FlowLayout(context: Context): ViewGroup(context) {
    private val horizontalGap=dp(6); private val verticalGap=dp(6)
    private fun dp(value: Int)=(value*resources.displayMetrics.density).toInt()
    override fun onMeasure(widthMeasureSpec: Int,heightMeasureSpec: Int) {
        val width=MeasureSpec.getSize(widthMeasureSpec)
        var x=paddingLeft; var y=paddingTop; var lineHeight=0
        for(i in 0 until childCount) {
            val child=getChildAt(i)
            if(child.visibility==View.GONE) continue
            measureChild(child,widthMeasureSpec,heightMeasureSpec)
            val cw=child.measuredWidth; val ch=child.measuredHeight
            if(x>paddingLeft && x+cw+paddingRight>width) { x=paddingLeft; y+=lineHeight+verticalGap; lineHeight=0 }
            child.tag=android.graphics.Point(x,y)
            x+=cw+horizontalGap; lineHeight=maxOf(lineHeight,ch)
        }
        val height=if(MeasureSpec.getMode(heightMeasureSpec)==MeasureSpec.EXACTLY) MeasureSpec.getSize(heightMeasureSpec)
            else y+lineHeight+paddingBottom
        setMeasuredDimension(width,resolveSize(height,heightMeasureSpec))
    }
    override fun onLayout(changed: Boolean,left: Int,top: Int,right: Int,bottom: Int) {
        for(i in 0 until childCount) {
            val child=getChildAt(i)
            if(child.visibility==View.GONE) continue
            val point=child.tag as? android.graphics.Point ?: continue
            child.layout(point.x,point.y,point.x+child.measuredWidth,point.y+child.measuredHeight)
        }
    }
}
