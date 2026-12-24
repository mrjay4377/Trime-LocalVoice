/*
 * 语音离线翻译的「原文 / 译文」复核卡片。
 *
 * 挂载在 InputView 的卡片宿主上（与 OCR 确认卡同一个位置与触摸区域机制），
 * 不开新窗口、不需要悬浮窗权限。两跳中转（如 日→英→中）的译文先给人看一眼，
 * 确认「上屏译文」或改选「上屏原文」后才提交，避免误译直接落进输入框。
 */
package com.osfans.trime.ime.voice

import android.content.ClipData
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.osfans.trime.data.theme.ColorManager
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.util.toast
import kotlin.math.roundToInt

object TranslationReviewCard {
    var isActive: Boolean = false
        private set

    private var host: ViewGroup? = null
    private var service: TrimeInputMethodService? = null
    private var card: View? = null
    private var originalView: TextView? = null
    private var translatedView: TextView? = null
    private var titleView: TextView? = null
    private var onCommit: ((String?) -> Unit)? = null
    private var currentOriginal = ""
    private var currentTranslated = ""

    fun bind(
        host: ViewGroup,
        service: TrimeInputMethodService,
    ) {
        this.service = service
        if (this.host !== host) {
            card?.let { (it.parent as? ViewGroup)?.removeView(it) }
            card = null
            this.host = host
        }
        if (card == null) build(host)
    }

    fun activate(
        original: String,
        translated: String,
        directionLabel: String,
        commit: (String?) -> Unit,
    ) {
        currentOriginal = original
        currentTranslated = translated
        onCommit = commit
        isActive = true
        titleView?.text = "离线译文复核 · $directionLabel"
        originalView?.text = original
        translatedView?.text = translated
        host?.visibility = View.VISIBLE
    }

    fun deactivate() {
        isActive = false
        onCommit = null
        host?.visibility = View.GONE
    }

    /** 切主题 / InputView 重建时清理旧宿主引用。 */
    fun detach() {
        deactivate()
        card?.let { (it.parent as? ViewGroup)?.removeView(it) }
        card = null
        host = null
        service = null
    }

    private fun build(parent: ViewGroup) {
        val ctx = parent.context
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()

        fun color(key: String, fallback: Int): Int =
            runCatching { ColorManager.getColor(key) }.getOrDefault(fallback)

        val back = color("back_color", 0xFF202420.toInt())
        val keyBg = color("key_back_color", 0xFF2B302B.toInt())
        val keyText = color("key_text_color", 0xFFF2F0E8.toInt())
        val accent = color("hilited_key_back_color", 0xFF6FAE8F.toInt())
        val onAccent = readableOn(accent, keyText)

        fun rounded(bg: Int, radiusDp: Int) =
            GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(radiusDp).toFloat()
            }

        val title =
            TextView(ctx).apply {
                setTextColor(accent)
                textSize = 13f
                setPadding(dp(6), dp(2), dp(6), dp(4))
            }
        titleView = title

        fun textBlock(label: String, into: (TextView) -> Unit): LinearLayout {
            val labelView =
                TextView(ctx).apply {
                    text = label
                    setTextColor(accent)
                    textSize = 12f
                    setPadding(dp(4), 0, 0, 0)
                }
            val body =
                TextView(ctx).apply {
                    setTextColor(keyText)
                    textSize = 15f
                    setPadding(dp(8), dp(6), dp(8), dp(6))
                    background = rounded(keyBg, 8)
                }
            into(body)
            return LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(labelView)
                addView(body, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(2) })
            }
        }

        val texts =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(textBlock("识别原文") { originalView = it })
                addView(
                    textBlock("离线译文") { translatedView = it },
                    LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) },
                )
            }

        val scroll =
            ScrollView(ctx).apply {
                addView(texts)
                setPadding(dp(2), dp(2), dp(2), dp(2))
            }

        fun button(text: String, primary: Boolean, onClick: () -> Unit) =
            Button(ctx).apply {
                this.text = text
                textSize = 12f
                isAllCaps = false
                setTextColor(if (primary) onAccent else keyText)
                background = rounded(if (primary) accent else keyBg, 8)
                setPadding(dp(6), dp(4), dp(6), dp(4))
                layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
                setOnClickListener { onClick() }
            }

        val row1 =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(button("上屏译文", true) { choose(currentTranslated) })
                addView(button("上屏原文", false) { choose(currentOriginal) })
                addView(button("朗读", false) { speak(currentTranslated) })
            }
        val row2 =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(button("复制", false) { copy(currentTranslated) })
                addView(button("取消", false) { choose(null) })
            }

        val root =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                background = rounded(back, 12)
                clipToOutline = true
                setPadding(dp(8), dp(6), dp(8), dp(8))
                layoutParams = ViewGroup.LayoutParams(MATCH, dp(210))
                addView(title)
                addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
                addView(row1, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
                addView(row2, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })
            }
        parent.addView(root)
        card = root
    }

    private fun choose(value: String?) {
        val cb = onCommit
        deactivate()
        cb?.invoke(value)
    }

    private fun speak(value: String) {
        val svc = service ?: return
        if (value.isNotBlank() && !TtsController.speak(svc, value)) svc.toast("离线朗读不可用")
    }

    private fun copy(value: String) {
        val svc = service ?: return
        if (value.isBlank()) {
            svc.toast("没有可复制的内容")
            return
        }
        runCatching {
            val cm = svc.getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("translation review", value))
            svc.toast("已复制译文")
        }.onFailure { svc.toast("复制失败") }
    }

    private fun readableOn(
        bg: Int,
        candidate: Int,
    ): Int {
        fun luminance(c: Int): Double {
            val r = Color.red(c) / 255.0
            val g = Color.green(c) / 255.0
            val b = Color.blue(c) / 255.0
            return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }
        return if (kotlin.math.abs(luminance(bg) - luminance(candidate)) < 0.35) {
            if (luminance(bg) > 0.5) Color.BLACK else Color.WHITE
        } else {
            candidate
        }
    }

    private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
}
