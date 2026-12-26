/*
 * 键盘工具栏「快捷工具」弹出面板：翻译 / 朗读 / 识字 + 常用语（点一条上屏、× 删除、管理）。
 *
 * 用 PopupWindow 锚在工具栏按钮上方，不走系统悬浮窗权限，也不新建 InputView 窗口。
 * 面板背景跟随键盘主题背景（keyboard_background → keyboard_back_color → back_color），
 * 与输入法窗口同一回退链，避免皮肤和主题不一致。
 */
package com.osfans.trime.ime.bar.ui

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import com.osfans.trime.data.theme.ColorManager
import com.osfans.trime.ime.bar.QuickPhraseStore
import kotlin.math.roundToInt

object QuickToolsPanel {
    enum class Action {
        Translate,
        Tts,
        Ocr,
        /** 输入后自动翻译：调出翻译栏翻译最近上屏的那段（不依赖自动触发开关）。 */
        AutoTranslate,
        /** 常用语：点一条上屏。 */
        CommitPhrase,
        /** 常用语：删除一条。 */
        DeletePhrase,
        /** 常用语：打开设置页管理。 */
        ManagePhrases,
    }

    private var popup: PopupWindow? = null

    fun isShowing(): Boolean = popup?.isShowing == true

    fun dismiss() {
        runCatching { popup?.dismiss() }
        popup = null
    }

    fun show(
        anchor: View,
        onAction: (Action, String) -> Unit,
    ) {
        dismiss()
        val ctx = anchor.context
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()

        fun color(key: String, fallback: Int): Int =
            runCatching { ColorManager.getColor(key) }.getOrDefault(fallback)

        fun maybeColor(key: String): Int? = runCatching { ColorManager.getColor(key) }.getOrNull()

        // 面板背景跟随键盘主题背景：keyboard_background → keyboard_back_color → back_color，
        // 与 InputView 的 themedKeyboardBackground 同一回退链。
        val windowBg =
            color(
                "keyboard_background",
                color("keyboard_back_color", color("back_color", 0xFF202420.toInt())),
            )
        // 常用语条目跟随面板主题：许多主题未定义 key_back_color / key_text_color，
        // 直接取会落回深色 fallback（白天主题下变成黑底白字）。用候选文字色与面板底色
        // 派生条目底色，浅色主题自然变浅、夜间主题保持深灰。
        val keyText = maybeColor("candidate_text_color") ?: maybeColor("key_text_color")
            ?: readableOn(windowBg, 0xFF5A676E.toInt())
        val keyBg = blend(windowBg, keyText, 0.06f)
        val accent = color("hilited_key_back_color", 0xFF6FAE8F.toInt())
        val onAccent = readableOn(accent, keyText)
        // 所有文字按「所在底色」挑可读前景：白天（浅底）自动转深色，夜间保持浅色，
        // 避免主题强调色/文字色在浅色面板背景上看不清。
        val onPanel = readableOn(windowBg, keyText)
        val onKey = readableOn(keyBg, keyText)
        val onTitle = readableOn(windowBg, accent)

        fun rounded(bg: Int, radiusDp: Int) =
            GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(radiusDp).toFloat()
            }

