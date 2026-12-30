/*
 * SPDX-FileCopyrightText: 2026 Wanwen IME
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.candidates.rerank

import kotlin.math.abs

/**
 * 统一上下文候选重排器 + 前文感知双轨纠错（纯 Kotlin，零 Android 依赖，单帧 <1ms）。
 *
 * 设计原则（无模型也能打，有模型更能打）：
 * 1. **无模型兜底**：未启用 `.gram` 语法模型时，给「光标前文二元/三元搭配」高权重，
 *    把符合上下文的候选稳稳顶到第 1–2 位；
 * 2. **有模型首位守恒**：启用 `.gram` 语法模型时，只要 RIME 首选未被用户手动降权，
 *    绝不抢占第 1 位（守住空格盲打确定性），将高置信个人搭配/近期惯性稳稳推到第 2 位；
 * 3. **近期惯性（LRU 最近 200 词）**：刚打过的多字词在同音候选里获得适度加权；
 * 4. **第一屏去同构冗余**：限制前 5 位里同前两字长词的重复占位，保持第一屏多样性；
 * 5. **长按降权常驻**：用户手动降权的词独立于上下文重排开关，始终下沉；
 * 6. **前文感知双轨纠错**：当用户输入与前文高频后续词的已知拼音只差 1 处 QWERTY 邻键替换、
 *    相邻换位或重复键多按（哪怕打成了另一个合法拼音，如 `看` + `ning` 误触 `bing`），
 *    直接返回高疑似纠错词插入次位。
 */
