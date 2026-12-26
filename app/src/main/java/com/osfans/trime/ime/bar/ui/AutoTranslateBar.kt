/*
 * 「输入后自动翻译」栏（仿搜狗输入法手机版）：
 * 打开翻译后，键盘在栏内 [原文]（1 处）输入 / 随时修改，译文实时直接上屏到目标输入框（2 处）。
 * 栏内布局与搜狗一致：[中-英 ▾] [可编辑原文] [✕] [确定]。
 *
 * 关于输入：IME 窗口内的子 View 不会被 IMM 当成新的输入目标，所以 EditText 自己收不到
 * 本键盘的输入连接。这里由 TrimeInputMethodService 把 composing / commitText / 退格
 * 转发进这个 EditText（按光标与选区插入或删除），因此用户点栏内任意位置都能随时改原文，
 * TextWatcher 随文本变化实时离线翻译并替换目标输入框里的上一次译文区间。
 */
package com.osfans.trime.ime.bar.ui

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.ExtractedTextRequest
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.data.theme.ColorManager
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.voice.LocalVoiceSettings
import com.osfans.trime.ime.voice.OfflineTranslator
import com.osfans.trime.ime.voice.TtsController
import com.osfans.trime.util.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

object AutoTranslateBar {
    /** 翻译模式是否激活（翻译栏可见且接管输入）。 */
    var isActive: Boolean = false
        private set

    private var host: ViewGroup? = null
    private var service: TrimeInputMethodService? = null
    private var card: View? = null
    private var directionView: TextView? = null
    private var sourceEdit: EditText? = null
    private var confirmView: TextView? = null
    private var dismissView: TextView? = null
    private var directionPopup: PopupWindow? = null

    private var currentDirection: String = "auto"
    private var lastBack: Int = 0xFFE4E7E9.toInt()
    private var suppressWatcher = false

    /** composing 在 EditText 里的起点与长度（拼音编码显示在翻译栏，不污染目标输入框）。 */
    private var composingStart = -1
    private var composingLength = 0

    /** 上一次写入目标输入框的译文区间与内容；-1 表示尚未写入。 */
    private var translatedStart = -1
    private var translatedEnd = -1
    private var lastWrittenTranslated = ""

    /** 异步翻译代次，避免连续输入时旧结果覆盖新结果。 */
    private var generation = 0
    private var busy = false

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

    /** 激活翻译模式；[initialSource] 为空则显示空栏等待输入。 */
    fun activate(initialSource: String = "") {
        val svc = service
        if (svc == null) {
            // 宿主未绑定（如刚退出键盘 detach 过）：绝不留下「已激活但无视图」的假状态，
            // 否则 commitText 会把上屏文字送进空气里吞掉。
            isActive = false
            host?.visibility = View.GONE
            return
        }
        directionPopup?.dismiss()
        generation++
        composingStart = -1
        composingLength = 0
        translatedStart = -1
        translatedEnd = -1
        lastWrittenTranslated = ""
        currentDirection = LocalVoiceSettings.textTranslateDirection(svc)
        directionView?.text = shortLabel(currentDirection)
        suppressWatcher = true
        sourceEdit?.setText(initialSource)
        sourceEdit?.setSelection(initialSource.length)
        suppressWatcher = false
        setBusy(false)
        isActive = true
        host?.visibility = View.VISIBLE
        if (initialSource.isNotBlank()) translateAndApply()
    }

    /** 输入法组合编码（拼音 / 五笔）显示在翻译栏 1 处，不写到目标输入框 2 处。 */
    fun onComposingText(newText: String) {
        val edit = sourceEdit ?: return
        val editable = edit.text
        if (newText.isEmpty()) {
            clearComposing()
            return
        }
        if (composingStart < 0) {
            composingStart = edit.selectionStart.coerceIn(0, editable.length)
            composingLength = 0
        }
        val end = (composingStart + composingLength).coerceIn(composingStart, editable.length)
        suppressWatcher = true
        editable.replace(composingStart, end, newText)
        composingLength = newText.length
        edit.setSelection(composingStart + composingLength)
        suppressWatcher = false
        setBusy(false)
    }

    fun clearComposing() {
        composingStart = -1
        composingLength = 0
    }

    /** 键盘上屏了一段文字：先收掉组合编码，再按当前光标 / 选区插入栏内原文。 */
    fun onSourceCommitted(text: String) {
        if (!isActive || text.isEmpty()) return
        val edit = sourceEdit ?: return
        val editable = edit.text
        suppressWatcher = true
        val insertAt: Int
        if (composingStart >= 0) {
            val end = (composingStart + composingLength).coerceIn(composingStart, editable.length)
            editable.replace(composingStart, end, text)
            insertAt = composingStart + text.length
            composingStart = -1
            composingLength = 0
        } else {
            val start = edit.selectionStart.coerceIn(0, editable.length)
            val end = edit.selectionEnd.coerceIn(start, editable.length)
            editable.replace(start, end, text)
            insertAt = start + text.length
        }
        edit.setSelection(insertAt)
        suppressWatcher = false
        translateAndApply()
    }

