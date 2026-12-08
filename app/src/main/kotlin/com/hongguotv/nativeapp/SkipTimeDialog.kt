// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.TextView
import com.hongguotv.core.SkipSegments

/**
 * Intro/outro duration picker: preset chips plus a second-level stepper.
 * Returns the chosen value in milliseconds; zero means "off".
 */
object SkipTimeDialog {
    private fun dp(activity: Activity, value: Number) =
        (value.toFloat() * activity.resources.displayMetrics.density).toInt()

    fun show(
        activity: Activity,
        intro: Boolean,
        initialMs: Long,
        currentMs: Long,
        onSave: (Long) -> Unit,
    ): Dialog {
        var value = SkipSegments.normalize(initialMs)
        val title = if (intro) "跳过片头" else "跳过片尾"
        val desc = if (intro) {
            "从每集第 0 秒开始计算，播到这里直接进正片。"
        } else {
            "距离本集结束还剩这么多时，直接进入下一集。"
        }
        val accent = TvStyle.accent
        val accentSoft = TvStyle.accentBright
        val muted = TvStyle.muted

        lateinit var dialog: Dialog
        lateinit var display: TextView
        lateinit var presets: LinearLayout
        lateinit var minus: TextView
        lateinit var plus: TextView
        lateinit var useCurrent: TextView
        lateinit var cancel: TextView
        lateinit var save: TextView

        fun paintChip(view: TextView, active: Boolean) {
            view.background = TvStyle.shape(
                activity,
                if (active) TvStyle.accentDim else TvStyle.raised,
                if (active) accent else TvStyle.outline,
                10,
                if (active) 2f else 1f,
            )
            view.setTextColor(if (active) accentSoft else TvStyle.text)
            view.typeface = TvStyle.typeface(active)
        }

        fun paintButton(view: TextView, focused: Boolean, primary: Boolean = false) {
            view.background = TvStyle.shape(
                activity,
                when {
                    focused && primary -> Color.rgb(52, 155, 255)
                    focused -> Color.WHITE
                    primary -> accent
                    else -> TvStyle.raised
                },
                when {
                    focused -> Color.WHITE
                    primary -> accent
                    else -> TvStyle.outline
                },
                10,
                if (focused) 2f else 1f,
            )
            view.setTextColor(
                when {
                    focused && !primary -> Color.BLACK
                    else -> TvStyle.text
                },
            )
        }

        fun render() {
            val seconds = value / 1000
            display.text = "%02d 分 %02d 秒".format(seconds / 60, seconds % 60)
            for (index in 0 until presets.childCount) {
                val chip = presets.getChildAt(index) as TextView
                paintChip(chip, (chip.tag as Long) == value)
            }
        }

        fun bump(deltaMs: Long) {
            value = SkipSegments.normalize(value + deltaMs)
            render()
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(activity, 26), dp(activity, 22), dp(activity, 26), dp(activity, 18))
            background = TvStyle.panel(activity, 18)
        }
        card.addView(TextView(activity).apply {
            text = title
            textSize = 22f
            setTextColor(TvStyle.text)
            typeface = TvStyle.titleTypeface()
            includeFontPadding = false
        })
        card.addView(TextView(activity).apply {
            text = desc
            textSize = 12.5f
            setTextColor(muted)
            includeFontPadding = false
            setPadding(0, dp(activity, 7), 0, 0)
        })
        card.addView(View(activity).apply { setBackgroundColor(Color.argb(30, 255, 255, 255)) },
            LinearLayout.LayoutParams(-1, dp(activity, 1)).apply {
                topMargin = dp(activity, 15)
                bottomMargin = dp(activity, 14)
            })

        presets = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        SkipSegments.presets.forEachIndexed { index, preset ->
            val chip = TextView(activity).apply {
                id = View.generateViewId()
                tag = preset
                text = if (preset <= 0L) "关闭" else "${preset / 1000} 秒"
                textSize = 13.5f
                gravity = Gravity.CENTER
                includeFontPadding = false
                isFocusable = true
                isFocusableInTouchMode = true
                minHeight = dp(activity, 38)
                setPadding(dp(activity, 6), 0, dp(activity, 6), 0)
            }
            paintChip(chip, preset == value)
            chip.setOnFocusChangeListener { view, focused ->
                val text = view as TextView
                if (focused) {
                    text.background = TvStyle.shape(activity, Color.WHITE, Color.WHITE, 10, 2f)
                    text.setTextColor(Color.BLACK)
                } else {
                    paintChip(text, (text.tag as Long) == value)
                }
            }
            chip.setOnClickListener {
                value = preset
                render()
            }
            presets.addView(chip, LinearLayout.LayoutParams(0, dp(activity, 38), 1f).apply {
                if (index > 0) leftMargin = dp(activity, 7)
            })
        }
        card.addView(presets, LinearLayout.LayoutParams(-1, -2))