class CandidateReranker(
    private val maxRecentWords: Int = 200,
    private val maxWordPinyins: Int = 300,
    private val maxDemotedWords: Int = 100,
) {
    private val lock = Any()
    private var seq = 0L
    private var dirty = false

    /** 近期上屏词 -> 最近序号（LRU） */
    private val recentSeq = LinkedHashMap<String, Long>(64, 0.75f, true)

    /** 词 -> 纯小写拼音字母串（用于前文感知双轨纠错，自动学习用户常用词与专有名词） */
    private val wordToPinyin = LinkedHashMap<String, String>(64, 0.75f, true)

    /** 用户长按删除/降权的词（本会话内压低权重，再次主动上屏自动解除） */
    private val demotedWords = LinkedHashMap<String, Long>(32, 0.75f, true)

    /** 记录一次刚上屏的中文词及其对应的拼音串（空拼音也可只记近因） */
    fun recordCommitted(
        word: String,
        pinyin: String? = null,
    ) {
        val w = ChineseWord.normalize(word) ?: return
        val normalizedPy = normalizeLetters(pinyin)
        synchronized(lock) {
            demotedWords.remove(w)
            recentSeq[w] = ++seq
            while (recentSeq.size > maxRecentWords) {
                val eldest = recentSeq.keys.firstOrNull() ?: break
                recentSeq.remove(eldest)
            }
            if (normalizedPy.length >= 2) {
                if (wordToPinyin[w] != normalizedPy) dirty = true
                wordToPinyin[w] = normalizedPy
                while (wordToPinyin.size > maxWordPinyins) {
                    val eldest = wordToPinyin.keys.firstOrNull() ?: break
                    wordToPinyin.remove(eldest)
                }
            }
        }
    }

    /**
     * 忘记并降权某个词（用户长按候选删除时调用）：
     * - 移出近期惯性与词-拼音表（不再触发误触纠错与近因加分）；
     * - 记入降权表，使重排阶段将其压低；若用户后续再次主动上屏该词则自动恢复。
     * @return 是否确实从近期惯性或词-拼音表中清除了记录
     */
    fun forget(word: String): Boolean {
        val w = ChineseWord.normalize(word) ?: word.trim()
        if (w.isEmpty()) return false
        synchronized(lock) {
            val removedRecent = recentSeq.remove(w) != null
            val removedPy = wordToPinyin.remove(w) != null
            if (removedPy) dirty = true
            demotedWords[w] = ++seq
            while (demotedWords.size > maxDemotedWords) {
                val eldest = demotedWords.keys.firstOrNull() ?: break
                demotedWords.remove(eldest)
            }
            return removedRecent || removedPy
        }
    }

    /** 若词-拼音映射自上次落盘后有变动则返回 true 并复位脏标记 */
    fun consumeDirty(): Boolean =
        synchronized(lock) {
            val wasDirty = dirty
            dirty = false
            wasDirty
        }

    /** 序列化词-拼音映射（TSV，单行 `word\tpinyin`，零外部依赖） */
    fun encodeWordPinyins(): String =
        synchronized(lock) {
            if (wordToPinyin.isEmpty()) return ""
            val sb = StringBuilder(wordToPinyin.size * 16)
            for ((w, py) in wordToPinyin) {
                sb.append(w).append('\t').append(py).append('\n')
            }
            sb.toString()
        }

    /** 反序列化词-拼音映射（坏行静默跳过，遵循上限，不触发脏标记） */
    fun decodeWordPinyins(raw: String) {
        if (raw.isBlank()) return
        synchronized(lock) {
            for (line in raw.lineSequence()) {
                val tab = line.indexOf('\t')
                if (tab <= 0 || tab >= line.length - 1) continue
                val w = ChineseWord.normalize(line.substring(0, tab)) ?: continue
                val py = normalizeLetters(line.substring(tab + 1))
                if (py.length < 2) continue
                if (!wordToPinyin.containsKey(w)) { // 保留会话内更新过的映射
                    wordToPinyin[w] = py
                }
                while (wordToPinyin.size > maxWordPinyins) {
                    val eldest = wordToPinyin.keys.firstOrNull() ?: break
                    wordToPinyin.remove(eldest)
                }
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            recentSeq.clear()
            wordToPinyin.clear()
            demotedWords.clear()
            seq = 0L
            dirty = false
        }
    }

    /**
     * 仅应用用户长按降权（独立于「上下文候选优化」开关，确保用户手动删除/降权的词始终生效）。
     * 在前 [topWindow] 项内把被降权项稳妥后移，未降权项保持引擎原始相对顺序。
     */
    fun <T> applyDemotions(
        items: List<T>,
        textOf: (T) -> String,
        externalDemoted: Set<String> = emptySet(),
        topWindow: Int = 12,
    ): List<T> {
        if (items.size <= 1) return items
        val demotedSnapshot =
            synchronized(lock) {
                mergeDemotedLocked(externalDemoted)
            }
        if (demotedSnapshot.isEmpty()) return items
        val window = minOf(items.size, topWindow)
        var hasDemotedInWindow = false
        for (i in 0 until window) {
            if (textOf(items[i]) in demotedSnapshot) {
                hasDemotedInWindow = true
                break
            }
        }
        if (!hasDemotedInWindow) return items
        val kept = ArrayList<T>(window)
        val demoted = ArrayList<T>()
        for (i in 0 until window) {
            val item = items[i]
            if (textOf(item) in demotedSnapshot) {
                demoted += item
            } else {
                kept += item
            }
        }
        val result = ArrayList<T>(items.size)
        result.addAll(kept)
        result.addAll(demoted)
        if (window < items.size) {
            for (i in window until items.size) {
                result += items[i]
            }
        }
        return result
    }

    /**
     * 对引擎候选列表的前 [topWindow] 项做轻量上下文重排，保留原对象的索引映射。
     * （兼容旧字符串列表调用：视为已建立习惯 count=3, confidence=1.0）
     */
    fun <T> rerank(
        items: List<T>,
        textOf: (T) -> String,
        bigramTop: List<String>,
        trigramTop: List<String>,
        hasGrammarModel: Boolean,
        topWindow: Int = 12,
    ): List<T> =
        rerankScored(
            items = items,
            textOf = textOf,
            bigramTop = bigramTop.map { ScoredNext(it, count = 3, confidence = 1.0, rankScore = 3.0) },
            trigramTop = trigramTop.map { ScoredNext(it, count = 3, confidence = 1.0, rankScore = 3.0) },
            hasGrammarModel = hasGrammarModel,
            topWindow = topWindow,
        )

    /**
     * 规范化置信度门控重排：
     * - 有语法模型时，只要 RIME 首选未被用户降权，严守第 1 位不动，上下文命中推至第 2 位；
     * - 无语法模型时，高置信个人二元/三元组可补位顶至第 1 位；
     * - 融合 [externalDemoted]（来自 LocalBigramStore 持久化降权表），重启后仍生效。
     */
    fun <T> rerankScored(
        items: List<T>,
        textOf: (T) -> String,
        bigramTop: List<ScoredNext>,
        trigramTop: List<ScoredNext>,
        hasGrammarModel: Boolean,
        topWindow: Int = 12,
        externalDemoted: Set<String> = emptySet(),
    ): List<T> {
        if (items.size <= 1) return items
        val window = minOf(items.size, topWindow)
        val triMap = HashMap<String, Pair<Int, ScoredNext>>(trigramTop.size)
        trigramTop.forEachIndexed { idx, s -> triMap.putIfAbsent(s.text, idx to s) }
        val biMap = HashMap<String, Pair<Int, ScoredNext>>(bigramTop.size)
        bigramTop.forEachIndexed { idx, s -> biMap.putIfAbsent(s.text, idx to s) }

        val recentSnapshot: Map<String, Long>
        val demotedSnapshot: Set<String>
        val curSeq: Long
        synchronized(lock) {
            recentSnapshot = HashMap(recentSeq)
            demotedSnapshot = mergeDemotedLocked(externalDemoted)
            curSeq = seq
        }

        val topText = textOf(items[0])
        val lockTop = hasGrammarModel && topText !in demotedSnapshot
        val startIdx = if (lockTop) 1 else 0

        val scored = ArrayList<ScoredItem<T>>(window - startIdx)
        for (i in startIdx until window) {
            val item = items[i]
            val text = textOf(item)
            var score = (window - i).toDouble()
            val isDemoted = text in demotedSnapshot

            if (isDemoted) {
                score -= if (i == 0) 2.5 else 4.5
            } else {
                val triHit = triMap[text]
                val biHit = biMap[text]
                if (triHit != null) {
                    val (tIdx, stat) = triHit
                    score +=
                        if (stat.count < 2) {
                            if (hasGrammarModel) 0.8 else 2.2
                        } else if (hasGrammarModel) {
                            (5.2 - tIdx * 0.6).coerceAtLeast(2.4) * stat.confidence
                        } else {
                            (10.0 - tIdx * 0.9).coerceAtLeast(5.5) * stat.confidence
                        }
                } else if (biHit != null) {
                    val (bIdx, stat) = biHit
                    score +=
                        if (stat.count < 2) {
                            if (hasGrammarModel) 0.4 else 1.5
                        } else if (hasGrammarModel) {
                            (3.4 - bIdx * 0.45).coerceAtLeast(1.4) * stat.confidence
                        } else {
                            (7.5 - bIdx * 0.75).coerceAtLeast(3.6) * stat.confidence
                        }
                }

                // 近期惯性只对多字词加权，避免单字霸屏
                if (text.length >= 2 && curSeq > 0L) {
                    val last = recentSnapshot[text]
                    if (last != null) {
                        val age = (curSeq - last).coerceAtLeast(0L)
                        val decay = (1.0 - age.toDouble() / maxRecentWords.toDouble()).coerceIn(0.15, 1.0)
                        score += (if (hasGrammarModel) 1.35 else 1.85) * decay
                    }
                }
            }

            scored += ScoredItem(item, text, i, score)
        }

        scored.sortWith(compareByDescending<ScoredItem<T>> { it.score }.thenBy { it.origIndex })

        // 第一屏（前 5 位）去同构冗余：相同前 2 字的长词（>=3 字）最多占 2 个黄金位
        val head = ArrayList<T>(window)
        val deferred = ArrayList<T>()
        val prefixCounts = HashMap<String, Int>()
        if (lockTop) {
            head += items[0]
            if (topText.length >= 3) {
                prefixCounts[topText.substring(0, 2)] = 1
            }
        }
        for (entry in scored) {
            val t = entry.text
            val isFirstScreen = head.size < 5
            if (isFirstScreen && t.length >= 3) {
                val p2 = t.substring(0, 2)
                val cnt = prefixCounts[p2] ?: 0
                if (cnt >= 2) {
                    deferred += entry.item
                    continue
                }
                prefixCounts[p2] = cnt + 1
            }
            head += entry.item
        }
        head.addAll(deferred)
        if (window < items.size) {
            for (i in window until items.size) {
                head += items[i]
            }
        }
        return head
    }

    private fun mergeDemotedLocked(externalDemoted: Set<String>): Set<String> =
        if (demotedWords.isEmpty()) {
            externalDemoted
        } else if (externalDemoted.isEmpty()) {
            HashSet(demotedWords.keys)
        } else {
            HashSet<String>(demotedWords.size + externalDemoted.size).apply {
                addAll(demotedWords.keys)
                addAll(externalDemoted)
            }
        }

    /**
     * 前文感知双轨纠错：在当前输入与前文高频后续词的已知拼音仅差 ≤1 处物理误触
     * （QWERTY 邻键替换 / 相邻字母换位 / 重复键多按）且不在当前首选时，返回高疑似纠错词。
     */
    fun findContextCorrection(
        rawPinyin: String,
        contextNextWords: List<String>,
        existingTopText: String?,
    ): String? {
        val typed = normalizeLetters(rawPinyin)
        if (typed.length < 3 || contextNextWords.isEmpty()) return null
        val snapshot: Map<String, String>
        synchronized(lock) {
            if (wordToPinyin.isEmpty()) return null
            snapshot = HashMap(wordToPinyin)
        }
        for (word in contextNextWords) {
            if (word == existingTopText) continue
            val targetPy = snapshot[word] ?: continue
            if (typed == targetPy) continue
            if (isSingleTypoMatch(typed, targetPy)) {
                return word
            }
        }
        return null
    }

    private data class ScoredItem<T>(
        val item: T,
        val text: String,
        val origIndex: Int,
        val score: Double,
    )

    companion object {
        private val QWERTY_ADJ: Map<Char, Set<Char>> =
            mapOf(
                'q' to setOf('w', 'a', 's'),
                'w' to setOf('q', 'e', 'a', 's', 'd'),
                'e' to setOf('w', 'r', 's', 'd', 'f'),
                'r' to setOf('e', 't', 'd', 'f', 'g'),
                't' to setOf('r', 'y', 'f', 'g', 'h'),
                'y' to setOf('t', 'u', 'g', 'h', 'j'),
                'u' to setOf('y', 'i', 'h', 'j', 'k'),
                'i' to setOf('u', 'o', 'j', 'k', 'l'),
                'o' to setOf('i', 'p', 'k', 'l'),
                'p' to setOf('o', 'l'),
                'a' to setOf('q', 'w', 's', 'z', 'x'),
                's' to setOf('a', 'd', 'w', 'e', 'z', 'x', 'c'),
                'd' to setOf('s', 'f', 'e', 'r', 'x', 'c', 'v'),
                'f' to setOf('d', 'g', 'r', 't', 'c', 'v', 'b'),
                'g' to setOf('f', 'h', 't', 'y', 'v', 'b', 'n'),
                'h' to setOf('g', 'j', 'y', 'u', 'b', 'n', 'm'),
                'j' to setOf('h', 'k', 'u', 'i', 'n', 'm'),
                'k' to setOf('j', 'l', 'i', 'o', 'm'),
                'l' to setOf('k', 'o', 'p'),
                'z' to setOf('a', 's', 'x'),
                'x' to setOf('z', 'c', 's', 'd', 'a'),
                'c' to setOf('x', 'v', 'd', 'f', 's'),
                'v' to setOf('c', 'b', 'f', 'g', 'd'),
                'b' to setOf('v', 'n', 'g', 'h', 'f'),
                'n' to setOf('b', 'm', 'h', 'j', 'g'),
                'm' to setOf('n', 'j', 'k', 'h'),
            )

        /** 判定 [typed] 与 [target] 是否恰好相差 1 处物理误触（邻键替换 / 相邻换位 / 重复键多按 / 漏打相邻重复字母） */
        internal fun isSingleTypoMatch(
            typed: String,
            target: String,
        ): Boolean {
            if (typed == target) return false
            val lenDiff = typed.length - target.length
            if (abs(lenDiff) > 1) return false
            if (lenDiff == 0) {
                var diff1 = -1
                var diff2 = -1
                for (i in typed.indices) {
                    if (typed[i] != target[i]) {
                        if (diff1 < 0) {
                            diff1 = i
                        } else if (diff2 < 0) {
                            diff2 = i
                        } else {
                            return false
                        }
                    }
                }
                // 单处 QWERTY 邻键替换（如 shuruga vs shurufa / ning vs bing）
                if (diff1 >= 0 && diff2 < 0) {
                    return QWERTY_ADJ[typed[diff1]]?.contains(target[diff1]) == true
                }
                // 单处相邻两字母换位（如 shuurfa vs shurufa）
                if (diff1 >= 0 && diff2 == diff1 + 1) {
                    return typed[diff1] == target[diff2] && typed[diff2] == target[diff1]
                }
                return false
            }
            // 多按了一次重复键（如 shuruffa vs shurufa）
            if (lenDiff == 1) {
                var i = 0
                var j = 0
                var skipped = false
                while (i < typed.length && j < target.length) {
                    if (typed[i] == target[j]) {
                        i++
                        j++
                    } else if (!skipped && i > 0 && typed[i] == typed[i - 1]) {
                        skipped = true
                        i++
                    } else {
                        return false
                    }
                }
                if (j < target.length) return false
                if (i == typed.length) return skipped
                return !skipped && i == typed.length - 1 && typed[i] == typed[i - 1]
            }
            // 漏打了一次相邻重复字母（如 dianao vs diannao / kunan vs kunnan）
            if (lenDiff == -1) {
                var i = 0
                var j = 0
                var skipped = false
                while (i < typed.length && j < target.length) {
                    if (typed[i] == target[j]) {
                        i++
                        j++
                    } else if (!skipped && j > 0 && target[j] == target[j - 1]) {
                        skipped = true
                        j++
                    } else {
                        return false
                    }
                }
                if (i < typed.length) return false
                if (j == target.length) return skipped
                return !skipped && j == target.length - 1 && target[j] == target[j - 1]
            }
            return false
        }

        internal fun normalizeLetters(raw: String?): String {
            if (raw.isNullOrEmpty()) return ""
            val sb = StringBuilder(raw.length)
            for (c in raw) {
                val lower = c.lowercaseChar()
                if (lower in 'a'..'z') sb.append(lower)
            }
            return sb.toString()
        }
    }
}