    /** 退格：按栏内光标 / 选区删除原文并刷新译文；原文已空则返回 false 交还正常处理。 */
    fun backspace(): Boolean {
        val edit = sourceEdit ?: return false
        if (!isActive) return false
        val editable = edit.text
        if (editable.isEmpty()) return false
        suppressWatcher = true
        val start = edit.selectionStart.coerceIn(0, editable.length)
        val end = edit.selectionEnd.coerceIn(start, editable.length)
        if (end > start) {
            editable.delete(start, end)
            edit.setSelection(start)
        } else if (start > 0) {
            val last = editable.subSequence(start - 1, start).toString()
            val len = last.codePointCount(0, last.length).coerceAtLeast(1)
            editable.delete(start - len, start)
            edit.setSelection(start - len)
        } else {
            suppressWatcher = false
            return false
        }
        suppressWatcher = false
        translateAndApply()
        return true
    }

    /** 确定：结束翻译模式，保留已上屏译文。 */
    fun confirm() {
        val svc = service ?: return
        finish(clearTranslation = false)
        LocalVoiceSettings.setAutoTranslateEnabled(svc, false)
        svc.toast("已结束翻译", Toast.LENGTH_SHORT)
    }

    /** ✕：清掉本次上屏的译文与栏内原文，结束翻译模式。 */
    fun dismiss() {
        val svc = service ?: return
        finish(clearTranslation = true)
        LocalVoiceSettings.setAutoTranslateEnabled(svc, false)
        svc.toast("已取消翻译", Toast.LENGTH_SHORT)
    }

    fun hide() {
        finish(clearTranslation = false)
    }

    /** 切主题 / InputView 重建时清理旧宿主引用。 */
    fun detach() {
        hide()
        directionPopup?.dismiss()
        directionPopup = null
        card?.let { (it.parent as? ViewGroup)?.removeView(it) }
        card = null
        host = null
        service = null
    }

    private fun finish(clearTranslation: Boolean) {
        generation++
        directionPopup?.dismiss()
        directionPopup = null
        val svc = service
        if (clearTranslation && svc != null) {
            runCatching {
                val ic = svc.currentInputConnection ?: return@runCatching
                if (translatedStart >= 0 && translatedEnd > translatedStart) {
                    ic.beginBatchEdit()
                    try {
                        ic.setSelection(translatedStart, translatedEnd)
                        ic.commitText("", 1)
                    } finally {
                        ic.endBatchEdit()
                    }
                }
            }
        }
        composingStart = -1
        composingLength = 0
        translatedStart = -1
        translatedEnd = -1
        lastWrittenTranslated = ""
        suppressWatcher = true
        sourceEdit?.setText("")
        suppressWatcher = false
        setBusy(false)
        isActive = false
        host?.visibility = View.GONE
    }

    private fun setBusy(value: Boolean) {
        busy = value
        confirmView?.alpha = if (value) 0.4f else 1f
        directionView?.alpha = if (value) 0.4f else 1f
        dismissView?.alpha = if (value) 0.4f else 1f
        sourceEdit?.alpha = if (value) 0.6f else 1f
    }

    private fun build(parent: ViewGroup) {
        val ctx = parent.context
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()

        // 与候选栏 / 工具栏取同一套主题色，保证浅色与夜间主题都跟随。
        val scope = ColorManager.currentScope()
        fun c(key: String): Int? = scope?.let { runCatching { it.color(key) }.getOrNull() }

        val back = c("text_back_color") ?: c("keyboard_back_color") ?: c("back_color") ?: 0xFFE4E7E9.toInt()
        lastBack = back
        val keyText = c("candidate_text_color") ?: readableOn(back, 0xFF5A676E.toInt())
        val keyBg = c("key_back_color") ?: blend(back, keyText, 0.06f)
        val accent = c("hilited_key_back_color") ?: blend(back, keyText, 0.16f)
        val onAccent = readableOn(accent, keyText)

        fun rounded(bg: Int, radiusDp: Int) =
            GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(radiusDp).toFloat()
            }

        // 方向选择：显示当前方向短标签，点开内联下拉（绝不在 IME Service 上下文弹系统 Dialog，
        // 否则会 BadTokenException: token null is not valid）。
        val direction =
            TextView(ctx).apply {
                textSize = 13f
                gravity = Gravity.CENTER
                maxLines = 1
                setTextColor(keyText)
                setPadding(dp(6), 0, dp(6), 0)
                background = rounded(keyBg, 8)
                layoutParams = LinearLayout.LayoutParams(dp(64), ViewGroup.LayoutParams.MATCH_PARENT)
                setOnClickListener { pickDirection(this) }
            }
        directionView = direction

