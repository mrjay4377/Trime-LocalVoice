// SPDX-FileCopyrightText: 2026 Rime community
//
// SPDX-License-Identifier: GPL-3.0-or-later

package com.osfans.trime.actions.ocr

import android.content.Context
import com.osfans.trime.data.opencc.OpenCCDictManager
import timber.log.Timber
import kotlin.math.ln

/**
 * 拍照识字结果的文本后处理。
 *
 * - 简→繁：复用项目内置的 OpenCC（assets/shared/opencc/s2t.json），与输入法简繁输出一致；
 * - 中英文自动空格：在 CJK 与拉丁字母/数字之间补一个空格，阅读更自然（逐行处理，保留换行）。
 */
object OcrTextPostprocess {
    // ---------------------------------------------------------------- 英文词间空格
    // PP-OCR 中文字典没有空格 token，识别结果里英文单词会全部粘在一起
    // （TextView 没有空格可断词，只能在任意字母处硬折行）。这里用按词频排序的
    // 英文词表做最优分词，把粘连的连续字母串切开并补回空格；中文/标点/数字不动。

    private const val WORDS_ASSET = "ocr/en_words.txt"
    private const val MAX_WORD = 24
    private const val UNKNOWN_COST_PER_CHAR = 2.2
    private const val UNKNOWN_COST_BASE = 2.0
    private const val BIG = 1_000_000.0

    /** word -> 频率排名（越小越常用）；null 表示词表还没加载。 */
    @Volatile
    private var wordRank: Map<String, Int>? = null

    /** 用应用上下文加载词表（assets/ocr/en_words.txt）。进程内只加载一次，失败不影响识别。 */
    fun init(context: Context) {
        if (wordRank != null) return
        runCatching {
            val map = HashMap<String, Int>(12_000)
            context.assets.open(WORDS_ASSET).bufferedReader().useLines { lines ->
                var rank = 0
                lines.forEach { line ->
                    val w = line.trim().lowercase()
                    if (w.isNotEmpty() && !map.containsKey(w)) map[w] = ++rank
                }
            }
            wordRank = map
            Timber.d("ocr: english words loaded: ${map.size}")
        }.onFailure { Timber.w(it, "ocr: load english words failed") }
    }

