// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.ImageView
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import com.hongguotv.core.DanmakuPrefs
import com.hongguotv.core.PlaybackQuality
import com.hongguotv.core.PlaybackSpeed
import com.hongguotv.core.RelatedWork
import com.hongguotv.core.SkipSettings
import com.hongguotv.core.VideoFrameMode

enum class PlayerSidebarTab { EPISODES, SETTINGS }

data class PlayerSidebarState(
    val title: String,
    val cover: String?,
    val synopsis: String,
    val episodeCount: Int,
    val current: Int,
    val speed: Float,
    val quality: Int,
    val actualQuality: String,
    val frameMode: VideoFrameMode,
    val danmaku: Boolean,
    val danmakuSize: Int,
    val danmakuSpeed: Int,
    val danmakuRows: Int,
    val danmakuAlpha: Int,
    val sleepLabel: String,
    val skip: SkipSettings = SkipSettings(),
    val seriesId: String = "",
    val series: List<RelatedWork> = emptyList(),
    val favorite: Boolean = false,
    val queued: Boolean = false,
)

/**
 * Full-height player sidebar modelled after video-pro's ClassicMorePanel. Selection and
 * playback settings share one focus-safe surface instead of separate dialogs.
 */
class PlayerSidebar(
    private val activity: Activity,
    private var state: PlayerSidebarState,
    private val loadCover: (ImageView, String) -> Unit,
    private val locate: (Int, View, (Int) -> Unit) -> Unit,
    private val selectEpisode: (Int) -> Unit,
    private val selectSeries: (RelatedWork, View) -> Unit,
    private val toggleFavorite: () -> Boolean,
    private val toggleQueued: () -> Boolean,
    private val setSpeed: (Float) -> Unit,
    private val setQuality: (Int) -> Unit,
    private val setFrameMode: (VideoFrameMode) -> Unit,
    private val setDanmaku: (Boolean) -> Unit,
    private val setDanmakuSize: (Int) -> Unit,
    private val setDanmakuSpeed: (Int) -> Unit,
    private val setDanmakuRows: (Int) -> Unit,
    private val setDanmakuAlpha: (Int) -> Unit,
    private val setSkip: (SkipSettings) -> Unit,
    private val openSkipPicker: (Boolean, View, (Long) -> Unit) -> Unit,
    private val openSleep: (View) -> Unit,
    private val restart: () -> Unit,
    private val resetCapabilities: () -> Unit,
    private val closed: () -> Unit,
) {
    private val dialog = Dialog(activity)
    private val accent = TvStyle.accent
    private val accentSoft = TvStyle.accentBright
    private val muted = TvStyle.muted
    private val chipColor = Color.rgb(36, 36, 40)
    private val chipActive = TvStyle.accentDim
    private val groupSize = 60
    private var page = state.current / groupSize
    private var tab = PlayerSidebarTab.EPISODES
    private var firstFocus: View? = null
    private var focusEpisode: Int? = null
    private var contentScroll: ScrollView? = null
    private var lastFocusTag: String? = null
    private var favoriteChip: ImageView? = null
    private var queuedChip: ImageView? = null
    private var libraryActions: LinearLayout? = null

    private fun dp(n: Number) = (n.toFloat() * activity.resources.displayMetrics.density).toInt()

    private fun label(value: String, size: Float, color: Int = TvStyle.text) =
        TextView(activity).apply {
            text = value
            textSize = size
            setTextColor(color)
            includeFontPadding = false
            typeface = TvStyle.typeface(false)
            letterSpacing = .005f
        }

    private fun panelBackground() =
        GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.rgb(38, 38, 42), Color.rgb(22, 22, 25), Color.rgb(14, 14, 16)),
        ).apply {
            cornerRadii = floatArrayOf(
                dp(28).toFloat(), dp(28).toFloat(),
                0f, 0f,
                0f, 0f,
                dp(28).toFloat(), dp(28).toFloat(),
            )
            setStroke(dp(1).coerceAtLeast(1), Color.argb(68, 255, 255, 255))
        }

    private fun chipBackground(focused: Boolean, selected: Boolean, currentEpisode: Boolean = false) =
        TvStyle.shape(
            activity,
            when {
                focused -> Color.WHITE
                currentEpisode -> accent
                selected -> chipActive
                else -> chipColor
            },
            when {
                focused -> Color.WHITE
                currentEpisode -> TvStyle.accentBright
                selected -> TvStyle.accent
                else -> TvStyle.outline
            },
            11,
            if (focused || currentEpisode) 2f else 1f,
        )

    private fun chipTextColor(focused: Boolean, selected: Boolean, currentEpisode: Boolean = false) =
        when {
            focused -> Color.BLACK
            currentEpisode -> Color.WHITE
            selected -> accentSoft
            else -> TvStyle.text
        }

    private fun chip(
        value: String,
        selected: Boolean = false,
        currentEpisode: Boolean = false,
        compact: Boolean = false,
        focusKey: String? = null,
        onFocused: ((View) -> Unit)? = null,
        action: (() -> Unit)? = null,
    ) = label(value, if (compact) 12.5f else 13.5f, chipTextColor(false, selected, currentEpisode)).apply {
        id = View.generateViewId()
        if (focusKey != null) tag = focusKey
        gravity = Gravity.CENTER
        isFocusable = true
        isFocusableInTouchMode = true
        minHeight = dp(if (compact) 30 else 34)
        setPadding(dp(9), dp(4), dp(9), dp(4))
        background = chipBackground(false, selected, currentEpisode)
        setOnFocusChangeListener { view, focused ->
            (view as TextView).apply {
                background = chipBackground(focused, selected, currentEpisode)
                setTextColor(chipTextColor(focused, selected, currentEpisode))
                typeface = TvStyle.typeface(focused || selected)
            }
            if (focused) {
                if (focusKey != null) lastFocusTag = focusKey
                onFocused?.invoke(view)
            }
        }
        action?.let { setOnClickListener { it() } }
    }

    fun show(initial: PlayerSidebarTab = PlayerSidebarTab.EPISODES) {
        tab = initial
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setOnDismissListener { closed() }
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setDimAmount(.55f)
            setGravity(Gravity.END or Gravity.TOP)
            attributes = attributes.apply {
                width = minOf(dp(560), (activity.resources.displayMetrics.widthPixels * .82f).toInt())
                height = WindowManager.LayoutParams.MATCH_PARENT
            }
        }
        render()
        dialog.show()
        dialog.window?.setLayout(
            minOf(dp(560), (activity.resources.displayMetrics.widthPixels * .82f).toInt()),
            WindowManager.LayoutParams.MATCH_PARENT,
        )
        restoreFocusAfterRender()
    }

    fun dismiss() = dialog.dismiss()

    /**
     * The official related-work request runs while the sidebar is already usable. Replace
     * the series strip in place (via a full re-render) without stealing focus from the
     * episode/page chip the user is currently on or jumping the episode list back to top.
     */
    fun updateSeries(seasons: List<RelatedWork>) {
        if (state.series == seasons) return
        state = state.copy(series = seasons)
        if (!dialog.isShowing || tab != PlayerSidebarTab.EPISODES) return
        val previousScroll = contentScroll?.scrollY ?: 0
        render()
        restoreFocusAfterRender(previousScroll)
    }

    private fun restoreFocusAfterRender(scrollY: Int = -1) {
        val focusTag = lastFocusTag
        dialog.window?.decorView?.post {
            if (scrollY >= 0) contentScroll?.scrollTo(0, scrollY)
            val target = focusTag?.let { dialog.window?.decorView?.findViewWithTag<View>(it) }
            (target ?: firstFocus)?.requestFocus()
        }
    }

    private fun render() {
        firstFocus = null
        favoriteChip = null
        queuedChip = null
        libraryActions = null
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(28), dp(22), dp(28), dp(22))
            background = panelBackground()
        }
        panel.addView(buildHeader())
        val tabs = buildTabs()
        panel.addView(tabs, LinearLayout.LayoutParams(-1, dp(38)).apply { topMargin = dp(18) })
        val content = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
        }
        contentScroll = content
        panel.addView(content, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(14) })
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(body, LinearLayout.LayoutParams(-1, -2))
        val rows = if (tab == PlayerSidebarTab.EPISODES) buildEpisodes(body) else buildSettings(body)
        wireNavigation(tabs, rows)
        wireLibraryActions(tabs, rows)
        dialog.setContentView(panel)
    }

    private fun buildHeader(): LinearLayout {
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
            minimumHeight = dp(118)
        }
        val art = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = TvStyle.poster(activity, 9)
            clipToOutline = true
            outlineProvider = ViewOutlineProviderCompat(dp(9).toFloat())
            contentDescription = "剧集封面"
        }
        header.addView(art, LinearLayout.LayoutParams(dp(84), dp(112)).apply { rightMargin = dp(16) })
        val copy = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        // Title and the two library actions share one row: the title takes whatever
        // width is left and ellipsizes, the actions keep their natural width on the
        // right so a long series name can never push them off the panel.
        val titleRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            label(state.title, 24f).apply {
                typeface = TvStyle.titleTypeface()
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                letterSpacing = -.02f
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        titleRow.addView(
            buildLibraryActions(),
            LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(10) },
        )
        copy.addView(titleRow, LinearLayout.LayoutParams(-1, -2))
        copy.addView(
            label(
                state.synopsis.trim().ifBlank { "暂无简介" },
                12f,
                if (state.synopsis.isBlank()) muted else TvStyle.mutedBright,
            ).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setLineSpacing(0f, 1.25f)
                setPadding(0, dp(8), 0, 0)
            },
        )
        header.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        state.cover?.takeIf { it.isNotBlank() }?.let { loadCover(art, it) }
        return header
    }

    private fun buildTabs(): LinearLayout {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = TvStyle.shape(activity, TvStyle.raised, TvStyle.outline, 11)
        }
        val items = listOf(PlayerSidebarTab.EPISODES to "选集", PlayerSidebarTab.SETTINGS to "播放设置")
        val views = items.map { (target, name) ->
            chip(name, selected = tab == target, compact = true, focusKey = "tab:${target.name}") {
                if (tab != target) {
                    tab = target
                    render()
                    restoreFocusAfterRender()
                }
            }.apply {
                minHeight = dp(32)
                setPadding(dp(8), 0, dp(8), 0)
            }
        }
        views.forEachIndexed { index, view ->
            bar.addView(view, LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                if (index > 0) leftMargin = dp(3)
            })
        }
        views.forEachIndexed { index, view ->
            view.nextFocusLeftId = views[(index - 1 + views.size) % views.size].id
            view.nextFocusRightId = views[(index + 1) % views.size].id
            view.nextFocusUpId = view.id
        }
        return bar
    }

    /**
     * The library actions are a focus row of their own, above the tab bar and in the
     * same order the panel draws them: 收藏 / 加入稍后观看 → 选集 / 播放设置 → content.
     * They are reachable from both tabs because a user who opened 播放设置 to change
     * the speed should not have to leave it to save a series for later.
     */
    private fun wireLibraryActions(tabs: LinearLayout, rows: List<MutableList<View>>) {
        val actions = libraryActions ?: return
        val favorite = favoriteChip ?: return
        val queued = queuedChip ?: return
        val tabViews = (0 until tabs.childCount).map { tabs.getChildAt(it) }
        val selectedTab = tabViews.firstOrNull { it.isSelected }?.id ?: tabViews.firstOrNull()?.id ?: favorite.id
        favorite.nextFocusLeftId = favorite.id
        favorite.nextFocusRightId = queued.id
        favorite.nextFocusUpId = favorite.id
        favorite.nextFocusDownId = selectedTab
        queued.nextFocusLeftId = favorite.id
        queued.nextFocusRightId = queued.id
        queued.nextFocusUpId = queued.id
        queued.nextFocusDownId = selectedTab
        // UP from the tab bar now lands on the actions instead of dead-ending, and
        // the content rows keep pointing at the tab bar exactly as before.
        tabViews.forEach { it.nextFocusUpId = favorite.id }
    }

    /**
     * The two library actions sit on the title row, right-aligned.
     *
     * They are icon-only: the header has one line and it belongs to the series title, so
     * the actions carry no label. They toggle in place — the icon swaps between its
     * outline and filled shape and the sidebar keeps its focus, so a user never loses
     * their place in the episode grid by saving a series.
     */
    private fun buildLibraryActions(): LinearLayout {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val favorite = iconButton(
            R.drawable.ic_favorite_border,
            R.drawable.ic_favorite,
            state.favorite,
            "action:favorite",
            "收藏这部剧",
            "已收藏，按下取消收藏",
        ) {
            state = state.copy(favorite = toggleFavorite())
            repaintLibraryActions()
        }
        val queued = iconButton(
            R.drawable.ic_watch_later_border,
            R.drawable.ic_watch_later,
            state.queued,
            "action:queued",
            "加入稍后观看",
            "已加入稍后观看，按下移出",
        ) {
            state = state.copy(queued = toggleQueued())
            repaintLibraryActions()
        }
        bar.addView(favorite, LinearLayout.LayoutParams(dp(34), dp(34)))
        bar.addView(queued, LinearLayout.LayoutParams(dp(34), dp(34)).apply { leftMargin = dp(6) })
        favoriteChip = favorite
        queuedChip = queued
        libraryActions = bar
        return bar
    }

    /**
     * A square icon control in the header: outline while off, filled while on.
     *
     * The label stays off the panel — the header has one line for the series title —
     * so the state reads from the icon's fill and the focus ring, and the spoken
     * state lives in the content description.
     */
    private fun iconButton(
        offIcon: Int,
        onIcon: Int,
        active: Boolean,
        focusKey: String,
        offDescription: String,
        onDescription: String,
        action: () -> Unit,
    ) = ImageView(activity).apply {
        id = View.generateViewId()
        tag = focusKey
        isFocusable = true
        isFocusableInTouchMode = true
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(7), dp(7), dp(7), dp(7))
        fun paint(focused: Boolean, on: Boolean) {
            setImageResource(if (on) onIcon else offIcon)
            background = chipBackground(focused, on)
            imageTintList = ColorStateList.valueOf(chipTextColor(focused, on))
            contentDescription = if (on) onDescription else offDescription
        }
        paint(false, active)
        setOnFocusChangeListener { view, focused ->
            paint(focused, active)
            if (focused) lastFocusTag = focusKey
        }
        setOnClickListener { action() }
    }

    private fun repaintLibraryActions() {
        favoriteChip?.apply { paintIcon(this, R.drawable.ic_favorite_border, R.drawable.ic_favorite, state.favorite, "收藏这部剧", "已收藏，按下取消收藏") }
        queuedChip?.apply { paintIcon(this, R.drawable.ic_watch_later_border, R.drawable.ic_watch_later, state.queued, "加入稍后观看", "已加入稍后观看，按下移出") }
    }

    private fun paintIcon(
        view: ImageView,
        offIcon: Int,
        onIcon: Int,
        active: Boolean,
        offDescription: String,
        onDescription: String,
    ) {
        val focused = view.isFocused
        view.setImageResource(if (active) onIcon else offIcon)
        view.background = chipBackground(focused, active)
        view.imageTintList = ColorStateList.valueOf(chipTextColor(focused, active))
        view.contentDescription = if (active) onDescription else offDescription
    }

    private fun buildEpisodes(body: LinearLayout): List<MutableList<View>> {
        val rows = mutableListOf<MutableList<View>>()
        buildSeries(body)?.let { rows += it }
        body.addView(
            label("当前第 ${state.current + 1} 集", 12f, muted).apply {
                setPadding(dp(2), 0, 0, dp(9))
            },
        )
        val pages = (0 until ((state.episodeCount + groupSize - 1) / groupSize)).toList()
        val pageScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val pageRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val pageViews = mutableListOf<View>()
        if (pages.size > 1) {
            pages.forEach { value ->
                val pageChip = chip(
                    "${value * groupSize + 1}-${minOf((value + 1) * groupSize, state.episodeCount)}",
                    selected = value == page,
                    compact = true,
                    focusKey = "page:$value",
                    onFocused = { reveal(pageScroll, it) },
                ) {
                    page = value
                    render()
                    restoreFocusAfterRender()
                }
                pageRow.addView(pageChip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT).apply {
                    if (pageViews.isNotEmpty()) leftMargin = dp(6)
                })
                pageViews += pageChip
            }
            val jump = chip(
                "跳转",
                compact = true,
                focusKey = "jump",
                onFocused = { reveal(pageScroll, it) },
            )
            pageRow.addView(jump, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT).apply { leftMargin = dp(6) })
            pageViews += jump
            jump.setOnClickListener {
                locate(state.current, jump) { target ->
                    page = target / groupSize
                    focusEpisode = target
                    lastFocusTag = "episode:$target"
                    render()
                    restoreFocusAfterRender()
                }
            }
            pageScroll.addView(pageRow, android.widget.FrameLayout.LayoutParams(android.widget.FrameLayout.LayoutParams.WRAP_CONTENT, android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
            body.addView(pageScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(30)).apply { bottomMargin = dp(12) })
        }
        val start = page * groupSize
        val end = minOf((page + 1) * groupSize, state.episodeCount)
        val targetFocus = focusEpisode ?: state.current
        (start until end).toList().chunked(5).forEach { indexes ->
            val line = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val rowViews = mutableListOf<View>()
            indexes.forEach { index ->
                val item = chip(
                    "${index + 1}",
                    currentEpisode = index == state.current,
                    compact = false,
                    focusKey = "episode:$index",
                ) {
                    if (index == state.current) dismiss() else selectEpisode(index)
                }.apply {
                    contentDescription = "第 ${index + 1} 集" + if (index == state.current) "，当前播放" else ""
                }
                line.addView(item, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                    if (rowViews.isNotEmpty()) leftMargin = dp(8)
                })
                rowViews += item
                if (index == targetFocus) firstFocus = item
            }
            repeat(5 - indexes.size) {
                line.addView(Space(activity), LinearLayout.LayoutParams(0, 1, 1f).apply {
                    if (rowViews.isNotEmpty()) leftMargin = dp(8)
                })
            }
            body.addView(line, LinearLayout.LayoutParams(-1, dp(42)).apply { bottomMargin = dp(8) })
            rows += rowViews
        }
        focusEpisode = null
        if (pageViews.isNotEmpty()) {
            pageViews.forEachIndexed { index, view ->
                view.nextFocusLeftId = pageViews[(index - 1 + pageViews.size) % pageViews.size].id
                view.nextFocusRightId = pageViews[(index + 1) % pageViews.size].id
            }
            // Keep the focus rows in the same top-to-bottom order as the visuals:
            // optional series strip, page group strip, then the episode grid.
            rows.add(if (rows.isEmpty()) 0 else 1, pageViews)
        }
        firstFocus = firstFocus ?: rows.firstOrNull()?.firstOrNull()
        return rows
    }

    private fun buildSeries(body: LinearLayout): MutableList<View>? {
        val seasons = state.series.takeIf { it.size > 1 } ?: return null
        val heading = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, 0, dp(7))
        }
        heading.addView(label("系列剧", 12f, accentSoft))
        val released = seasons.count { !it.upcoming }
        val upcoming = seasons.size - released
        val summary = if (upcoming > 0) "已上线 $released 季 · $upcoming 季待上线" else "共 $released 季"
        heading.addView(
            label("$summary · 左右切换", 10.5f, muted).apply {
                setPadding(dp(8), 0, 0, 0)
            },
        )
        body.addView(heading)
        val scroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val line = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val items = mutableListOf<View>()
        seasons.forEach { work ->
            val current = work.series.id == state.seriesId
            val status = when {
                current -> "本剧"
                work.upcoming -> "待上线"
                else -> work.series.badge.trim().ifBlank { "已上线" }
            }
            val item = chip(
                "${work.season.ifBlank { "本剧" }} · $status",
                selected = current,
                currentEpisode = current,
                compact = true,
                focusKey = "series:${work.series.id}",
                onFocused = { reveal(scroll, it) },
            )
            item.maxLines = 1
            item.ellipsize = TextUtils.TruncateAt.END
            item.contentDescription =
                "${work.season.ifBlank { "本剧" }}，${work.series.title}，$status"
            item.setOnClickListener { selectSeries(work, item) }
            line.addView(item, LinearLayout.LayoutParams(dp(136), dp(32)).apply {
                if (items.isNotEmpty()) leftMargin = dp(6)
            })
            items += item
        }
        scroll.addView(
            line,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        body.addView(scroll, LinearLayout.LayoutParams(-1, dp(32)).apply { bottomMargin = dp(12) })
        return items
    }

    private fun reveal(scroll: HorizontalScrollView, view: View) {
        scroll.post {
            val left = scroll.scrollX
            val right = left + scroll.width
            val target = when {
                view.left < left -> view.left
                view.right > right -> view.right - scroll.width
                else -> left
            }
            if (target != left) scroll.smoothScrollTo(target.coerceAtLeast(0), 0)
        }
    }

    private fun settingRow(
        body: LinearLayout,
        title: String,
        values: List<String>,
        selected: Int,
        onPick: (Int) -> Unit,
    ): MutableList<View> {
        val line = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(38)
            setPadding(0, dp(2), 0, dp(2))
        }
        line.addView(label(title, 12f, muted), LinearLayout.LayoutParams(dp(76), -2))
        val choices = mutableListOf<View>()
        var selectedIndex = selected
        val chipViews = values.mapIndexed { index, value ->
            chip(
                value,
                selected = index == selectedIndex,
                compact = true,
                focusKey = "setting:$title:$index",
            ) {
                if (selectedIndex != index) {
                    selectedIndex = index
                    onPick(index)
                    if (dialog.isShowing) {
                        render()
                        restoreFocusAfterRender()
                    }
                }
            }
        }
        chipViews.forEachIndexed { index, view ->
            line.addView(view, LinearLayout.LayoutParams(0, dp(30), 1f).apply {
                if (index > 0) leftMargin = dp(5)
            })
            choices += view
        }
        body.addView(line, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) })
        return choices
    }

    private fun buildSettings(body: LinearLayout): List<MutableList<View>> {
        val rows = mutableListOf<MutableList<View>>()
        body.addView(label("画面与播放", 11f, accentSoft).apply { setPadding(0, 0, 0, dp(7)) })
        val qualityChoices = settingRow(
            body,
            "分辨率上限",
            PlaybackQuality.options.map { "${it}P" },
            PlaybackQuality.options.indexOf(state.quality).coerceAtLeast(0),
        ) {
            val value = PlaybackQuality.options[it]
            state = state.copy(quality = value)
            setQuality(value)
        }
        rows += qualityChoices
        rows += settingRow(
            body,
            "倍速",
            PlaybackSpeed.options.map(PlaybackSpeed::label),
            PlaybackSpeed.options.indexOf(state.speed).coerceAtLeast(0),
        ) {
            val value = PlaybackSpeed.options[it]
            state = state.copy(speed = value)
            setSpeed(value)
        }
        rows += settingRow(
            body,
            "画面",
            VideoFrameMode.entries.map { it.label },
            VideoFrameMode.entries.indexOf(state.frameMode).coerceAtLeast(0),
        ) {
            val value = VideoFrameMode.entries[it]
            state = state.copy(frameMode = value)
            setFrameMode(value)
        }

        rows += buildSkipGroup(body)

        body.addView(label("弹幕", 11f, accentSoft).apply { setPadding(0, dp(13), 0, dp(7)) })
        rows += settingRow(body, "显示", listOf("关闭", "开启"), if (state.danmaku) 1 else 0) {
            state = state.copy(danmaku = it == 1)
            setDanmaku(it == 1)
        }
        rows += settingRow(
            body,
            "字号",
            DanmakuPrefs.textSizes.indices.map(DanmakuPrefs::sizeLabel),
            state.danmakuSize,
        ) {
            state = state.copy(danmakuSize = it)
            setDanmakuSize(it)
        }
        rows += settingRow(
            body,
            "速度",
            DanmakuPrefs.travelSecs.indices.map(DanmakuPrefs::speedLabel),
            state.danmakuSpeed,
        ) {
            state = state.copy(danmakuSpeed = it)
            setDanmakuSpeed(it)
        }
        rows += settingRow(
            body,
            "行数",
            DanmakuPrefs.rowCounts.indices.map(DanmakuPrefs::rowsLabel),
            state.danmakuRows,
        ) {
            state = state.copy(danmakuRows = it)
            setDanmakuRows(it)
        }
        rows += settingRow(
            body,
            "透明度",
            DanmakuPrefs.alphas.indices.map(DanmakuPrefs::alphaLabel),
            state.danmakuAlpha,
        ) {
            state = state.copy(danmakuAlpha = it)
            setDanmakuAlpha(it)
        }

        body.addView(label("观看", 11f, accentSoft).apply { setPadding(0, dp(13), 0, dp(7)) })
        val sleepRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        sleepRow.addView(label("定时停止", 12f, muted), LinearLayout.LayoutParams(dp(76), -2))
        lateinit var sleep: TextView
        sleep = chip(
            "定时 ${state.sleepLabel}",
            compact = true,
            focusKey = "setting:sleep",
        ) { openSleep(sleep) }
        sleepRow.addView(sleep, LinearLayout.LayoutParams(0, dp(30), 1f))
        body.addView(sleepRow, LinearLayout.LayoutParams(-1, dp(36)))
        rows += mutableListOf(sleep)

        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val restartChip = chip("从头播放", compact = true, focusKey = "setting:restart") { restart() }
        val resetChip = chip("重置设备能力记录", compact = true, focusKey = "setting:reset") { resetCapabilities() }
        actionRow.addView(restartChip, LinearLayout.LayoutParams(0, dp(32), 1f).apply { rightMargin = dp(6) })
        actionRow.addView(resetChip, LinearLayout.LayoutParams(0, dp(32), 1f))
        body.addView(actionRow)
        rows += mutableListOf(restartChip, resetChip)
        firstFocus = qualityChoices.getOrNull(PlaybackQuality.options.indexOf(state.quality))
            ?: rows.firstOrNull()?.firstOrNull()
        return rows
    }

    /** "片头片尾": one switch row plus two tappable time cards, matching design A. */
    private fun buildSkipGroup(body: LinearLayout): List<MutableList<View>> {
        val heading = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(13), 0, dp(7))
        }
        heading.addView(label("片头片尾", 11f, accentSoft))
        heading.addView(
            label("自动跳过，时间可调", 10.5f, muted).apply { setPadding(dp(8), 0, 0, 0) },
        )
        val scope = label("本剧", 10f, muted).apply {
            setPadding(dp(8), dp(1), dp(8), dp(1))
            background = TvStyle.shape(activity, Color.TRANSPARENT, TvStyle.outline, 9)
        }
        heading.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        heading.addView(scope, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(8) })
        body.addView(heading)

        val switchRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(38)
            setPadding(0, dp(2), 0, dp(2))
        }
        switchRow.addView(label("自动跳过", 12f, muted), LinearLayout.LayoutParams(dp(76), -2))
        var enabled = state.skip.enabled
        val off = chip("关闭", selected = !enabled, compact = true, focusKey = "skip:off") {
            if (enabled) {
                enabled = false
                state = state.copy(skip = state.skip.copy(enabled = false))
                setSkip(state.skip)
                render()
                restoreFocusAfterRender()
            }
        }
        val on = chip("开启", selected = enabled, compact = true, focusKey = "skip:on") {
            if (!enabled) {
                enabled = true
                state = state.copy(skip = state.skip.copy(enabled = true))
                setSkip(state.skip)
                render()
                restoreFocusAfterRender()
            }
        }
        switchRow.addView(off, LinearLayout.LayoutParams(0, dp(30), 1f).apply { rightMargin = dp(5) })
        switchRow.addView(on, LinearLayout.LayoutParams(0, dp(30), 1f))
        body.addView(switchRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(2) })

        val timeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(38)
            setPadding(0, dp(2), 0, dp(2))
        }
        timeRow.addView(label("跳过时长", 12f, muted), LinearLayout.LayoutParams(dp(76), -2))
        lateinit var introCard: View
        lateinit var outroCard: View
        fun cardValue(ms: Long) = if (ms <= 0L) "关闭" else com.hongguotv.core.SkipSegments.label(ms)
        introCard = timeCard("片头", cardValue(state.skip.introMs), "skip:intro") { anchor ->
            openSkipPicker(true, anchor) { value ->
                state = state.copy(skip = state.skip.copy(introMs = value))
                setSkip(state.skip)
                if (dialog.isShowing) { render(); restoreFocusAfterRender() }
            }
        }
        outroCard = timeCard("片尾", cardValue(state.skip.outroMs), "skip:outro") { anchor ->
            openSkipPicker(false, anchor) { value ->
                state = state.copy(skip = state.skip.copy(outroMs = value))
                setSkip(state.skip)
                if (dialog.isShowing) { render(); restoreFocusAfterRender() }
            }
        }
        timeRow.addView(introCard, LinearLayout.LayoutParams(0, dp(30), 1f).apply { rightMargin = dp(5) })
        timeRow.addView(outroCard, LinearLayout.LayoutParams(0, dp(30), 1f))
        body.addView(timeRow, LinearLayout.LayoutParams(-1, -2))

        val hint = label(
            "只对当前剧集生效，新剧默认关闭。每集只自动跳一次，按返回键可立刻回到片头。",
            10.5f,
            muted,
        ).apply { setPadding(dp(2), dp(6), 0, 0); setLineSpacing(0f, 1.3f) }
        body.addView(hint)
        return listOf(mutableListOf(off, on), mutableListOf(introCard, outroCard))
    }

    private fun timeCard(tag: String, value: String, focusKey: String, open: (View) -> Unit): View {
        val tagView = label(tag, 12f, muted)
        val valueView = label(value, 12f, accentSoft).apply { typeface = TvStyle.typeface(true) }
        val chevron = label("›", 15f, muted)
        val card = LinearLayout(activity).apply {
            id = View.generateViewId()
            this.tag = focusKey
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            minimumHeight = dp(30)
            setPadding(dp(10), dp(4), dp(9), dp(4))
            background = TvStyle.shape(activity, chipColor, TvStyle.outline, 11)
            contentDescription = "$tag $value"
        }
        card.addView(tagView, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(7) })
        card.addView(valueView, LinearLayout.LayoutParams(-2, -2))
        card.addView(chevron, LinearLayout.LayoutParams(-2, -2).apply {
            weight = 1f
            gravity = Gravity.END
        })
        fun paint(focused: Boolean) {
            card.background = TvStyle.shape(
                activity,
                if (focused) Color.WHITE else chipColor,
                if (focused) Color.WHITE else TvStyle.outline,
                11,
                if (focused) 2f else 1f,
            )
            tagView.setTextColor(if (focused) Color.BLACK else muted)
            valueView.setTextColor(if (focused) Color.BLACK else accentSoft)
            chevron.setTextColor(if (focused) Color.BLACK else muted)
        }
        card.setOnFocusChangeListener { _, focused ->
            paint(focused)
            if (focused) lastFocusTag = focusKey
        }
        card.setOnClickListener { open(card) }
        return card
    }

    private fun wireNavigation(tabs: LinearLayout, rows: List<MutableList<View>>) {
        val tabViews = (0 until tabs.childCount).map { tabs.getChildAt(it) }
        tabViews.forEach { tabView ->
            tabView.nextFocusDownId = rows.firstOrNull()?.firstOrNull()?.id ?: tabView.id
        }
        rows.forEachIndexed { rowIndex, row ->
            row.forEachIndexed { index, view ->
                view.nextFocusLeftId = row[(index - 1 + row.size) % row.size].id
                view.nextFocusRightId = row[(index + 1) % row.size].id
                view.nextFocusUpId =
                    if (rowIndex == 0) tabViews.firstOrNull { it.isSelected }?.id ?: tabViews.first().id
                    else rows[rowIndex - 1][index.coerceAtMost(rows[rowIndex - 1].lastIndex)].id
                view.nextFocusDownId =
                    if (rowIndex == rows.lastIndex) view.id
                    else rows[rowIndex + 1][index.coerceAtMost(rows[rowIndex + 1].lastIndex)].id
            }
        }
        tabViews.forEachIndexed { index, tabView ->
            tabView.isSelected = index == tab.ordinal
        }
    }

    private class ViewOutlineProviderCompat(private val radius: Float) : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }
}
