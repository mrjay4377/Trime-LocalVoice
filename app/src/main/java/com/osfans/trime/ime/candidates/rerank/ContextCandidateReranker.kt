/*
 * SPDX-FileCopyrightText: 2026 Rime community · 2026 Wanwen IME
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.candidates.rerank

import android.content.Context
import com.osfans.trime.core.CandidateProto
import com.osfans.trime.core.Candidates
import com.osfans.trime.ime.voice.LocalVoiceSettings
import java.io.File

/**
 * 上下文候选重排桥接（移植自 wanwen，默认关闭）。
 *
 * 本分支候选由 native librime 生成，UI 全部使用 [Candidates.Paged.candidates] 的数组下标。
 * 因此这里在 Rime 响应出口统一重排显示顺序，并维护 `displayIndex -> nativeIndex` 映射：
 * - [apply] 重排候选数组与 highlighted，同时生成映射；
 * - [mapIndex] 供 `Rime.selectCandidate` / `deleteCandidate` 把点击/长按的下标还原成引擎下标；
 * - [shouldInterceptSpace] 让空格上屏的仍是显示第 1 位，避免「显示 A、空格出 B」。
 *
 * 关闭时完全透传，映射为空，对既有输入行为零影响。
 */
object ContextCandidateReranker {
    private const val TOP_WINDOW = 12

    @Volatile
    private var enabled = false

    private var store: LocalBigramStore? = null
    private val reranker = CandidateReranker()

    /** 当前页的显示下标 -> 引擎原生下标；空数组表示未重排（恒等映射）。 */
    @Volatile
    private var displayToNative: IntArray = intArrayOf()
    private var nativeToDisplay: IntArray = intArrayOf()

    /** 最近上屏的最多 3 个纯中文词，用于二元/三元搭配查询。 */
    private val recentCommitted = ArrayDeque<String>()
    private var lastPreedit = ""

    fun attach(context: Context) {
        if (store == null) {
            store = runCatching { LocalBigramStore(File(context.filesDir, LocalBigramStore.FILE_NAME)) }.getOrNull()
        }
        enabled = LocalVoiceSettings.isContextCandidateRerankEnabled(context)
        if (!enabled) clearMapping()
    }

    fun setEnabled(context: Context, value: Boolean) {
        enabled = value
        if (!value) {
            clearMapping()
            reranker.clear()
        } else {
            attach(context)
        }
    }

    fun isEnabled(): Boolean = enabled

    fun clearMapping() {
        displayToNative = intArrayOf()
        nativeToDisplay = intArrayOf()
    }

    /** 组合编码（拼音等）供近期惯性/后续纠错使用；不在上屏路径做 IO。 */
    fun onPreedit(preedit: String?) {
        lastPreedit = CandidateReranker.normalizeLetters(preedit)
    }

    /** 上屏一个词：更新本机词对表与近期惯性（纯内存，落盘由后台线程合批）。 */
    fun onCommitted(text: String) {
        val word = ChineseWord.normalize(text) ?: return
        val recent = recentCommitted.toList()
        val prev = recent.lastOrNull()
        if (prev != null) {
            store?.record(prev, word)
            if (recent.size >= 2) {
                store?.recordTrigram(recent[recent.size - 2], prev, word)
            }
        }
        recentCommitted.addLast(word)
        while (recentCommitted.size > 3) recentCommitted.removeFirst()
        reranker.recordCommitted(word, lastPreedit.ifEmpty { null })
    }

    /** 长按候选「忘记这个词」时同步降权，跨重启生效。 */
    fun demote(text: String) {
        val word = ChineseWord.normalize(text) ?: text.trim().takeIf { it.isNotEmpty() } ?: return
        store?.demote(word)
        if (enabled) reranker.forget(word)
    }

    /**
     * 对当前页候选做上下文重排；返回新的 [Candidates.Paged]（未启用时原样返回）。
     * 只重排 [TOP_WINDOW] 项内的真实引擎候选，不插入虚拟候选，保证下标映射始终有效。
     */
    fun apply(paged: Candidates.Paged): Candidates.Paged {
        val src = paged.candidates
        if (!enabled || src.size <= 1 || store == null) {
            clearMapping()
            return paged
        }
        val items = ArrayList<IndexedCandidate>(src.size)
        for (i in src.indices) {
            items += IndexedCandidate(i, src[i])
        }
        val local = store ?: return paged
        val recent = recentCommitted.toList()
        val prev = recent.lastOrNull()
        val prev1 = recent.takeIf { it.size >= 2 }?.let { it[it.size - 2] }
        val bigramTop = if (prev != null) local.topNextScored(prev, 12) else emptyList()
        val trigramTop = if (prev1 != null && prev != null) local.topNextTrigramScored(prev1, prev, 8) else emptyList()
        val externalDemoted = local.demotedSnapshot()

        val ordered =
            reranker.rerankScored(
                items = items,
                textOf = { it.candidate.text },
                bigramTop = bigramTop,
                trigramTop = trigramTop,
                hasGrammarModel = false, // v169 尚未启用 .gram；启用后由 GrammarModelPolicy 提供
                topWindow = minOf(TOP_WINDOW, items.size),
                externalDemoted = externalDemoted,
            )
        if (ordered.size != items.size) {
            clearMapping()
            return paged
        }
        val displayToNative = IntArray(items.size) { ordered[it].nativeIndex }
        val nativeToDisplay = IntArray(items.size)
        for (d in displayToNative.indices) nativeToDisplay[displayToNative[d]] = d

        val newHighlighted = paged.highlighted.let { nativeToDisplay.getOrNull(it) ?: 0 }
        this.displayToNative = displayToNative
        this.nativeToDisplay = nativeToDisplay
        return paged.copy(
            highlighted = newHighlighted,
            candidates = Array(ordered.size) { ordered[it].candidate },
        )
    }

    /** 把 UI 显示的候选下标还原为引擎原生下标；未重排时恒等返回。 */
    fun mapIndex(displayIndex: Int): Int =
        if (displayIndex < 0) displayIndex else displayToNative.getOrNull(displayIndex) ?: displayIndex

    /**
     * 空格是否应改走「选显示第 1 位」：仅当重排确实改变了第 1 位时拦截，
     * 避免显示顺序与空格上屏结果不一致。
     */
    fun shouldInterceptSpace(): Boolean {
        val map = displayToNative
        return enabled && map.isNotEmpty() && map[0] != 0
    }

    fun destroy() {
        clearMapping()
        store?.flush()
        store?.close()
        store = null
        enabled = false
    }

    private data class IndexedCandidate(
        val nativeIndex: Int,
        val candidate: CandidateProto,
    )
}