        fun actionButton(
            text: String,
            action: Action,
            value: String = "",
            textSizeSp: Float = 12f,
            marginStartDp: Int = 4,
        ): Button =
            Button(ctx).apply {
                this.text = text
                textSize = textSizeSp
                isAllCaps = false
                setTextColor(onAccent)
                background = rounded(accent, 6)
                // 去掉 Button 默认 minHeight/minWidth，否则 padding 再小也压不下去。
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
                maxLines = 1
                setPadding(dp(6), dp(4), dp(6), dp(4))
                // 按钮之间留隔离空间：首键不额外缩，其余键在行内加左边距。
                layoutParams =
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(marginStartDp)
                    }
                setOnClickListener {
                    onAction(action, value)
                    dismiss()
                }
            }

        fun row(vararg views: View) =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                views.forEach(::addView)
            }

        val content =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(windowBg, 12)
                setPadding(dp(12), dp(10), dp(12), dp(12))
            }

        // 面板在「快捷工具」按钮下方弹出；上=常用语列表，下=动作键一行（翻译/朗读/识字/管理常用语）。
        val phraseTitle =
            TextView(ctx).apply {
                text = "常用语（点一条上屏，× 删除）"
                setTextColor(onTitle)
                textSize = 12f
                setPadding(dp(2), 0, 0, dp(4))
            }
        content.addView(phraseTitle)

        val phrases = QuickPhraseStore.list(ctx)
        if (phrases.isEmpty()) {
            content.addView(
                TextView(ctx).apply {
                    text = "暂无常用语，可在设置里添加"
                    setTextColor(onPanel)
                    textSize = 12f
                    setPadding(dp(4), dp(4), dp(4), dp(4))
                },
            )
        } else {
            phrases.take(12).forEach { phrase ->
                val label =
                    TextView(ctx).apply {
                        text = phrase
                        setTextColor(onKey)
                        textSize = 13f
                        setPadding(dp(8), dp(6), dp(4), dp(6))
                        background = rounded(keyBg, 6)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        setOnClickListener {
                            onAction(Action.CommitPhrase, phrase)
                            dismiss()
                        }
                    }
                val del =
                    TextView(ctx).apply {
                        text = "×"
                        setTextColor(onKey)
                        textSize = 15f
                        gravity = Gravity.CENTER
                        setPadding(dp(10), dp(6), dp(10), dp(6))
                        background = rounded(keyBg, 6)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        )
                        setOnClickListener { onAction(Action.DeletePhrase, phrase) }
                    }
                content.addView(row(label, del).apply { setPadding(0, 0, 0, dp(3)) })
            }
        }

        // 动作键一行：翻译 / 朗读 / 识字 / 管理常用语（管理也在这行，始终可见）。
        content.addView(
            row(
                actionButton("翻译", Action.Translate, marginStartDp = 0),
                actionButton("朗读", Action.Tts),
                actionButton("识字", Action.Ocr),
                actionButton("管理常用语", Action.ManagePhrases, textSizeSp = 11f),
            ).apply { setPadding(0, dp(6), 0, 0) },
        )
        // 第二行：「输入翻译」= 仿搜狗「输入后自动翻译」栏的手动入口，不依赖自动触发开关。
        content.addView(
            row(
                actionButton("输入翻译", Action.AutoTranslate, textSizeSp = 12f, marginStartDp = 0),
            ).apply { setPadding(0, dp(4), 0, 0) },
        )

        val panelWidth = dp(280)
        val maxHeight = (ctx.resources.displayMetrics.heightPixels * 0.55).roundToInt()
        val scroll =
            ScrollView(ctx).apply {
                addView(content)
                setBackgroundResource(0)
            }

        val window =
            PopupWindow(scroll, panelWidth, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
                elevation = dp(12).toFloat()
                isOutsideTouchable = true
            }
        popup = window

        // 先测量真实高度，再放到工具栏按钮「上方」；上方放不下时退回屏幕顶部。
        val widthSpec = View.MeasureSpec.makeMeasureSpec(panelWidth, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST)
        scroll.measure(widthSpec, heightSpec)
        val panelHeight = scroll.measuredHeight.coerceAtMost(maxHeight)
        window.height = panelHeight

        val loc = IntArray(2)
        anchor.getLocationInWindow(loc)
        val x =
            (loc[0] + dp(20)).coerceAtMost(
                (ctx.resources.displayMetrics.widthPixels - panelWidth).coerceAtLeast(0),
            )
        // 面板在「快捷工具」按钮上方弹出；上方放不下时退回屏幕顶部。
        val y = (loc[1] - panelHeight - dp(4)).coerceAtLeast(0)
        runCatching { window.showAtLocation(anchor.rootView, Gravity.TOP or Gravity.START, x, y) }
            .onFailure { popup = null }
    }

    private fun blend(
        bg: Int,
        fg: Int,
        ratio: Float,
    ): Int {
        fun ch(shift: Int): Int {
            val b = (bg shr shift) and 0xff
            val f = (fg shr shift) and 0xff
            return (b + (f - b) * ratio).toInt().coerceIn(0, 255)
        }
        return (0xff shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun readableOn(
        bg: Int,
        candidate: Int,
    ): Int {
        fun lum(c: Int): Double {
            val r = Color.red(c) / 255.0
            val g = Color.green(c) / 255.0
            val b = Color.blue(c) / 255.0
            return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }
        val bgLum = lum(bg)
        val candLum = lum(candidate)
        // 候选色与底色对比 ≥0.45 就保留主题色；否则在黑/白里挑对比更高的。
        // 阈值太松（如 0.35）会让浅绿底配白字这种低对比组合放行，白天主题看不清。
        return if (kotlin.math.abs(candLum - bgLum) >= 0.45) {
            candidate
        } else {
            if (bgLum > 0.5) Color.BLACK else Color.WHITE
        }
    }
}
