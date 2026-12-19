// SPDX-FileCopyrightText: 2026 Rime community
//
// SPDX-License-Identifier: GPL-3.0-or-later

package com.osfans.trime.actions.ocr

import android.os.Handler
import android.os.Looper
import com.osfans.trime.ime.core.TrimeInputMethodService
import timber.log.Timber

/**
 * 全屏拍照识字页 → 输入法 的结果回传桥接。
 *
 * 全屏 Activity 是独立窗口，点「上屏」时输入法窗口未必在前台，直接拿
 * `currentInputConnection` 不稳。这里先尝试立即提交；不行就把文字挂起，
 * 等输入法下次 `onStartInputView` 时消费（键盘随 Activity 关闭重新出现）。
 */
object OcrCaptureBridge {
    @Volatile
    private var serviceRef: TrimeInputMethodService? = null

    @Volatile
    private var pendingText: String? = null

    /**
     * 全屏页识别成功后要显示的「确认卡片」文字（v146 效果）。
     *
     * 与 [pendingText] 的区别：pendingText 是直接上屏，这个是把结果挂到键盘上方的可编辑卡片。
     * Activity finish 后键盘回来时由 Service 取走并调 `inputView.showOcrCard`。
     */
    @Volatile
    private var pendingCardText: String? = null

    /** 输入法启动时登记自己（进程内唯一）。 */
    fun bind(service: TrimeInputMethodService) {
        serviceRef = service
    }

    /** 全屏页识别成功：不直接上屏，回键盘后显示可编辑确认卡片。 */
    fun showCard(text: String) {
        val value = text.trim()
        if (value.isEmpty()) return
        pendingCardText = value
        Timber.d("ocr: card queued (${value.length} chars)")
    }

    /** 全屏页点「上屏」：能立刻提交就提交，否则挂起等键盘回来。 */
    fun commit(text: String) {
        val value = text.trim()
        if (value.isEmpty()) return
        val service = serviceRef
        if (service != null && service.currentInputConnection != null) {
            runCatching {
                Handler(Looper.getMainLooper()).post { service.commitText(value) }
                return
            }.onFailure { Timber.w(it, "ocr: direct commit failed, queue pending") }
        }
        pendingText = value
        Timber.d("ocr: commit queued (${value.length} chars)")
    }

    /** 键盘回来时调用，取走挂起的文字；没有则返回 null。 */
    fun takePending(): String? {
        val value = pendingText
        pendingText = null
        return value
    }

    /** 键盘回来时调用，取走挂起的确认卡片文字；没有则返回 null。 */
    fun takePendingCard(): String? {
        val value = pendingCardText
        pendingCardText = null
        return value
    }

    /** 用户放弃识别时清掉挂起状态，避免下次键盘回来冒出旧卡片。 */
    fun clear() {
        pendingText = null
        pendingCardText = null
    }
}
