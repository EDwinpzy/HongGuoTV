// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.hongguotv.core.SeriesReview
import com.hongguotv.core.SeriesReviewFormat

/**
 * Detail-page "剧评" section rendered below the episode grid.
 *
 * Focus contract with the host:
 *  - [firstFocusView] receives DOWN from the last episode row and exposes [upTargetId] for UP.
 *  - Re-renders (initial load, append, retry, expand toggle) restore focus by [View.getTag]
 *    only when focus was already inside the section, so auto-loading never steals focus.
 */
internal class SeriesReviewPanel(
    context: Context,
    private val loadAvatar: (ImageView, String) -> Unit,
    private val onToggleExpand: (String) -> Unit,
    private val onLoadMore: () -> Unit,
    private val onRetry: () -> Unit,
) : LinearLayout(context) {
    data class State(
        val items: List<SeriesReview>,
        val total: Long,
        val rating: Double,
        val ratingCount: Long,
        val hasMore: Boolean,
        val loading: Boolean,
        val error: Boolean,
        val expandedIds: Set<String>,
        val cursor: String = "",
    )

    private val headerRow: LinearLayout
    private val subtitleView: TextView
    private val listColumn: LinearLayout
    private val footerColumn: LinearLayout
    private val cardViews = linkedMapOf<String, View>()
    private var footerButton: View? = null
    private var wiredUpTargetId: Int = View.NO_ID

    var upTargetId: Int
        get() = wiredUpTargetId
        set(value) {
            wiredUpTargetId = value
            wireBoundaryFocus()
        }

    private val muted = TvStyle.muted
    private val bodyColor = Color.rgb(222, 222, 228)
    private val scoreColor = Color.rgb(255, 171, 64)

    init {
        orientation = VERTICAL
        headerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), 0)
        }
        subtitleView = label("", 12f, muted).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, 0, 0)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        headerRow.addView(label("剧评", 20f).apply { typeface = TvStyle.titleTypeface() })
        headerRow.addView(subtitleView, LayoutParams(0, -2, 1f))
        addView(headerRow, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        listColumn = LinearLayout(context).apply { orientation = VERTICAL }
        footerColumn = LinearLayout(context).apply { orientation = VERTICAL }
        addView(listColumn, LayoutParams(-1, -2))
        addView(footerColumn, LayoutParams(-1, -2))
    }

    fun render(state: State) {
        val focusedBefore = findFocus()
        val focusKeyBefore = focusedBefore?.let { findTaggedKey(it) }
        val hadFocus = focusKeyBefore != null

        subtitleView.text = buildString {
            if (state.rating > 0.0) append("${SeriesReviewFormat.scoreLabel(state.rating)} 分")
            if (state.ratingCount > 0L) {
                if (isNotEmpty()) append(" · ")
                append("${SeriesReviewFormat.formatCount(state.ratingCount)} 人评分")
            }
            if (state.total > 0L) {
                if (isNotEmpty()) append(" · ")
                append("共 ${SeriesReviewFormat.formatCount(state.total)} 条剧评")
            }
        }

        cardViews.clear()
        listColumn.removeAllViews()
        footerColumn.removeAllViews()
        footerButton = null

        if (state.items.isEmpty()) {
            when {
                state.loading -> listColumn.addView(statusLabel("正在加载剧评…"))
                state.error -> {
                    listColumn.addView(statusLabel("剧评暂时加载失败，请稍后重试"))
                    val retry = actionButton("重试", "retry", onRetry)
                    footerColumn.addView(retry, footerLp())
                    footerButton = retry
                }
                else -> listColumn.addView(statusLabel("暂无剧评，期待你的第一条剧评"))
            }
        } else {
            state.items.forEach { review ->
                val expanded = review.id in state.expandedIds
                val card = reviewCard(review, expanded)
                cardViews[review.id] = card
                listColumn.addView(card, LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            }
            when {
                state.loading -> {
                    // Keep the footer button focusable while loading so DPAD focus never
                    // falls back to the outer ScrollView; duplicate clicks are ignored
                    // by the host while a request is in flight.
                    val more = actionButton("正在加载更多剧评…", "more", onLoadMore)
                    footerColumn.addView(more, footerLp())
                    footerButton = more
                }
                state.error -> {
                    val retry = actionButton("加载失败，点击重试", "more", onLoadMore)
                    footerColumn.addView(retry, footerLp())
                    footerButton = retry
                }
                state.hasMore -> {
                    val more = actionButton("加载更多剧评", "more", onLoadMore)
                    footerColumn.addView(more, footerLp())
                    footerButton = more
                }
                else -> footerColumn.addView(statusLabel("已显示全部剧评"))
            }
        }

        wireBoundaryFocus()
        if (hadFocus) {
            post {
                val target = focusKeyBefore?.let { findViewByKey(it) }
                    ?: cardViews.values.firstOrNull()
                    ?: footerButton
                    ?: firstFocusView()
                target?.requestFocus()
            }
        }
    }

    fun firstFocusView(): View? =
        cardViews.values.firstOrNull() ?: footerButton?.takeIf { it.isFocusable }

    fun lastFocusView(): View? =
        footerButton ?: cardViews.values.lastOrNull()

    private fun wireBoundaryFocus() {
        val focusables = mutableListOf<View>()
        focusables.addAll(cardViews.values)
        footerButton?.takeIf { it.isFocusable }?.let { focusables += it }
        focusables.forEachIndexed { index, view ->
            view.nextFocusLeftId = view.id
            view.nextFocusRightId = view.id
            view.nextFocusUpId = if (index == 0) {
                if (upTargetId != View.NO_ID) upTargetId else view.id
            } else focusables[index - 1].id
            view.nextFocusDownId = if (index == focusables.lastIndex) view.id
            else focusables[index + 1].id
        }
    }

    private fun reviewCard(review: SeriesReview, expanded: Boolean): View {
        val card = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.TOP
            id = View.generateViewId()
            tag = "review:${review.id}"
            isFocusable = true
            isFocusableInTouchMode = true
            setPadding(dp(14), dp(12), dp(14), dp(12))
            contentDescription = "${review.userName}：${review.text}"
        }
        fun paintCard(focused: Boolean) {
            card.background = if (focused) TvStyle.card(context, true)
            else TvStyle.shape(context, TvStyle.surface, TvStyle.outline, 16)
        }
        paintCard(false)
        card.setOnFocusChangeListener { _, focused -> paintCard(focused) }
        card.setOnClickListener { onToggleExpand(review.id) }

        val avatarSize = dp(42)
        val avatar = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = TvStyle.poster(context, 21)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
        }
        card.addView(avatar, LayoutParams(avatarSize, avatarSize).apply { rightMargin = dp(12) })
        if (review.avatar.isNotBlank()) loadAvatar(avatar, review.avatar)

        val body = LinearLayout(context).apply { orientation = VERTICAL }
        val topLine = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        topLine.addView(label(review.userName, 14f).apply {
            typeface = TvStyle.typeface(true)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        val scoreLabel = SeriesReviewFormat.scoreLabel(review.score)
        if (scoreLabel.isNotEmpty()) {
            topLine.addView(label("${scoreLabel}分", 10.5f, scoreColor).apply {
                typeface = TvStyle.typeface(true)
                setPadding(dp(6), dp(2), dp(6), dp(2))
                background = TvStyle.shape(context, Color.argb(38, 255, 171, 64), Color.TRANSPARENT, 8)
            }, LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        }
        topLine.addView(View(context), LayoutParams(0, 1, 1f))
        val stats = buildList {
            if (review.diggCount > 0L) add("${SeriesReviewFormat.formatCount(review.diggCount)} 赞")
            if (review.replyCount > 0L) add("${SeriesReviewFormat.formatCount(review.replyCount)} 回复")
        }.joinToString(" · ")
        if (stats.isNotEmpty()) {
            topLine.addView(label(stats, 11f, muted), LayoutParams(-2, -2))
        }
        body.addView(topLine, LayoutParams(-1, -2))

        val textView = label(review.text, 14f, if (expanded) TvStyle.text else bodyColor).apply {
            maxLines = if (expanded) 6 else 2
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(dp(2).toFloat(), 1.12f)
            setPadding(0, dp(6), 0, 0)
        }
        body.addView(textView, LayoutParams(-1, -2))

        val meta = buildList {
            if (review.scoreNote.isNotBlank()) add(review.scoreNote)
            val time = SeriesReviewFormat.relativeTime(review.createTimeSeconds)
            if (time.isNotBlank()) add(time)
            val isLong = review.text.length > 72 || review.text.count { it == '\n' } >= 2
            if (isLong) add(if (expanded) "收起" else "展开全文")
        }.joinToString(" · ")
        if (meta.isNotEmpty()) {
            body.addView(label(meta, 11f, muted).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }, LayoutParams(-1, -2).apply { topMargin = dp(5) })
        }
        card.addView(body, LayoutParams(0, -2, 1f))
        return card
    }

    private fun actionButton(title: String, key: String, action: () -> Unit): TextView =
        label(title, 13.5f).apply {
            id = View.generateViewId()
            tag = "review-action:$key"
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(8), dp(18), dp(8))
            minHeight = dp(TvStyle.CONTROL_REGULAR)
            background = TvStyle.control(context, false)
            setOnFocusChangeListener { _, focused ->
                background = TvStyle.control(context, focused)
                setTextColor(if (focused) Color.WHITE else TvStyle.text)
            }
            setOnClickListener { action() }
        }

    private fun statusLabel(value: String): TextView =
        label(value, 13f, muted).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            setBackgroundColor(Color.TRANSPARENT)
        }

    private fun footerLp() = LayoutParams(-1, -2)

    private fun label(value: String, size: Float, color: Int = TvStyle.text) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        includeFontPadding = false
        typeface = TvStyle.typeface(false)
        letterSpacing = .01f
    }

    private fun findTaggedKey(view: View): String? {
        if (!view.isFocusable) return null
        val direct = view.tag as? String
        if (direct?.startsWith("review:") == true || direct?.startsWith("review-action:") == true) return direct
        return null
    }

    private fun findViewByKey(key: String): View? {
        if (key.startsWith("review:")) return cardViews[key.removePrefix("review:")]
        if (key.startsWith("review-action:")) return footerButton?.takeIf { it.tag == key }
        return null
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