        // 原文区（1 处）：真 EditText，用户可点进去定位光标、退格随时改原文。
        val edit =
            EditText(ctx).apply {
                textSize = 15f
                setTextColor(keyText)
                setHintTextColor(blend(back, keyText, 0.35f))
                hint = "输入要翻译的文字"
                isFocusable = true
                isFocusableInTouchMode = true
                isSingleLine = true
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = rounded(keyBg, 8)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    marginStart = dp(4)
                }
                addTextChangedListener(
                    object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                        override fun afterTextChanged(s: Editable?) {
                            if (!suppressWatcher && isActive) translateAndApply()
                        }
                    },
                )
            }
        sourceEdit = edit

        val dismiss =
            TextView(ctx).apply {
                text = "✕"
                textSize = 16f
                gravity = Gravity.CENTER
                setTextColor(keyText)
                setPadding(dp(6), 0, dp(6), 0)
                background = rounded(keyBg, 8)
                layoutParams = LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    marginStart = dp(4)
                }
                setOnClickListener { dismiss() }
            }
        dismissView = dismiss

        val confirm =
            TextView(ctx).apply {
                text = "确定"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(onAccent)
                setPadding(dp(6), 0, dp(6), 0)
                background = rounded(accent, 8)
                layoutParams = LinearLayout.LayoutParams(dp(60), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    marginStart = dp(4)
                }
                setOnClickListener { confirm() }
            }
        confirmView = confirm

        val root =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = rounded(back, 12)
                clipToOutline = true
                setPadding(dp(6), dp(6), dp(6), dp(6))
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52))
                addView(direction)
                addView(edit)
                addView(dismiss)
                addView(confirm)
            }
        parent.addView(root)
        card = root
    }

    /** 方向列表用 IME 窗口内的内联 PopupWindow，挂在方向按钮上，向上展开不遮键盘。 */
    private fun pickDirection(anchor: View) {
        val svc = service ?: return
        if (busy) return
        directionPopup?.dismiss()
        val ctx = anchor.context
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).roundToInt()
        val scope = ColorManager.currentScope()
        fun c(key: String): Int? = scope?.let { runCatching { it.color(key) }.getOrNull() }
        val back = c("text_back_color") ?: c("keyboard_back_color") ?: lastBack
        val keyText = c("candidate_text_color") ?: readableOn(back, 0xFF5A676E.toInt())
        val accent = c("hilited_key_back_color") ?: blend(back, keyText, 0.16f)

        val list = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(back)
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(4), dp(4), dp(4), dp(4))
            elevation = dp(8).toFloat()
        }
        val values = OfflineTranslator.DIRECTION_VALUES
        OfflineTranslator.DIRECTION_LABELS.forEachIndexed { idx, label ->
            val selected = values.getOrNull(idx) == currentDirection
            list.addView(
                TextView(ctx).apply {
                    text = label
                    textSize = 13f
                    setTextColor(if (selected) readableOn(accent, keyText) else keyText)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    if (selected) {
                        background = GradientDrawable().apply {
                            setColor(accent)
                            cornerRadius = dp(6).toFloat()
                        }
                    }
                    setOnClickListener {
                        directionPopup?.dismiss()
                        directionPopup = null
                        currentDirection = values[idx]
                        LocalVoiceSettings.setTextTranslateDirection(svc, currentDirection)
                        directionView?.text = shortLabel(currentDirection)
                        if (sourceEdit?.text?.isNotBlank() == true) translateAndApply()
                    }
                },
            )
        }
        val popup =
            PopupWindow(list, dp(160), ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
                isOutsideTouchable = true
                setBackgroundDrawable(null)
            }
        list.measure(
            View.MeasureSpec.makeMeasureSpec(dp(160), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        // 向上展开在翻译栏上方，不遮挡原文区与键盘。
        popup.showAsDropDown(anchor, 0, -anchor.height - list.measuredHeight - dp(8))
        directionPopup = popup
    }

    /** 离线翻译当前原文 → 替换目标输入框里上一次译文区间，直接上屏。 */
    private fun translateAndApply() {
        val svc = service ?: return
        val text = sourceEdit?.text?.toString()?.trim().orEmpty()
        val gen = ++generation
        if (text.isEmpty()) {
            replaceTranslatedInEditor(svc, "")
            setBusy(false)
            return
        }
        if (!OfflineTranslator.isAvailable()) {
            svc.toast("当前设备不支持离线翻译（需 Android 9+ / arm64）", Toast.LENGTH_SHORT)
            return
        }
        val chain = OfflineTranslator.chain(currentDirection, OfflineTranslator.isChinese(text))
        if (chain.pairs.isEmpty()) {
            svc.toast("当前方向不可用", Toast.LENGTH_SHORT)
            return
        }
        setBusy(true)
        svc.lifecycleScope.launch {
            val missing =
                withContext(Dispatchers.IO) {
                    chain.pairs.filterNot { OfflineTranslator.ready(svc, it) }
                        .map(OfflineTranslator::pairLabel)
                }
            if (gen != generation || !isActive) return@launch
            if (missing.isNotEmpty()) {
                setBusy(false)
                replaceTranslatedInEditor(svc, text)
                showDiagnostic(
                    "离线语言包未就绪",
                    "方向：${chain.label}${if (chain.pairs.size > 1) " · 需装齐 ${chain.pairs.size} 套包" else ""}\n" +
                        "缺少：${missing.joinToString("、")}\n\n" +
                        "已暂留原文。请到 设置 → 离线翻译 →「下载并安装语言包」或「从本地导入模型（ZIP）」。",
                )
                return@launch
            }
            val translated =
                withContext(Dispatchers.IO) {
                    runCatching { OfflineTranslator.translate(svc, text, currentDirection) }.getOrNull()
                }
            if (gen != generation || !isActive) return@launch
            setBusy(false)
            if (translated.isNullOrBlank()) {
                replaceTranslatedInEditor(svc, text)
                showDiagnostic(
                    "翻译返回空结果",
                    "已输入「${text.take(40)}${if (text.length > 40) "…" else ""}」，" +
                        "方向 ${chain.label}，语言包已就绪，但引擎返回空。已暂留原文。",
                )
                return@launch
            }
            replaceTranslatedInEditor(svc, translated)
            if (LocalVoiceSettings.isTtsOnTranslate(svc)) TtsController.speak(svc, translated)
        }
    }

    /**
     * 把 [text] 写进目标输入框：替换上一次译文区间（首次则写入当前光标处），并更新区间。
     * 整个「删旧 + 写新」在一次 batchEdit 内完成，避免闪烁。
     */
    private fun replaceTranslatedInEditor(svc: TrimeInputMethodService, text: String) {
        runCatching {
            val ic = svc.currentInputConnection ?: return@runCatching
            val et = runCatching { ic.getExtractedText(ExtractedTextRequest(), 0) }.getOrNull()
            val full = et?.text
            if (translatedStart >= 0 && translatedEnd >= translatedStart && full != null) {
                val current =
                    if (translatedEnd <= full.length) {
                        full.subSequence(translatedStart, translatedEnd).toString()
                    } else {
                        ""
                    }
                if (current != lastWrittenTranslated) {
                    translatedStart = -1
                    translatedEnd = -1
                    lastWrittenTranslated = ""
                    svc.toast("译文已被手动修改，已停止自动更新", Toast.LENGTH_SHORT)
                    return@runCatching
                }
            }
            ic.beginBatchEdit()
            try {
                val start: Int
                if (translatedStart >= 0 && translatedEnd >= translatedStart && full != null &&
                    translatedEnd <= full.length
                ) {
                    start = translatedStart
                    ic.setSelection(translatedStart, translatedEnd)
                    ic.commitText(text, 1)
                } else {
                    start = et?.selectionStart ?: 0
                    if (text.isNotEmpty()) ic.commitText(text, 1)
                }
                translatedStart = start
                translatedEnd = start + text.length
                lastWrittenTranslated = text
            } finally {
                ic.endBatchEdit()
            }
        }
    }

    private fun showDiagnostic(title: String, message: String) {
        val svc = service ?: return
        svc.lifecycleScope.launch {
            runCatching {
                svc.showDialog(
                    AlertDialog.Builder(svc)
                        .setTitle(title)
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok, null)
                        .create(),
                )
            }
        }
    }

    private fun shortLabel(direction: String): String {
        if (direction == "auto") return "中-英"
        val parts = direction.split("_", limit = 2)
        val src = parts.getOrNull(0).orEmpty()
        val tgt = parts.getOrNull(1).orEmpty()
        return "${codeShort(src)}-${codeShort(tgt)}"
    }

    private fun codeShort(code: String): String =
        when (code) {
            "zh" -> "中"
            "en" -> "英"
            "ja" -> "日"
            "ko" -> "韩"
            "fr" -> "法"
            "de" -> "德"
            "es" -> "西"
            "ru" -> "俄"
            "it" -> "意"
            "pt" -> "葡"
            "ar" -> "阿"
            "th" -> "泰"
            "vi" -> "越"
            "nl" -> "荷"
            "tr" -> "土"
            "pl" -> "波"
            else -> code
        }

    private fun blend(bg: Int, fg: Int, ratio: Float): Int {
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
        return if (kotlin.math.abs(candLum - bgLum) >= 0.45) {
            candidate
        } else {
            if (bgLum > 0.5) Color.BLACK else Color.WHITE
        }
    }
}