    private fun isAsciiLetter(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z'

    /** 单个候选词的代价：词表内=ln(rank+1)，未知块=按长度线性计价；禁止单字母碎片。 */
    private fun wordCost(word: String, rank: Map<String, Int>): Double {
        val len = word.length
        val r = rank[word.lowercase()]
        if (r != null) {
            if (len == 1 && word.lowercase() !in setOf("a", "i")) return BIG
            return ln(r + 1.0)
        }
        if (len < 2) return BIG
        return UNKNOWN_COST_PER_CHAR * len + UNKNOWN_COST_BASE
    }

    /** 对一段纯字母串做动态规划最优分词，返回以空格连接的词。 */
    private fun splitLetters(run: String, rank: Map<String, Int>): String {
        val n = run.length
        if (n < 2) return run
        val inf = Double.MAX_VALUE / 4
        val dp = DoubleArray(n + 1) { inf }
        val prev = IntArray(n + 1) { -1 }
        dp[0] = 0.0
        for (i in 1..n) {
            val maxLen = minOf(MAX_WORD, i)
            for (len in 1..maxLen) {
                val start = i - len
                val w = run.substring(start, i)
                val cost = wordCost(w, rank)
                val candidate = dp[start] + cost
                if (candidate < dp[i]) {
                    dp[i] = candidate
                    prev[i] = start
                }
            }
        }
        val words = ArrayList<String>()
        var i = n
        var guard = 0
        while (i > 0 && guard++ <= n) {
            val start = prev[i]
            if (start < 0) {
                words.add(run.substring(0, i))
                break
            }
            words.add(run.substring(start, i))
            i = start
        }
        words.reverse()
        return words.joinToString(" ")
    }

    /**
     * 给粘连的英文补词间空格：只处理连续的 ASCII 字母串，其余字符（中文/标点/数字/
     * 已有空格/换行）原样保留。大写字母视为天然词首（专有名词如 Xi Jinping 不被拆碎）。
     */
    fun restoreEnglishSpaces(text: String): String {
        val rank = wordRank ?: return text
        val sb = StringBuilder(text.length + 16)
        var i = 0
        while (i < text.length) {
            if (!isAsciiLetter(text[i])) {
                sb.append(text[i])
                i++
                continue
            }
            val start = i
            while (i < text.length && isAsciiLetter(text[i])) i++
            val run = text.substring(start, i)
            // 大写字母（非首位）强制断词，让专有名词/句首词独立成段。
            val segments = ArrayList<String>()
            var segStart = 0
            for (k in 1 until run.length) {
                if (run[k] in 'A'..'Z') {
                    segments.add(run.substring(segStart, k))
                    segStart = k
                }
            }
            segments.add(run.substring(segStart))
            val parts = ArrayList<String>()
            for (seg in segments) if (seg.isNotEmpty()) parts.add(splitLetters(seg, rank))
            sb.append(parts.joinToString(" "))
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------- 识别后排版
    // 卡片上「排版」按钮展开的 6 项操作，全部是纯文本变换，直接作用于编辑框内容。

    /** 清理每行行首/行尾空格（半角、全角、制表符），保留换行与空行。 */
    fun trimLineSpaces(text: String): String =
        text.lines().joinToString("\n") { it.trim(' ', '\u3000', '\t') }

    /** 清理多余空行：连续空行只留一个。 */
    fun collapseBlankLines(text: String): String {
        val sb = StringBuilder(text.length)
        var blankRun = 0
        for (line in text.lines()) {
            if (line.isBlank()) {
                blankRun++
                if (blankRun == 1) sb.append('\n')
            } else {
                blankRun = 0
                sb.append(line).append('\n')
            }
        }
        return sb.toString().trimEnd('\n')
    }

    /** 合并为段落：去掉 OCR 逐行硬断行，只在句末标点处保留换行分段。 */
    fun mergeParagraphs(text: String): String {
        val sentenceEnd = setOf('。', '！', '？', '；', '…', '.', '!', '?', ';')
        val sb = StringBuilder(text.length)
        for (line in text.lines()) {
            val t = line.trim(' ', '\u3000', '\t')
            if (t.isEmpty()) continue
            // 英文行拼接时补一个空格，避免英文单词粘连
            if (sb.isNotEmpty() && sb.last() != '\n' &&
                isLatinOrDigit(sb.last()) && isLatinOrDigit(t.first())
            ) {
                sb.append(' ')
            }
            sb.append(t)
            if (sb.last() in sentenceEnd) sb.append('\n')
        }
        return sb.toString().trim('\n')
    }

    /** 按标点换行：在句末标点后断行（连续标点合并成一个换行）。 */
    fun breakByPunctuation(text: String): String {
        val ends = setOf('。', '！', '？', '；', '!', '?', ';')
        val sb = StringBuilder(text.length + 8)
        for (ch in text) {
            if (ch == '\r') continue
            sb.append(ch)
            if (ch in ends) sb.append('\n')
        }
        return sb.toString().replace(Regex("\n{2,}"), "\n").trim('\n')
    }

    /** 中文标点修正：中文语境下把半角标点转成对应的全角标点。 */
    fun fixChinesePunctuation(text: String): String {
        val pairs =
            mapOf(
                ',' to '，',
                '.' to '。',
                ';' to '；',
                ':' to '：',
                '?' to '？',
                '!' to '！',
                '(' to '（',
                ')' to '）',
            )
        val fullPunct = setOf('，', '。', '；', '：', '？', '！', '（', '）', '、', '“', '”')
        val chars = text.toCharArray()
        for (i in chars.indices) {
            val full = pairs[chars[i]] ?: continue
            val prev = if (i > 0) chars[i - 1] else '\u0000'
            val next = if (i < chars.lastIndex) chars[i + 1] else '\u0000'
            if (isCjk(prev) || isCjk(next) || prev in fullPunct || next in fullPunct) {
                chars[i] = full
            }
        }
        return String(chars)
    }

    /** 删除空格：半角、全角、制表符全删，保留换行。 */
    fun removeSpaces(text: String): String =
        text.filter { it != ' ' && it != '\u3000' && it != '\t' }

    /** 简→繁转换；OpenCC 不可用时安全返回原文。 */
    fun toTraditional(text: String): String =
        runCatching { OpenCCDictManager.convertLine(text, "s2t.json") }
            .getOrElse { error ->
                Timber.w(error, "ocr: s2t conversion failed, keep raw")
                text
            }

    private fun isCjk(ch: Char): Boolean =
        ch in '\u3400'..'\u4dbf' || // CJK 扩展 A
            ch in '\u4e00'..'\u9fff' || // CJK 统一汉字
            ch in '\uf900'..'\ufaff' || // 兼容表意文字
            ch in '\u3000'..'\u303f' // CJK 标点

    private fun isLatinOrDigit(ch: Char): Boolean =
        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9'

    /**
     * 归一化空格 + 在 CJK 与拉丁/数字交界处补空格：
     * - 模型词典里的空格是全角 U+3000，先归一成半角，否则看着像有空格、实际是全角字符；
     * - 连续空格折叠成一个，行首/行尾空格去掉；
     * - 中文与英文/数字交界补一个空格，保留原有换行。
     * 由 [OcrPrefs.autoSpace] 控制（默认开），这里只提供能力。
     */
    fun autoSpace(text: String): String {
        val chars = text.replace('\u3000', ' ')
        val sb = StringBuilder(chars.length + 8)
        var pendingSpace = false
        for (cur in chars) {
            if (cur == '\n') {
                // 换行丢弃待写空格：去掉行尾空格
                pendingSpace = false
                sb.append('\n')
                continue
            }
            if (cur == ' ') {
                // 只在已有正文且不在行首时记一个空格
                if (sb.isNotEmpty() && sb.last() != '\n') pendingSpace = true
                continue
            }
            if (sb.isNotEmpty()) {
                val prev = sb.last()
                if (prev != '\n' && prev != ' ' &&
                    ((isCjk(prev) && isLatinOrDigit(cur)) || (isLatinOrDigit(prev) && isCjk(cur)))
                ) {
                    pendingSpace = true
                }
            }
            if (pendingSpace && sb.isNotEmpty() && sb.last() != '\n') sb.append(' ')
            pendingSpace = false
            sb.append(cur)
        }
        // 结尾待写空格不写出
        return sb.toString()
    }
}