        val stepper = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 14), 0, 0)
        }
        fun stepButton(label: String): TextView = TextView(activity).apply {
            id = View.generateViewId()
            text = label
            textSize = 22f
            gravity = Gravity.CENTER
            includeFontPadding = false
            isFocusable = true
            isFocusableInTouchMode = true
            paintButton(this, false)
        }
        minus = stepButton("−").apply {
            setOnFocusChangeListener { view, focused -> paintButton(view as TextView, focused) }
            setOnClickListener { bump(-SkipSegments.STEP_MS) }
            setOnKeyListener { _, code, event ->
                if (code == KeyEvent.KEYCODE_DPAD_CENTER && event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) {
                    bump(-5 * SkipSegments.STEP_MS)
                    true
                } else false
            }
        }
        display = TextView(activity).apply {
            id = View.generateViewId()
            textSize = 27f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(TvStyle.text)
            typeface = TvStyle.titleTypeface()
            background = TvStyle.shape(activity, TvStyle.surface, TvStyle.outline, 12)
        }
        plus = stepButton("+").apply {
            setOnFocusChangeListener { view, focused -> paintButton(view as TextView, focused) }
            setOnClickListener { bump(SkipSegments.STEP_MS) }
            setOnKeyListener { _, code, event ->
                if (code == KeyEvent.KEYCODE_DPAD_CENTER && event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0) {
                    bump(5 * SkipSegments.STEP_MS)
                    true
                } else false
            }
        }
        stepper.addView(minus, LinearLayout.LayoutParams(dp(activity, 66), dp(activity, 62)))
        stepper.addView(display, LinearLayout.LayoutParams(0, dp(activity, 62), 1f).apply {
            leftMargin = dp(activity, 10)
            rightMargin = dp(activity, 10)
        })
        stepper.addView(plus, LinearLayout.LayoutParams(dp(activity, 66), dp(activity, 62)))
        card.addView(stepper, LinearLayout.LayoutParams(-1, -2))

        card.addView(TextView(activity).apply {
            text = "按确认键 ±1 秒 · 长按连续调整"
            textSize = 11.5f
            setTextColor(muted)
            includeFontPadding = false
            setPadding(dp(activity, 2), dp(activity, 8), 0, 0)
        })

        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(activity, 14), 0, 0)
        }
        fun actionButton(label: String, primary: Boolean = false): TextView = TextView(activity).apply {
            id = View.generateViewId()
            text = label
            textSize = 13.5f
            gravity = Gravity.CENTER
            includeFontPadding = false
            isFocusable = true
            isFocusableInTouchMode = true
            typeface = TvStyle.typeface(true)
            minHeight = dp(activity, 38)
            setPadding(dp(activity, 14), dp(activity, 6), dp(activity, 14), dp(activity, 6))
            paintButton(this, false, primary)
            setOnFocusChangeListener { view, focused -> paintButton(view as TextView, focused, primary) }
        }
        useCurrent = actionButton("使用当前进度 · ${clock(currentMs)}").apply {
            setOnClickListener {
                value = SkipSegments.normalize(currentMs)
                render()
            }
        }
        cancel = actionButton("取消").apply { setOnClickListener { dialog.dismiss() } }
        save = actionButton("保存", primary = true).apply {
            setOnClickListener {
                dialog.dismiss()
                onSave(value)
            }
        }
        actions.addView(useCurrent, LinearLayout.LayoutParams(-2, -2))
        actions.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        actions.addView(cancel, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(activity, 8) })
        actions.addView(save, LinearLayout.LayoutParams(dp(activity, 92), -2))
        card.addView(actions, LinearLayout.LayoutParams(-1, -2))

        // Explicit TV focus graph: presets -> stepper -> actions.
        val presetViews = (0 until presets.childCount).map { presets.getChildAt(it) }
        presetViews.forEachIndexed { index, view ->
            view.nextFocusLeftId = presetViews[(index - 1 + presetViews.size) % presetViews.size].id
            view.nextFocusRightId = presetViews[(index + 1) % presetViews.size].id
            view.nextFocusUpId = view.id
            view.nextFocusDownId = minus.id
        }
        minus.nextFocusUpId = presetViews.first().id
        minus.nextFocusDownId = useCurrent.id
        minus.nextFocusLeftId = minus.id
        minus.nextFocusRightId = plus.id
        plus.nextFocusUpId = presetViews.last().id
        plus.nextFocusDownId = save.id
        plus.nextFocusLeftId = minus.id
        plus.nextFocusRightId = plus.id
        display.isFocusable = false
        useCurrent.nextFocusUpId = minus.id
        useCurrent.nextFocusDownId = useCurrent.id
        useCurrent.nextFocusLeftId = useCurrent.id
        useCurrent.nextFocusRightId = cancel.id
        cancel.nextFocusUpId = plus.id
        cancel.nextFocusDownId = cancel.id
        cancel.nextFocusLeftId = useCurrent.id
        cancel.nextFocusRightId = save.id
        save.nextFocusUpId = plus.id
        save.nextFocusDownId = save.id
        save.nextFocusLeftId = cancel.id
        save.nextFocusRightId = save.id

        dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(card)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            window?.setDimAmount(.55f)
        }
        render()
        dialog.setOnShowListener {
            val width = (activity.resources.displayMetrics.widthPixels * .56f)
                .toInt()
                .coerceAtMost(dp(activity, 760))
            dialog.window?.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            presetViews.firstOrNull { (it.tag as Long) == value }?.requestFocus()
                ?: presetViews.firstOrNull()?.requestFocus()
        }
        return dialog
    }

    private fun clock(ms: Long): String {
        val seconds = (ms.coerceAtLeast(0L) / 1000)
        return "%02d:%02d".format(seconds / 60, seconds % 60)
    }
}
