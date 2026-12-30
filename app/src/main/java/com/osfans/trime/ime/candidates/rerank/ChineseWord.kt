/*
 * SPDX-FileCopyrightText: 2026 Wanwen IME
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.candidates.rerank

/**
 * 「这是不是一个中文词」的唯一判据（本机词对学习与候选过滤共用）。
 *
 * 口径：整个字符串**全是汉字**，长度 1–[MAX_CHARS] 个字。
 * 也就是说 ASCII 字母数字、标点、空白、emoji、混合串一律不算——词对学习只吃
 * 「中文词 → 中文词」这条关系，混进来的东西只会污染预测。
 *
 * 汉字范围取 CJK 统一表意文字（含扩展 A/B）与兼容表意文字，外加 `々`（叠字记号）
 * 与 `〇`；不含假名、谚文、标点区。
 */
object ChineseWord {
    /** 一个词最多算多少字（再长就不是词而是句子了） */
    const val MAX_CHARS = 12

    /** 纯中文词 → 去掉首尾空白后的词；否则 null */
    fun normalize(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        var chars = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            if (!isHan(codePoint)) return null
            chars++
            if (chars > MAX_CHARS) return null
            index += Character.charCount(codePoint)
        }
        return text
    }

    /** 单个码位是不是汉字 */
    fun isHan(codePoint: Int): Boolean =
        when (codePoint) {
            in 0x4E00..0x9FFF -> true // CJK 统一表意文字
            in 0x3400..0x4DBF -> true // 扩展 A
            in 0xF900..0xFAFF -> true // 兼容表意文字
            in 0x20000..0x2FA1F -> true // 扩展 B–F + 兼容补充
            0x3005, 0x3007 -> true // 々（叠字记号）、〇
            else -> false
        }
}

/**
 * alpha75 本机词对学习口径：中文词（[ChineseWord]）或 2–16 位常规 ASCII 英文词
 * （`[A-Za-z][A-Za-z0-9_-]{1,15}`；纯数字、URL、邮箱、标点一律不收）。
 * 用于中英混排短搭配学习（`发个→PR`、`跑一下→Gradle`）。
 */
object LearnableWord {
    private val SHORT_ENGLISH = Regex("^[A-Za-z][A-Za-z0-9_-]{1,15}$")

    fun normalize(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        ChineseWord.normalize(text)?.let { return it }
        if (!SHORT_ENGLISH.matches(text)) return null
        return text
    }

    fun isShortEnglish(raw: String?): Boolean {
        val text = raw?.trim().orEmpty()
        return text.isNotEmpty() && ChineseWord.normalize(text) == null && SHORT_ENGLISH.matches(text)
    }
}
