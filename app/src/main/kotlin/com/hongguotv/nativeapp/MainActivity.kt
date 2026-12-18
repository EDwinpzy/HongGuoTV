// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.*
import android.content.Context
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
        const val RECOMMENDATION_PAGE_LOOKAHEAD=3
        const val PREFETCH_NEAR=4
        const val PREFETCH_COOLDOWN_MS=8_000L
        const val PREFETCH_BUFFER_NEAR_MS=10_000L
        const val PREFETCH_BUFFER_FAR_MS=25_000L
        const val PREFETCH_RECOMMEND_BUFFER_MS=4_000L
        const val PREFETCH_BUFFER_PAUSE_MS=15_000L
        const val PLAYER_CONTROLS_AUTO_HIDE_MS=4_000L
        const val SPEED_HINT_RESTORE_MS=1_400L
        const val DANMAKU_EMPTY_PAGE_RETRIES=3
        const val SILENT_RECOVERY_COOLDOWN_MS=15_000L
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
    private var standbyDisabled=false
    private var standbyNextAt=0L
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
    /** Formal playback was entered from the preview; BACK restores that same feed item. */
    private var recommendationReturnToPreview=false
    private var recommendationFeedLoading=false
    private var recommendationFeedItems=emptyList<Series>()
    private var recommendationFeedIndex=-1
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
    /** The disk snapshot is a cold-start shortcut; later entries use the live feed. */
    private var recommendationQueue=RecommendationQueue()
    private var recommendationPagesWithoutFresh=0
    private val recommendationFeedDetails=linkedMapOf<String,Detail>()
    private var recommendationStreamJob: java.util.concurrent.Future<*>?=null
    private var recommendationStreamScope: RequestScope?=null
    private var recommendationStreamEpoch=0
    private var pendingRecommendation: EpisodeHandoff<PreparedEpisode>?=null
    private val recommendationRetries=mutableMapOf<String,Long>()
    private val detailRetries=mutableMapOf<String,Long>()
    /** The preview feed starts at 1080P even when the normal-player setting is lower. */
    private var recommendationQuality=1080
    /** Bottom title/synopsis card shown while the recommendation feed is in preview playback. */
    private var recommendationInfo: LinearLayout?=null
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
    private fun tabContentType(): ContentType = when(tab) { 1 -> ContentType.SHORT; 2 -> ContentType.COMIC; 3 -> ContentType.AI; else -> library.contentType }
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
        val brand=row()
        brand.addView(
            ImageView(this).apply {
                setImageResource(com.hongguotv.nativeapp.R.drawable.hongguo_logo)
            },
            lp(dp(24),dp(24)).apply { rightMargin=dp(7) },
        )
        brand.addView(text("红果短剧",17f).apply {
            typeface=TvStyle.typeface(true); letterSpacing=(-.01f)
        })
        top.addView(brand,lp(dp(112),dp(32)))
        listOf(
            0 to "首页",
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
            val item=button(label,index==selected) { if(index!=selected) onSelect(index) }.apply {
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
    private lateinit var mediaSession: TvMediaSession
    private val sleepTimer=SleepTimer { android.os.SystemClock.elapsedRealtime() }
    private var sleepStopped=false
    private val skipGuard=com.hongguotv.core.EpisodeSkipGuard()
    private var skipDialog: android.app.Dialog?=null
    /** The user rewound into the intro manually; do not pull the playhead forward again. */
    private var skipIntroSuppressed=false
    private var playerView: PlayerView?=null
    private var playbackPoster: ImageView?=null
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
        private fun changed() { main.post { if(connectivity.isActiveNetworkMetered || !networkAvailable()) cancelPrefetch(); if(foreground && screen=="player" && playError && autoRecovery) scheduleRecovery() } }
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
        paint(false); view.setOnFocusChangeListener { _,focused -> paint(focused); if(focused) selectionPreview?.blank() }
    }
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
        mediaSession=TvMediaSession(this,{ if(foreground && screen=="player") requestPlayback(true) },{ if(foreground && screen=="player") requestPlayback(false) },{ position -> if(foreground && screen=="player") seekTo(position) },{ direction -> skipEpisode(direction) },{ if(foreground && screen=="player") returnToDetail() })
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
            }
        }
    }
    /**
     * Warm the tabs that used to show a full-screen spinner. This never touches the
     * current request lane, never blocks first paint, and stores the same page-1 cache
     * that a tab read consumes.
     */
    private fun prefetchCatalogSilently() {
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
    private fun base(title: String?=null): LinearLayout {
        root.removeAllViews(); root.background=TvStyle.backdrop()
        loadingOverlay=null
        val container=column(); val horizontal=dp(widthDp()*.035f); val vertical=(resources.displayMetrics.heightPixels*.022f).toInt()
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
    private fun invalidatePage() {
        renderDetailSeries=null
        detailRetryRunnable?.let { main.removeCallbacks(it) }; detailRetryRunnable=null
        generation++; cancelWork(); artwork.cancelPage(); loadingMore=false
    }
    private fun releaseCatalogViews() {
        if(discardHomePosition) discardHomePosition=false
        else homeScreen?.let { homePosition=it.capturePosition() }
        catalogScroll?.let { scrollPositions[catalogPageKey]=it.scrollY }
        catalogBody=null; gridList=null; gridScroll=null; gridCards.clear(); gridFlatIndex.clear(); gridLoadingRow=null
        homeScreen=null; selectionPreview=null; catalogScroll=null; settingsScroll=null
        nav.clear(); rankButtons.clear()
        historyManage=null; rankRefresh=null; favoriteBadges.clear()
        favoriteCheck=null; tabRefresh=null; accountButton=null
        themeButtons.clear(); themeScroll=null
        catalogCards.clear(); cardImages.clear()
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
        if(tab==TAB_RECOMMEND || recommendationFeedMode || screen=="feed") {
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
        switchTab(index)
        nav.firstOrNull { it.tag=="nav:$index" || it.tag=="channel:$index" }?.requestFocus()
    }
    /** Preview uses a deliberately non-standard D-pad map: left/right cycles the top tabs. */
    private fun switchPreviewChannel(direction: Int) {
        val tabs=listOf(0,TAB_RECOMMEND,1,2,3,4,5,6,7,8,9)
        val current=tabs.indexOf(tab)
        if(current<0) return
        val target=(current+direction).coerceIn(0,tabs.lastIndex)
        if(target!=current) openChannelTab(tabs[target])
    }
    private fun switchTab(next: Int) {
        if(next==tab) return
        prepareForChannelSwitch()
        leaveCollection(); homeResetDone=false; discardHomePosition=false
        tabState[tab]=CatalogState(page,catalog,hasMore,ranking); tabFocus[tab]=catalogFocus
        // Theme selection is per-tab: remember the leaving tab's theme, restore the entering one.
        if(tab==1 || tab==2 || tab==3) tabTheme[tab]=themeSlug
        tab=next; val saved=tabState[next]; page=saved?.page ?: 1; catalog=filterItems(saved?.items ?: emptyList()); hasMore=saved?.hasMore ?: false; ranking=saved?.ranking; catalogFocus=tabFocus[next].orEmpty()
        if(next==1 || next==2 || next==3) themeSlug=tabTheme[next].orEmpty()
        // Entering the search tab always starts fresh: keep history, drop query and results.
        if(next==4) { tvQuery=""; tvSuggests=emptyList(); tvResultQuery=""; catalog=emptyList(); hasMore=false; query="" }
        // Focus arrived on another nav button (D-pad left/right): the page switches under
        // it, focus stays on that nav button. focusNav keeps the grid from stealing focus.
        if(navSwitchFocus) { navSwitchFocus=false; showCatalog(load=(next!=4 && catalog.isEmpty() && !localCatalog()),focusNav=true) }
        else showCatalog(load=(next!=4 && next!=9 && !localCatalog() && catalog.isEmpty()))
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
    private fun cancelRecommendationFeedJobs() {
        recommendationFeedSession++
        recommendationNavigation=RecommendationNavigation()
        recommendationFeedPendingDirection=0
        playbackSpinner?.visibility=View.GONE
        recommendationFeedPageJob?.cancel(true); recommendationFeedPageJob=null
        recommendationFeedDetailJobs.values.forEach { it.cancel(true) }
        recommendationFeedDetailJobs.clear(); recommendationFeedDetailTokens.clear()
        recommendationFeedDetailToken++
        cancelRecommendationStreamPrefetch()
        recommendationRetries.clear(); detailRetries.clear()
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
        val bar=buildOverlayChannelNav(TAB_RECOMMEND,nav,switchOnFocus=true,onSelect=::openChannelTab)
        root.addView(bar,FrameLayout.LayoutParams(-1,dp(42),Gravity.TOP).apply {
            setMargins(dp(24),dp(16),dp(24),0)
        })
        nav.firstOrNull { it.tag=="channel:$TAB_RECOMMEND" }?.requestFocus()
    }
    private fun showRecommendationFeedError(problem: Throwable) {
        screen="feed"
        recommendationFeedLoading=false
        root.removeAllViews(); root.background=TvStyle.backdrop()
        nav.clear()
        val bar=buildOverlayChannelNav(TAB_RECOMMEND,nav,switchOnFocus=true,onSelect=::openChannelTab)
        root.addView(bar,FrameLayout.LayoutParams(-1,dp(42),Gravity.TOP).apply {
            setMargins(dp(24),dp(16),dp(24),0)
        })
        val panel=column().apply {
            setPadding(dp(28),dp(24),dp(28),dp(22)); background=TvStyle.panel(this@MainActivity,22)
            gravity=Gravity.CENTER_HORIZONTAL
        }
        panel.addView(text("推荐视频加载失败",22f).apply { typeface=TvStyle.titleTypeface() })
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
    private fun enterRecommendationFeed() {
        recommendationFeedMode=false
        recommendationReturnToPreview=false
        cancelRecommendationFeedJobs()
        recommendationFeedItems=emptyList(); recommendationFeedIndex=-1
        recommendationFeedPage=0; recommendationFeedHasMore=true
        recommendationQueue=RecommendationQueue(); recommendationPagesWithoutFresh=0
        recommendationFeedDetails.clear()
        recommendationQuality=1080
        sleepTimer.cancel(); sleepStopped=false
        saveProgress(); invalidatePage(); releasePlayer(); releaseCatalogViews()
        recommendationFeedMode=true
        initialCatalogPending=false; restoreStoppedPage=false; pendingDetail=null
        directPlayback=false; detail=null
        showRecommendationFeedLoading()
        loadNextRecommendationFeedPage()
    }

    private fun loadNextRecommendationFeedPage() {
        if(!recommendationFeedMode || !recommendationFeedHasMore || recommendationFeedPageJob!=null) return
        val session=recommendationFeedSession
        val nextPage=recommendationFeedPage+1
        recommendationFeedPageJob=io.submit {
            try {
                val page=repository.recommendations(nextPage)
                main.post {
                    if(session!=recommendationFeedSession || (!recommendationFeedMode && !recommendationReturnToPreview)) return@post
                    recommendationFeedPageJob=null
                    recommendationFeedPage=nextPage
                    recommendationFeedHasMore=page.hasMore && nextPage<100
                    val fresh=recommendationQueue.offer(page.items)
                    recommendationPagesWithoutFresh=if(fresh.isEmpty()) recommendationPagesWithoutFresh+1 else 0
                    val starting=recommendationFeedIndex<0 && !recommendationFeedSwitching
                    val direction=recommendationFeedPendingDirection
                    val waiting=starting || direction!=0
                    val reachedLimit=recommendationPagesWithoutFresh>=RECOMMENDATION_PAGE_LOOKAHEAD
                    recommendationFeedItems+=fresh
                    android.util.Log.i(
                        "HongguoTV",
                        "Recommendation page=$nextPage raw=${page.items.size} fresh=${fresh.size}",
                    )
                    if(fresh.isEmpty() && waiting && recommendationFeedHasMore && !reachedLimit) {
                        loadNextRecommendationFeedPage()
                        return@post
                    }
                    recommendationFeedPendingDirection=0
                    if(waiting) recommendationPagesWithoutFresh=0
                    when {
                        starting && recommendationFeedItems.isNotEmpty() -> playRecommendationFeedItem(0)
                        starting -> showRecommendationFeedError(java.io.IOException("暂时没有可播放的推荐，请稍后刷新"))
                        direction!=0 && fresh.isNotEmpty() -> {
                            val target=recommendationNavigation.pending?.index ?: (recommendationFeedIndex+1)
                            playRecommendationFeedItem(target.coerceAtMost(recommendationFeedItems.lastIndex))
                        }
                        direction!=0 -> {
                            recommendationNavigation.clear()
                            playbackSpinner?.visibility=View.GONE
                            val message=if(recommendationFeedHasMore) "暂时没有新的推荐，再按下键继续查找" else "没有更多推荐了"
                            Toast.makeText(this@MainActivity,message,Toast.LENGTH_SHORT).show()
                        }
                        fresh.isNotEmpty() -> prefetchRecommendationFeedWindow()
                    }
                }
            } catch(problem: Exception) {
                main.post {
                    if(session!=recommendationFeedSession || (!recommendationFeedMode && !recommendationReturnToPreview)) return@post
                    recommendationFeedPageJob=null
                    if(recommendationFeedPendingDirection!=0) recommendationNavigation.clear()
                    recommendationFeedPendingDirection=0
                    val starting=recommendationFeedIndex<0 && !recommendationFeedSwitching
                    if(starting) {
                        showRecommendationFeedError(problem)
                    } else if(recommendationFeedMode) {
                        playbackSpinner?.visibility=View.GONE
                        Toast.makeText(this@MainActivity,"加载更多推荐失败，请稍后重试",Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }
    private fun maybeLoadNextRecommendationFeedPage(index: Int) {
        if(!recommendationFeedMode || !recommendationFeedHasMore) return
        if(index>=recommendationFeedItems.lastIndex-VIDEO_CACHE_LIMIT/2) loadNextRecommendationFeedPage()
    }
    private fun cancelRecommendationSelection() {
        if(recommendationFeedSwitching) cancelWork()
        recommendationNavigation.clear()
        recommendationFeedPendingDirection=0
        playbackSpinner?.visibility=View.GONE
    }
    private fun playRecommendationFeedItem(index: Int) {
        if(!recommendationFeedMode) return
        val item=recommendationFeedItems.getOrNull(index) ?: return
        cancelRecommendationSelection()
        val request=recommendationNavigation.select(index)
        if(screen=="player") hidePlaybackOverlay()
        clearPlayerChannelFocus()
        maybeLoadNextRecommendationFeedPage(index)
        val cached=cachedRecommendationDetail(item)
        val key=recommendationStreamKey(index)
        if(key==null || pendingRecommendation?.matches(key)!=true) cancelRecommendationStreamPrefetch()
        if(key !in preparedEpisodes) playbackSpinner?.visibility=View.VISIBLE
        android.util.Log.i("HongguoTV","Recommendation requested index=$index cached=${key in preparedEpisodes}")
        if(cached!=null) {
            checkRecommendationStream(cached,index)
            return
        }
        if(item.id in recommendationFeedDetailJobs) return
        work({
            recommendationDetail(item)
        }, { data ->
            if(recommendationNavigation.pending!==request) return@work
            library.cacheDetail(data)
            checkRecommendationStream(data,index)
        }, { problem ->
            if(recommendationNavigation.pending===request) skipUnavailableRecommendation(index,problem)
        })
    }
    private fun recommendationDetail(item: Series): Detail {
        val type=item.contentType ?: ContentType.SHORT
        val data=library.cachedDetail(item.id)?.takeIf { it.contentType==type } ?: repository.detail(item,type)
        if(data.episodes.isEmpty()) throw java.io.IOException("推荐没有可播放的集数")
        return data.copy(series=data.series.copy(contentType=type))
    }
    private fun cachedRecommendationDetail(item: Series): Detail? =
        recommendationFeedDetails[item.id]?.takeIf { it.contentType==(item.contentType ?: ContentType.SHORT) }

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
        recommendationStreamEpoch++
        recommendationStreamScope?.cancel(); recommendationStreamScope=null
        recommendationStreamJob?.cancel(true); recommendationStreamJob=null
        val pending=pendingRecommendation
        pendingRecommendation=null
        if(pending!=null) main.post { pending.deliver(null) }
    }
    private fun skipUnavailableRecommendation(index: Int,problem: Throwable) {
        skipRecommendation(index,problem.javaClass.simpleName,background=false)
    }

    private fun OpenedStream.blockedByRecommendationOrientation(filterPortrait: Boolean): Boolean =
        ContentFilter.blocksRecommendationOrientation(
            filterPortrait,track?.width ?: 0,track?.height ?: 0,info.width,info.height,
        )

    private fun skipRecommendation(index: Int,reason: String,background: Boolean) {
        val row=recommendationFeedItems.getOrNull(index) ?: return
        android.util.Log.i("HongguoTV","Recommendation skipped item=${row.id} reason=$reason background=$background")
        recommendationQueue.markUnavailable(row)
        recommendationFeedDetails.remove(row.id)
        val backwards=index<recommendationFeedIndex
        val earlier=recommendationQueue.offer(recommendationFeedItems.take(index))
        val later=recommendationQueue.offer(recommendationFeedItems.drop(index+1))
        recommendationFeedIndex=recommendationQueue.offer(recommendationFeedItems.take(recommendationFeedIndex+1)).lastIndex
        recommendationFeedItems=earlier+later
        if(background) {
            prefetchRecommendationFeedWindow()
            return
        }
        recommendationNavigation.clear()
        playbackSpinner?.visibility=View.GONE
        val next=if(backwards) earlier.lastIndex else earlier.size
        when {
            next in recommendationFeedItems.indices -> playRecommendationFeedItem(next)
            backwards -> Toast.makeText(this,"已经是第一条推荐",Toast.LENGTH_SHORT).show()
            recommendationFeedHasMore -> {
                if(recommendationFeedIndex>=0) {
                    recommendationNavigation.select(recommendationFeedItems.size)
                    recommendationFeedPendingDirection=1
                }
                loadNextRecommendationFeedPage()
            }
            recommendationFeedIndex<0 -> showRecommendationFeedError(java.io.IOException("暂时没有可播放的推荐"))
            else -> Toast.makeText(this,"没有更多可播放的推荐了",Toast.LENGTH_SHORT).show()
        }
    }

    private fun checkRecommendationStream(data: Detail,index: Int) {
        val request=recommendationNavigation.pending ?: return
        val target=recommendationResumeTarget(data)
        val episode=data.episodes[target.index]
        val quality=recommendationQuality
        val key=prefetchKey(episode,quality)
        val prepared=preparedEpisodes[key]
        if(prepared!=null) {
            if(!prepared.opened.blockedByRecommendationOrientation(library.filterPortrait)) {
                beginRecommendationFeedPlayback(data,index)
            } else {
                preparedEpisodes.remove(key)
                prepared.opened.close()
                closeTransport(prepared.http)
                skipRecommendation(index,"orientation",background=false)
            }
            return
        }
        val pending=pendingRecommendation
        if(pending!=null && pending.matches(key)) {
            pending.claim { result ->
                if(recommendationNavigation.pending!==request || !recommendationFeedMode) {
                    result?.opened?.close(); closeTransport(result?.http)
                } else {
                    if(result!=null) {
                        cancelRecommendationStreamPrefetch()
                        cachePreparedStream(key,result)
                    }
                    checkRecommendationStream(data,index)
                }
            }
            return
        }
        work({
            openStream(repository.http,repository,episode,quality,data.contentType,
                supportsTier={ CodecCapabilities.supports(it) },
                metadataAhead=data.episodes.drop(target.index+1).take(2),
                supportsTrack={ it==null || CodecCapabilities.supports(it) },
                learnedFailure={ CodecCapabilities.learnedFailure(it) },seriesId=data.series.id)
                ?: throw java.io.IOException("推荐视频暂时无法解析")
        }, { opened ->
            if(!recommendationFeedMode || recommendationNavigation.pending!==request) {
                opened.close()
            } else if(opened.blockedByRecommendationOrientation(library.filterPortrait)) {
                opened.close()
                skipRecommendation(index,"orientation",background=false)
            } else {
                cachePreparedStream(key,PreparedEpisode(opened,null))
                beginRecommendationFeedPlayback(data,index)
            }
        }, { problem ->
            if(recommendationNavigation.pending!==request || !recommendationFeedMode) return@work
            skipUnavailableRecommendation(index,problem)
        })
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
        recommendationFeedIndex=index; recommendationNavigation.clear()
        playEpisode(target.index,target.position,autoplay=true,saveCurrent=false)
        prefetchRecommendationFeedWindow()
        maybeLoadNextRecommendationFeedPage(index)
        main.post { prefetchRecommendationFeedStream() }
    }
    private fun recommendationWindow()=
        recommendationNavigation.window(recommendationFeedIndex,recommendationFeedItems.size)

    private fun prefetchRecommendationFeedWindow() {
        if(!recommendationFeedMode || recommendationFeedSwitching || !foreground) return
        val window=recommendationWindow()
        val ids=window.mapTo(mutableSetOf()) { recommendationFeedItems[it].id }
        recommendationFeedDetails.keys.retainAll(ids)
        detailRetries.keys.retainAll(ids)
        val keys=window.mapNotNullTo(mutableSetOf(),::recommendationStreamKey)
        recommendationRetries.keys.retainAll(keys)
        prunePreparedEpisodes(keys)
        val current=player ?: return
        if(!playbackReady || !current.isPlaying || !canSparePlaybackBandwidth(current,PREFETCH_RECOMMEND_BUFFER_MS)) return
        if(connectivity.isActiveNetworkMetered || !networkAvailable()) return
        val now=android.os.SystemClock.elapsedRealtime()
        val extend=prefetchBackoff.allows(now,false) && canSparePlaybackBandwidth(current,PREFETCH_BUFFER_FAR_MS)
        for(index in if(extend) window else window.take(PREFETCH_NEAR)) {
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
        if(!recommendationFeedMode || screen!="player" || !foreground || playError || sleepStopped) return
        val p=player ?: return
        val now=android.os.SystemClock.elapsedRealtime()
        if(!playbackReady || !p.isPlaying || now<prefetchNextAt) return
        if(!canSparePlaybackBandwidth(p,PREFETCH_RECOMMEND_BUFFER_MS)) return
        if(connectivity.isActiveNetworkMetered || !networkAvailable()) return
        prefetchRecommendationFeedWindow()
        val window=recommendationWindow()
        val adjacent=window.firstOrNull() ?: return
        if(standby==null && !standbyDisabled && now>=standbyNextAt && playerView?.tag==PlaybackSurfaceKind.TEXTURE_VIEW) {
            val data=cachedRecommendationDetail(recommendationFeedItems[adjacent])
            val remote=preparedEpisodes[recommendationStreamKey(adjacent)]?.opened?.video
            if(data!=null && remote!=null) {
                val target=recommendationResumeTarget(data)
                prepareStandby(remote,data.episodes[target.index],target.position)
            }
        }
        if(recommendationStreamJob!=null) return
        val nextIndex=window.firstOrNull { index ->
            val key=recommendationStreamKey(index)
            key!=null && key !in preparedEpisodes && now>=(recommendationRetries[key] ?: 0L) &&
                prefetchBackoff.allows(now,index==adjacent && key !in recommendationRetries)
        } ?: return
        val distant=window.indexOf(nextIndex)>=PREFETCH_NEAR
        if(distant && !canSparePlaybackBandwidth(p,PREFETCH_BUFFER_FAR_MS)) return
        val item=recommendationFeedItems[nextIndex]
        val data=cachedRecommendationDetail(item) ?: return
        val target=recommendationResumeTarget(data)
        val quality=recommendationQuality
        val episodeId=data.episodes[target.index]
        val key=prefetchKey(episodeId,quality)
        val filterPortrait=library.filterPortrait
        val epoch=++recommendationStreamEpoch
        val scope=RequestScope(); recommendationStreamScope=scope
        val pending=EpisodeHandoff<PreparedEpisode>(key)
        pendingRecommendation=pending
        recommendationStreamJob=prefetchWorker.submit {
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
                    if(epoch!=recommendationStreamEpoch || !recommendationFeedMode || screen!="player") {
                        ready.close(); closeTransport(http)
                        return@post
                    }
                    pendingRecommendation=null
                    val result=PreparedEpisode(ready,http)
                    if(pending.deliver(result)) return@post
                    if(recommendationFeedSwitching || nextIndex !in recommendationWindow() ||
                        recommendationFeedItems.getOrNull(nextIndex)?.id!=item.id || recommendationStreamKey(nextIndex)!=key) {
                        ready.close(); closeTransport(http)
                    } else if(ready.blockedByRecommendationOrientation(library.filterPortrait)) {
                        ready.close(); closeTransport(http)
                        skipRecommendation(nextIndex,"orientation",background=true)
                    } else {
                        cachePreparedStream(key,result)
                        recommendationRetries.remove(key)
                        android.util.Log.i("HongguoTV","Prepared recommendation index=$nextIndex cached=${preparedEpisodes.size}")
                    }
                }
                if(!scheduled) { ready.close(); closeTransport(http) }
                else if(!ready.blockedByRecommendationOrientation(filterPortrait)) {
                    runCatching { scope.run { warmPrefetch(ready.video,distant) } }
                }
            } catch(e: Exception) {
                opened?.close(); closeTransport(http)
                android.util.Log.i("HongguoTV","Recommendation preload skipped item=${item.id}",e)
            } finally {
                main.post {
                    if(epoch!=recommendationStreamEpoch) return@post
                    recommendationStreamJob=null; recommendationStreamScope=null
                    pendingRecommendation=null
                    recordPrefetch(succeeded)
                    if(!succeeded) {
                        recommendationRetries[key]=android.os.SystemClock.elapsedRealtime()+15_000L
                        if(pending.deliver(null)) return@post
                    }
                    if(!distant) prefetchRecommendationFeedStream()
                    else prefetchNextAt=android.os.SystemClock.elapsedRealtime()+PREFETCH_COOLDOWN_MS
                }
            }
        }
    }
    private fun switchRecommendationFeed(direction: Int): Boolean {
        if(!recommendationFeedMode || screen!="player" || recommendationFeedIndex<0) return false
        val target=recommendationNavigation.target(recommendationFeedIndex,direction)
        if(target==recommendationFeedIndex) {
            cancelRecommendationSelection()
            cancelRecommendationStreamPrefetch()
            prefetchRecommendationFeedStream()
            return true
        }
        if(target !in recommendationFeedItems.indices) {
            if(target>=recommendationFeedItems.size && recommendationFeedHasMore) {
                cancelRecommendationSelection()
                cancelRecommendationStreamPrefetch()
                recommendationNavigation.select(target)
                recommendationFeedPendingDirection=direction
                playbackSpinner?.visibility=View.VISIBLE
                loadNextRecommendationFeedPage()
                return true
            }
            Toast.makeText(
                this,
                if(direction<0) "已经是第一条推荐" else "已经是最后一条推荐",
                Toast.LENGTH_SHORT,
            ).show()
            return false
        }
        playRecommendationFeedItem(target)
        return true
    }
    private fun exitRecommendationFeed() {
        if(!recommendationFeedMode && screen!="feed") return
        recommendationFeedMode=false; recommendationFeedLoading=false
        recommendationReturnToPreview=false
        cancelRecommendationFeedJobs()
        recommendationFeedItems=emptyList(); recommendationFeedIndex=-1
        recommendationFeedPage=0; recommendationFeedHasMore=false
        recommendationFeedDetails.clear()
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
        if(tab==TAB_RECOMMEND) { enterRecommendationFeed(); return }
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
            val cached=if(page==1 && themeSlug.isNotBlank()) library.cachedTheme(tabContentType(),themeSlug)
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
        val brand=row()
        brand.addView(ImageView(this).apply { setImageResource(com.hongguotv.nativeapp.R.drawable.hongguo_logo) },lp(dp(24),dp(24)).apply { rightMargin=dp(7) })
        brand.addView(text("红果短剧",17f).apply { typeface=TvStyle.typeface(true); letterSpacing=(-.01f) })
        top.addView(brand,lp(dp(112),dp(32)))
        listOf(
            0 to "首页",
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
            val heading=row().apply { setPadding(0,0,0,dp(4)) }
            heading.addView(text(when(collection) { "later" -> "稍后看"; "updates" -> "收藏有更新"; else -> "接着看" },26f).apply {
                typeface=TvStyle.titleTypeface(); letterSpacing=(-.02f)
            },lp(0,-2))
            body.addView(heading)
        }
        // Infinite grids append pages in place, so their scroll key ignores the page number.
        catalogPageKey=if(tab==1 || tab==2 || tab==3 || tab==5 || tab==TAB_RECOMMEND || localCatalog()) "$tab:${collection.orEmpty()}:$themeSlug:$query" else "$tab:${collection.orEmpty()}:$page:$query"
        val preview=SeriesPreview(this); selectionPreview=preview
        preview.visibility=View.GONE
        val scroll=ScrollView(this).apply { isFillViewport=false; isVerticalScrollBarEnabled=false; clipToPadding=false }; catalogScroll=scroll
        val list=column(); scroll.addView(list); body.addView(scroll,lp(-1,0).apply { weight=1f })
        var restoringScroll=true
        val displayed=if(localCatalog()) catalog.take(page*pageSize) else if(tab==1 || tab==2 || tab==3 || tab==5 || tab==TAB_RECOMMEND) catalog else if(tab==0) catalog.filterNot { it.id in library.hidden() } else catalog.take(30)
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
            if(requestTab==TAB_RECOMMEND && tab==TAB_RECOMMEND) {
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
        return listOf(
            HomeScreen.Shelf("resume","接着看",recent.take(8).map { p -> HomeScreen.Entry(p.series,
                "第 ${p.episodeIndex+1} 集 · ${if(p.completed) "接着看下一集" else formatTime(p.position)}",true,
                if(p.duration>0) (p.position*100/p.duration).toInt().coerceIn(0,100) else null) },
                if(recent.size>8) { { showCollection("resume") } } else null),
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
            if(library.queued(series.id)) "移出稍后看" else "加入稍后看","查看剧集详情")
        if(tab==0 || tab==1 || tab==2 || tab==3 || tab==TAB_RECOMMEND) labels+="不在推荐中显示"
        if(tab==7) labels+="管理观看记录"
        tvTools.choose(series.title,labels,anchor,{ choice ->
            when(choice) {
                0 -> openDetail(series,true)
                1 -> { val added=library.toggle(series); cloudAccount.pushFavorite(series,added); Toast.makeText(this,if(added) "已收藏" else "已取消收藏",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,!added && (tab==6 || collection=="updates")); if(added) favoriteMonitor.check() }
                2 -> { val added=library.toggleLater(series); Toast.makeText(this,if(added) "已加入稍后看" else "已移出稍后看",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,!added && collection=="later") }
                3 -> openDetail(series)
                4 -> if(tab==7) manageHistory(series,anchor) else { library.hide(series.id); Toast.makeText(this,"已隐藏热门推荐，可在设置中恢复",Toast.LENGTH_SHORT).show(); refreshLibraryCards(series.id,true) }
            }
        })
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
                2 -> tvTools.confirm("删除观看记录","删除《${series.title}》的本机观看进度？收藏会保留。",anchor) { library.removeHistory(series.id); cloudAccount.onLocalHistoryRemoved(setOf(series.id)); showCatalog() }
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
        if(tab!=TAB_RECOMMEND && ContentFilter.blocked(series,library.filterPortrait,library.filterThemes)) {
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
            }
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
        section.chunked(10).forEach { numbers ->
            val line=row()
            numbers.forEach { index ->
                val item=button("${index+1}",index==episodeIndex) { playEpisode(index,if(progress?.episodeId==data.episodes[index] && !progress.completed) progress.position else 0) }.apply {
                    textSize=13.5f; setPadding(0,0,0,0)
                }
                item.contentDescription="第 ${index+1} 集"; line.addView(item,lp(0,dp(TvStyle.CONTROL_REGULAR)).apply { weight=1f; rightMargin=dp(6) }); episodes+=item
            }
            repeat(10-numbers.size) { line.addView(Space(this),lp(0,dp(TvStyle.CONTROL_REGULAR)).apply { weight=1f; rightMargin=dp(6) }) }
            content.addView(line,lp(-1,dp(TvStyle.CONTROL_PRIMARY)).apply { bottomMargin=dp(1) })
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
        if(focusEpisode) episodes.getOrNull(localIndex)?.requestFocus() else play.requestFocus()
    }
    private fun fetchRelatedSeries(series: Series) {
        relatedJob?.cancel(true)
        val scope=RequestScope()
        val local=localSeriesCandidates(series)
        relatedJob=io.submit {
            try {
                val seasons=scope.run { repository.seriesSeasons(series,local) }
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
        val reuse=screen=="player" && player!=null && playerView!=null && !recovering && !playError
        stopDanmakuFetch()
        library.setWatched(data.series.id,false)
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
        val hot=standby?.takeIf {
            reuse && position==it.position && it.video===prefetched?.video && it.ready()
        }
        if(hot==null) discardStandby()
        if(saveCurrent) saveProgress()
        library.flush(); invalidatePage(); favoriteMonitor.stop(); releaseCatalogViews()
        // Episode switches keep the current decoder and its last rendered frame alive
        // until the next source is ready. Stopping the player up-front was the source
        // of the black screen between episodes.
        if(reuse) {
            cancelRecovery(); tvTools.close()
            playerSidebar?.dismiss(); playerSidebar=null; speedDialog?.dismiss(); speedDialog=null
            playerListener?.let { player?.removeListener(it) }; playerListener=null
            player?.pause()
            main.removeCallbacks(seekRunnable); pendingSeek=null
        } else releasePlayer(keepRightHold=true)
        val previousVideo=video
        val previousHttp=playbackHttp
        // Keep the actual stream identity across rapid switches, even when an
        // intermediate request never opened. The old DataSource owns its own reads.
        val previousKey=activeEpisodeKey
        val previousTier=currentTier
        val keep=if(recommendationFeedMode) recommendationWindow().mapNotNullTo(mutableSetOf(),::recommendationStreamKey)
            else prefetchTargets(data,selectedIndex,playQuality).toSet()
        val previousStream=if(reuse && (playbackReady || recommendationFeedMode) &&
            previousVideo!=null && previousTier!=null && previousKey!=null && previousKey in keep)
            PreparedEpisode(OpenedStream(previousVideo,previousTier,currentTiers,currentTrack),previousHttp)
        else null
        activeEpisodeKey=null
        artwork.cancelPage(clearMemory=true)
        var firstReady=true; var firstFrame=true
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
            root.addView(playerChannelNav,FrameLayout.LayoutParams(-1,dp(42),Gravity.TOP).apply {
                setMargins(dp(24),dp(16),dp(24),0)
            })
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
        buildPlaybackControls()
        if(reuse) {
            hidePlaybackOverlay()
            playbackSpinner?.visibility=if(prefetched==null) View.VISIBLE else View.GONE
        }
        else { hidePlaybackOverlay(); playbackSpinner?.visibility=View.VISIBLE }
        if(recommendationFeedMode) showRecommendationInfo(data) else hideRecommendationInfo()
        syncMediaSession()
        // 弹幕：切集重置，清空 overlay 待发射队列（旧集残余），重新拉取本集弹幕
        danmakuOverlay?.shutdown()
        if(library.danmaku && danmakuOverlay!=null) startDanmakuFetch()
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
                skipRecommendation(recommendationFeedIndex,"orientation",background=false)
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
            if(hot!=null) {
                val oldPlayer=player
                val oldView=playerView
                analyticsListener?.let { oldPlayer?.removeAnalyticsListener(it) }
                analyticsListener=null
                standby=null
                hot.activate(frameResizeMode())
                player=hot.player
                playerView=hot.view
                oldView?.let { it.player=null; root.removeView(it) }
                main.post { oldPlayer?.release() }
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
                            if(player===p && generation==ticket) applyPlaybackDisplayMode(frameRate)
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
                        progressBar.visibility=View.VISIBLE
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
                        main.post { if(recommendationFeedMode) prefetchRecommendationFeedStream() else prefetchAhead() }
                        if(hud.visibility==View.VISIBLE) updatePlaybackText()
                    }
                    if(state==Player.STATE_BUFFERING) {
                        val wasPrefetching=prefetchJob?.isDone==false || recommendationStreamJob?.isDone==false
                        if(bufferingSince==0L) {
                            bufferingSince=android.os.SystemClock.elapsedRealtime()
                            android.util.Log.i(
                                "HongguoTV",
                                "Playback buffering started position=${p.currentPosition} buffered=${p.bufferedPosition} "+
                                    "prefetching=$wasPrefetching",
                            )
                        }
                        discardStandby()
                        if(!firstReady) standbyNextAt=android.os.SystemClock.elapsedRealtime()+PREFETCH_BUFFER_PAUSE_MS
                        stopPrefetch()
                        if(recommendationStreamJob!=null) cancelRecommendationStreamPrefetch()
                        if(!firstReady || wasPrefetching) {
                            prefetchNextAt=android.os.SystemClock.elapsedRealtime()+PREFETCH_BUFFER_PAUSE_MS
                        }
                        if(wasPrefetching) android.util.Log.i(
                            "HongguoTV",
                            "Paused episode prefetch while buffering: position=${p.currentPosition} buffered=${p.bufferedPosition}",
                        )
                    }
                    syncMediaSession()
                    if(state==Player.STATE_ENDED) {
                        saveProgress(true)
                        if(sleepTimer.episodeEnded()) stopForSleep()
                        else if(recommendationFeedMode) {
                            if(recommendationFeedSwitching || recommendationFeedPendingDirection!=0) return
                            if(!foreground || !requestedAutoplay || pausedForLifecycle || !switchRecommendationFeed(1)) {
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
                        val event=if(hot!=null) "predecoded handoff" else "first frame"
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
                    if(hud.visibility==View.VISIBLE) updatePlaybackText()
                    syncMediaSession()
                }
                override fun onPlaybackParametersChanged(parameters: PlaybackParameters) { if(active()) syncMediaSession() }
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,newPosition: Player.PositionInfo,reason: Int) { if(active()) syncMediaSession() }
                override fun onPlayerError(error: PlaybackException) { if(active()) playerFailure(error) }
            }
            playerListener=listener; p.addListener(listener)
            val shouldPlay=foreground && requestedAutoplay && !pausedForLifecycle && playerSidebar==null
            if(hot!=null) {
                p.playWhenReady=shouldPlay
                listener.showFirstFrame()
                listener.onPlaybackStateChanged(p.playbackState)
                val frameRate=p.videoFormat?.frameRate?.takeIf { it>0f }
                if(frameRate!=null) applyPlaybackDisplayMode(frameRate)
                hot.view.postOnAnimation {
                    if(player===p) {
                        if(frameRate==null) p.videoFormat?.frameRate?.takeIf { it>0f }?.let(::applyPlaybackDisplayMode)
                        android.util.Log.i("HongguoTV","Episode handoff nextVsyncMs=${android.os.SystemClock.elapsedRealtime()-playbackStarted}")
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
        playbackPoster=null
        poster.animate().alpha(0f).setDuration(180).withEndAction {
            (poster.parent as? android.view.ViewGroup)?.removeView(poster)
        }.start()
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
    private inner class EpisodeStandby(val video: RemoteVideo,val view: PlayerView,val player: ExoPlayer,val position: Long): Player.Listener {
        private var rendered=false
        override fun onRenderedFirstFrame() {
            if(standby!==this) return
            rendered=true
            android.util.Log.i("HongguoTV","Standby first frame preview=$recommendationFeedMode position=$position")
        }
        override fun onPlayerError(error: PlaybackException) {
            if(standby!==this) return
            standbyDisabled=true
            android.util.Log.w("HongguoTV","Standby disabled: ${error.errorCodeName}")
            discardStandby()
        }
        fun ready()=rendered && player.playbackState==Player.STATE_READY &&
            player.currentTracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
        fun activate(mode: Int) {
            player.removeListener(this)
            view.resizeMode=mode
            player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),true)
            player.setHandleAudioBecomingNoisy(true)
        }
    }
    private fun discardStandby() {
        val old=standby ?: return
        standby=null
        old.player.removeListener(old)
        old.view.player=null
        root.removeView(old.view)
        old.player.release()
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
                if(waiting && !parameters.playWhenReady && parameters.bufferedDurationUs>=3_000_000L) false
                else {
                    if(parameters.playWhenReady) waiting=false
                    super.shouldContinueLoading(parameters)
                }
        }
        return ExoPlayer.Builder(this,renderers).setLoadControl(load).build()
    }
    private fun prepareStandby(remote: RemoteVideo,id: String,position: Long=0L) {
        try {
            val view=newPlaybackView(PlaybackSurfaceKind.TEXTURE_VIEW)
            val next=buildEpisodePlayer(true)
            val slot=EpisodeStandby(remote,view,next,position)
            standby=slot
            root.addView(view,0,FrameLayout.LayoutParams(-1,-1))
            view.player=next
            next.addListener(slot)
            next.setMediaSource(playbackSource(remote,id),position)
            next.prepare()
        } catch(error: RuntimeException) {
            standbyDisabled=true
            discardStandby()
            android.util.Log.w("HongguoTV","Standby unavailable",error)
        }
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
    }
    private fun prunePreparedEpisodes(keep: Set<String>) {
        val iterator=preparedEpisodes.entries.iterator()
        while(iterator.hasNext()) {
            val entry=iterator.next()
            if(entry.key in keep) continue
            iterator.remove()
            if(standby?.video===entry.value.opened.video) discardStandby()
            entry.value.opened.close()
            closeTransport(entry.value.http)
        }
    }
    private fun cancelPrefetch() {
        discardStandby()
        stopPrefetch()
        cancelRecommendationStreamPrefetch()
        prunePreparedEpisodes(emptySet())
        episodeRetries.switchTo(emptyList()); prefetchNextAt=0
    }
    private fun recordPrefetch(success: Boolean) {
        val delay=prefetchBackoff.record(success,android.os.SystemClock.elapsedRealtime())
        if(delay>0) android.util.Log.i("HongguoTV","Background prefetch paused after misses delayMs=$delay")
    }
    private fun warmPrefetch(remote: RemoteVideo,distant: Boolean) {
        if(distant) remote.warmForPlayback(512L*1024) else remote.warmForPlayback()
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
        if(episodeIndex<data.episodes.lastIndex && standby==null && !standbyDisabled && now>=standbyNextAt &&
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
        progressBar.visibility=View.GONE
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
        player?.pause(); progressBar.visibility=View.GONE; playbackSpinner?.visibility=View.GONE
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
        recommendationInfo?.let { root.removeView(it) }
        setPlayerChannelFocusable(false)
        val pad=dp(widthDp()*.042f)
        val info=column().apply {
            setPadding(pad,dp(18),pad,dp(26))
            background=TvStyle.playerShade()
            isFocusable=false
            isClickable=false
        }
        info.addView(text(data.series.title,24f,Color.WHITE).apply {
            typeface=TvStyle.titleTypeface(); letterSpacing=(-.015f)
            maxLines=1; ellipsize=TextUtils.TruncateAt.END
            setShadowLayer(dp(12).toFloat(),0f,dp(3).toFloat(),Color.argb(220,0,0,0))
        })
        val synopsis=data.series.description.trim().ifBlank { data.series.tags.trim() }
        if(synopsis.isNotBlank()) {
            info.addView(text(synopsis,13.5f,Color.argb(232,255,255,255)).apply {
                setPadding(0,dp(7),0,0)
                maxLines=1; ellipsize=TextUtils.TruncateAt.END
                setShadowLayer(dp(8).toFloat(),0f,dp(2).toFloat(),Color.argb(190,0,0,0))
            })
        }
        root.addView(info,FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM))
        recommendationInfo=info
    }
    private fun hideRecommendationInfo() {
        recommendationInfo?.let { root.removeView(it) }
        recommendationInfo=null
    }
    private fun showHud() {
        if(screen!="player" || recommendationFeedMode) return
        hud.visibility=View.VISIBLE
        progressBar.visibility=View.VISIBLE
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
                val work=RelatedWorks.nextSeason(data.series,repository.related(seriesId))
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
    private fun skipEpisode(direction: Int) {
        if(!foreground || screen!="player") return
        if(recommendationFeedMode) { switchRecommendationFeed(direction); return }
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
        cancelRecommendationSelection()
        discardStandby()
        // Keep the recommendation page/detail jobs alive: cancelling an in-flight
        // next-page request would advance the server cursor without appending its
        // items, and BACK must return to an intact feed.
        cancelRecommendationStreamPrefetch()
        hideRecommendationInfo()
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
     */
    private fun releasePlayer(keepRightHold: Boolean=false) {
        if(!keepRightHold) cancelRightHold()
        else clearSpeedHint()
        cancelRecovery(); cancelPrefetch(); cancelPlaybackControlsAutoHide(); mediaSession.deactivate(); tvTools.close()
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
        playbackPoster?.animate()?.cancel(); playbackPoster=null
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
                    KeyEvent.KEYCODE_MEDIA_NEXT -> skipEpisode(1)
                    KeyEvent.KEYCODE_MEDIA_PREVIOUS -> skipEpisode(-1)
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
                    skipEpisode(if(key==KeyEvent.KEYCODE_DPAD_UP) -1 else 1)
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
                            if(panel && tab!=TAB_RECOMMEND) return super.dispatchKeyEvent(event)
                            hidePlaybackOverlay(); skipEpisode(-1)
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> if(event.repeatCount==0 && !focusInside(playerChannelNav)) {
                            if(panel) hidePlaybackOverlay(); skipEpisode(1)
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
    override fun onResume() {
        super.onResume(); foreground=true; main.removeCallbacks(tick); main.post(tick)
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
        restoreStoppedPage=true; generation++; cancelWork(); cancelRecommendationFeedJobs(); cancelCatalogPrefetch()
        tvTools.close()
        if(screen=="player") { startPosition=currentPosition(); saveProgress(); releasePlayer() }
        artwork.cancelPage(clearMemory=true); library.flush(); super.onStop()
    }
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if(::artwork.isInitialized) artwork.trimMemory(level)
        if(level>=android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) cancelPrefetch()
    }
    override fun onDestroy() {
        generation++; cancelWork(); cancelRecommendationFeedJobs()
        if(networkRegistered) connectivity.unregisterNetworkCallback(networkCallback)
        favoriteMonitor.destroy(); tvTools.destroy(); updater.destroy(); saveProgress(); releasePlayer(); library.close()
        if(::cloudAccount.isInitialized) cloudAccount.destroy()
        artwork.close(); releaseCatalogViews(); mediaSession.release(); main.removeCallbacksAndMessages(null)
        cancelCatalogPrefetch()
        io.shutdownNow(); relatedWorker.shutdownNow(); prefetchWorker.shutdownNow(); catalogPrefetchWorker.shutdownNow()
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
