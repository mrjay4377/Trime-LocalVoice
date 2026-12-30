/*
 * SPDX-FileCopyrightText: 2026 Wanwen IME
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.candidates.rerank

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * 本机词对学习（bigram）：`上一个上屏词 → 这一次上屏词` 的计数表。
 *
 * 联想的第一路来源（[PredictionEngine] 里注册的 [LocalBigramSource]）：记的是**用户自己的**
 * 词对——「中国 → 人民」这类只在用户反复这么打字时才成立的关系，任何静态词库都给不出来。
 * 数据只在设备上，不联网、不上传。
 *
 * ## 数据形状
 *
 * `prev -> (next -> count)`：`prev` **恒为纯中文词**（见 [ChineseWord]），`next` 有两类——
 * 词（[record]，`中国 → 人民`）与符号（[recordSymbol]，`你好 → ！`）。两类共用一张表：
 * 它们回答的是同一个问题「这个词后面接着出现了什么」，只是查询时分开口径
 * （[topNext] 只给词、[topSymbols] 只给符号），互不污染。
 *
 * 上限三条：
 * - [maxPairs] 全表最多多少对（默认 20,000）；
 * - [maxPrev] 最多多少个不同的 prev（默认 5,000）；
 * - [maxNextPerPrev] 同一个 prev 最多记多少个 next（默认 64），超了丢最少用的那条。
 *
 * 淘汰的触发点是**落盘时**（后台线程），不在上屏那一帧：`record` 只做常数级计数，
 * 让「按空格到出字」这条路上没有排序。未落盘期间用硬上限 [maxPairs] × 2 兜底，
 * 保证内存不会无界增长。
 *
 * ## 落盘
 *
 * `filesDir/context_bigram.json`，先写 `.tmp` 再 `rename`（同一目录内 rename 是原子的，
 * 断电不会留下半个文件）。写入合批：`record` 之后 1.2 秒才写一次，连打几十个字也只写一次。
 *
 * 文件格式（自解析，不用 `org.json`——它在 JVM 单测里是"方法未实现"的桩）：
 *
 * ```json
 * {"version":1,"pairs":{"中国":{"人民":3,"政府":1}}}
 * ```
 */
class LocalBigramStore(
    private val file: File,
    private val maxPairs: Int = MAX_PAIRS,
    private val maxPrev: Int = MAX_PREV,
    private val maxNextPerPrev: Int = MAX_NEXT_PER_PREV,
    private val flushDelayMs: Long = FLUSH_DELAY_MS,
) {
    private class EntryStat(
        var count: Int,
        var lastSeq: Long,
        var updatedMs: Long = 0L,
    )

    /** `prev -> (next -> 统计)`；`LinkedHashMap` 只为让落盘顺序稳定 */
    private val table = LinkedHashMap<String, LinkedHashMap<String, EntryStat>>()

    /** 三元组：`(prev1 + "\u0001" + prev2) -> (next -> 统计)`，捕捉双词搭配（如 `今天 + 天气 → 真好`） */
    private val trigrams = LinkedHashMap<String, LinkedHashMap<String, EntryStat>>()

    /** alpha76：删除墓碑 `prev\u0001next -> 删除时刻(ms)`，同步合并时防止远端拉回被删词对 */
    private val tombstones = HashMap<String, Long>()

    /** 持久化降权/屏蔽词表（用户长按删除候选/联想词后跨重启生效，再次主动上屏自动解除） */
    private val demoted = LinkedHashMap<String, Long>(32, 0.75f, true)

    /** 全表词对总数 / 三元组总数：与表同步维护，淘汰判定不重数 */
    private var totalPairs = 0
    private var totalTrigrams = 0

    /** 单调递增加权序：用于近因权重（最近常用的新词对能更快浮到前排，淘汰时优先保护新词） */
    private var seq = 0L

    private val lock = Any()

    /** 落盘串行化：两次写不许交错 */
    private val writeLock = Any()

    private var loaded = false
    private var dirty = false
    private var flushScheduled = false
    private var closed = false
    /** 每次修改递增，避免多线程落盘时旧快照覆盖新快照（或覆盖 clear） */
    private var generation = 0L
    private var lastWrittenGeneration = -1L

    private val flusher: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "context-bigram").apply { isDaemon = true }
        }

    // ---- 写 ----

    /**
     * 记一次「[prev] 后面跟了 [next]」。
     *
     * 只收纯中文词：ASCII、标点、空白、表情都会被丢掉（[ChineseWord.normalize] 返回 null）。
     * 调用方在上屏路径上，所以这里**不做任何排序 / IO**。
     */
    fun record(
        prev: String,
        next: String,
    ) {
        val p = LearnableWord.normalize(prev) ?: return
        val n = LearnableWord.normalize(next) ?: return
        if (p == n) {
            // 「同上屏词重复」不算词对（连点两次同一个候选不构成上下文）
            return
        }
        synchronized(lock) {
            ensureLoaded()
            demoted.remove(n)
            tombstones.remove(pairKey(p, n))
            val row = table.getOrPut(p) { LinkedHashMap() }
            val now = ++seq
            val nowMs = System.currentTimeMillis()
            val stat = row[n]
            if (stat == null) {
                if (row.size >= maxNextPerPrev) dropWeakestPair(row)
                row[n] = EntryStat(1, now, nowMs)
                totalPairs++
            } else {
                stat.count++
                stat.lastSeq = now
                stat.updatedMs = nowMs
            }
            dirty = true
            // 硬上限：落盘被拖住时也不许无界长（真正的淘汰在 flush 里做）
            if (totalPairs > maxPairs * 2 || table.size > maxPrev * 2) trimLocked()
        }
        scheduleFlush()
    }

    /**
     * 记一次三元组「[prev1] + [prev2] 后面跟了 [next]」（例如 `今天 + 天气 → 真好`）。
     *
     * 三个词都必须是纯中文词，且 `next != prev2`；独立上限 [MAX_TRIGRAMS]，不影响 bigram 容量。
     */
    fun recordTrigram(
        prev1: String,
        prev2: String,
        next: String,
    ) {
        val p1 = ChineseWord.normalize(prev1) ?: return
        val p2 = ChineseWord.normalize(prev2) ?: return
        val n = ChineseWord.normalize(next) ?: return
        if (p2 == n) return
        val key = trigramKey(p1, p2)
        synchronized(lock) {
            ensureLoaded()
            demoted.remove(n)
            val row = trigrams.getOrPut(key) { LinkedHashMap() }
            val now = ++seq
            val nowMs = System.currentTimeMillis()
            val stat = row[n]
            if (stat == null) {
                if (row.size >= MAX_NEXT_PER_TRIGRAM) dropWeakestTrigram(row)
                row[n] = EntryStat(1, now, nowMs)
                totalTrigrams++
            } else {
                stat.count++
                stat.lastSeq = now
                stat.updatedMs = nowMs
            }
            dirty = true
            if (totalTrigrams > MAX_TRIGRAMS * 2 || trigrams.size > MAX_TRIGRAM_KEYS * 2) trimTrigramsLocked()
        }
        scheduleFlush()
    }

    /**
     * 记一次「[prev] 后面跟了 [symbol]」——符号版词对（`你好 → ！`）。
     *
     * [prev] 的判据与 [record] 完全一致（纯中文词）；[symbol] 必须过 [SymbolRules.isSymbol]
     * （全角中文标点，ASCII 与 emoji 不收）。两类 next 进同一张表、同一套上限与淘汰。
     */
    fun recordSymbol(
        prev: String,
        symbol: String,
    ) {
        val p = ChineseWord.normalize(prev) ?: return
        val s = symbol.trim()
        if (!SymbolRules.isSymbol(s)) return
        synchronized(lock) {
            ensureLoaded()
            demoted.remove(s)
            tombstones.remove(pairKey(p, s))
            val row = table.getOrPut(p) { LinkedHashMap() }
            val now = ++seq
            val nowMs = System.currentTimeMillis()
            val stat = row[s]
            if (stat == null) {
                if (row.size >= maxNextPerPrev) dropWeakestPair(row)
                row[s] = EntryStat(1, now, nowMs)
                totalPairs++
            } else {
                stat.count++
                stat.lastSeq = now
                stat.updatedMs = nowMs
            }
            dirty = true
            if (totalPairs > maxPairs * 2 || table.size > maxPrev * 2) trimLocked()
        }
        scheduleFlush()
    }

    /** 删除单条已学习的词对（例如在候选栏长按联想词「删词」时立即生效） */
    fun remove(
        prev: String,
        next: String,
    ): Boolean {
        val p = LearnableWord.normalize(prev) ?: return false
        val n = LearnableWord.normalize(next) ?: next.trim().takeIf { SymbolRules.isSymbol(it) } ?: return false
        var removed = false
        synchronized(lock) {
            ensureLoaded()
            val row = table[p]
            if (row != null && row.remove(n) != null) {
                totalPairs--
                if (row.isEmpty()) table.remove(p)
                tombstones[pairKey(p, n)] = System.currentTimeMillis()
                dirty = true
                removed = true
            }
            // 同时清理以 p 为第二词的三元组里指向 n 的项，避免删掉后仍被三元组顶回来
            val iter = trigrams.entries.iterator()
            while (iter.hasNext()) {
                val (key, triRow) = iter.next()
                val sep = key.indexOf(TRIGRAM_SEP)
                if (sep > 0 && key.substring(sep + 1) == p && triRow.remove(n) != null) {
                    totalTrigrams--
                    if (triRow.isEmpty()) iter.remove()
                    dirty = true
                    removed = true
                }
            }
        }
        if (removed) scheduleFlush()
        return removed
    }

    /**
     * 持久化屏蔽/降权一个词或符号（长按删除任意候选/静态联想词时调用）。
     * 跨重启保持生效；用户后续再次主动上屏该词时自动解除。
     */
    fun demote(word: String): Boolean {
        val w = normalizeDemoteKey(word) ?: return false
        synchronized(lock) {
            ensureLoaded()
            demoted[w] = System.currentTimeMillis()
            while (demoted.size > MAX_DEMOTED) {
                val eldest = demoted.keys.firstOrNull() ?: break
                demoted.remove(eldest)
            }
            dirty = true
        }
        scheduleFlush()
        return true
    }

    /** 用户主动重新上屏该词时解除持久化屏蔽/降权 */
    fun undemote(word: String) {
        val w = normalizeDemoteKey(word) ?: return
        var changed = false
        synchronized(lock) {
            ensureLoaded()
            if (demoted.remove(w) != null) {
                dirty = true
                changed = true
            }
        }
        if (changed) scheduleFlush()
    }

    fun isDemoted(word: String): Boolean {
        val w = normalizeDemoteKey(word) ?: return false
        synchronized(lock) {
            ensureLoaded()
            return w in demoted
        }
    }

    fun demotedSnapshot(): Set<String> =
        synchronized(lock) {
            ensureLoaded()
            if (demoted.isEmpty()) emptySet() else HashSet(demoted.keys)
        }

    private fun normalizeDemoteKey(word: String): String? =
        LearnableWord.normalize(word) ?: word.trim().takeIf { SymbolRules.isSymbol(it) }

    /** 清空本机学习（设置页「清空本机学习」用；落盘立即执行，之后内存与磁盘都是空的） */
    fun clear() {
        synchronized(lock) {
            ensureLoaded()
            table.clear()
            trigrams.clear()
            tombstones.clear()
            demoted.clear()
            totalPairs = 0
            totalTrigrams = 0
            seq = 0L
            dirty = true
        }
        flush()
    }

    // ---- 读 ----

    /**
     * [prev] 后面最常跟的 [limit] 个**词**，按「衰减有效频次 + 近因加权」降序；同分按词排序稳定输出。
     */
    fun topNext(
        prev: String,
        limit: Int = DEFAULT_LIMIT,
    ): List<String> = topNextScored(prev, limit).map { it.text }

    /** 返回带真实频次与校准置信度的下一词列表（供规范化联想与重排层消费） */
    fun topNextScored(
        prev: String,
        limit: Int = DEFAULT_LIMIT,
    ): List<ScoredNext> = topScored(prev, limit) { !SymbolRules.isSymbol(it) }

    /**
     * `[prev1] + [prev2]` 后面最常跟的 [limit] 个词，按「衰减有效频次 + 近因加权」降序。
     */
    fun topNextTrigram(
        prev1: String,
        prev2: String,
        limit: Int = DEFAULT_LIMIT,
    ): List<String> = topNextTrigramScored(prev1, prev2, limit).map { it.text }

    /** 返回带真实频次与校准置信度的三元组下一词列表 */
    fun topNextTrigramScored(
        prev1: String,
        prev2: String,
        limit: Int = DEFAULT_LIMIT,
    ): List<ScoredNext> {
        if (limit <= 0) return emptyList()
        val p1 = ChineseWord.normalize(prev1) ?: return emptyList()
        val p2 = ChineseWord.normalize(prev2) ?: return emptyList()
        val key = trigramKey(p1, p2)
        synchronized(lock) {
            ensureLoaded()
            val row = trigrams[key] ?: return emptyList()
            if (row.isEmpty()) return emptyList()
            val currentSeq = seq
            return row.entries
                .filter { it.key !in demoted }
                .sortedWith(
                    compareByDescending<Map.Entry<String, EntryStat>> { rankScore(it.value, currentSeq) }
                        .thenBy { it.key },
                )
                .take(limit)
                .map { (text, stat) -> toScoredNext(text, stat, currentSeq) }
        }
    }

    /**
     * [prev] 后面最常跟的 [limit] 个**符号**，按「衰减有效频次 + 近因加权」降序；同分按符号排序。
     */
    fun topSymbols(
        prev: String,
        limit: Int = DEFAULT_SYMBOL_LIMIT,
    ): List<String> = topSymbolsScored(prev, limit).map { it.text }

    /** 返回带真实频次与校准置信度的下一符号列表 */
    fun topSymbolsScored(
        prev: String,
        limit: Int = DEFAULT_SYMBOL_LIMIT,
    ): List<ScoredNext> = topScored(prev, limit) { SymbolRules.isSymbol(it) }

    /** [topNextScored] / [topSymbolsScored] 的共同实现 */
    private fun topScored(
        prev: String,
        limit: Int,
        accept: (String) -> Boolean,
    ): List<ScoredNext> {
        if (limit <= 0) return emptyList()
        val p = LearnableWord.normalize(prev) ?: return emptyList()
        synchronized(lock) {
            ensureLoaded()
            val row = table[p] ?: return emptyList()
            if (row.isEmpty()) return emptyList()
            val currentSeq = seq
            return row.entries
                .filter { accept(it.key) && it.key !in demoted }
                .sortedWith(
                    compareByDescending<Map.Entry<String, EntryStat>> { rankScore(it.value, currentSeq) }
                        .thenBy { it.key },
                )
                .take(limit)
                .map { (text, stat) -> toScoredNext(text, stat, currentSeq) }
        }
    }

    private fun toScoredNext(
        text: String,
        stat: EntryStat,
        currentSeq: Long,
    ): ScoredNext {
        val eff = effectiveCount(stat, currentSeq)
        val conf = (eff / (eff + CONFIDENCE_PRIOR)).coerceIn(MIN_CONFIDENCE, 1.0)
        return ScoredNext(
            text = text,
            count = stat.count,
            confidence = conf,
            rankScore = rankScore(stat, currentSeq),
        )
    }

    /**
     * 衰减有效频次：近期窗口（最近 16 次上屏内）保持原始 count，同频排序稳定不抖动；
     * 超出新鲜窗口后随长周期半衰（每 400 次上屏减半），让刚养成的新习惯自然超过陈旧老习惯。
     */
    private fun effectiveCount(
        stat: EntryStat,
        currentSeq: Long,
    ): Double {
        if (stat.lastSeq <= 0L) return stat.count.toDouble()
        val age = (currentSeq - stat.lastSeq).coerceAtLeast(0L)
        val effectiveAge = (age - RECENCY_FRESH_WINDOW).coerceAtLeast(0L)
        if (effectiveAge <= 0L) return stat.count.toDouble()
        val decay = 1.0 / (1.0 + effectiveAge.toDouble() / COUNT_DECAY_HALF_LIFE)
        return (stat.count.toDouble() * decay).coerceAtLeast(0.5)
    }

    /** 衰减有效频次 + 近期加分 */
    private fun rankScore(
        stat: EntryStat,
        currentSeq: Long,
    ): Double {
        if (stat.lastSeq <= 0L) return stat.count.toDouble()
        val age = (currentSeq - stat.lastSeq).coerceAtLeast(0L)
        val effectiveAge = (age - RECENCY_FRESH_WINDOW).coerceAtLeast(0L)
        val recency = RECENCY_BONUS / (1.0 + effectiveAge / RECENCY_HALF_LIFE)
        return effectiveCount(stat, currentSeq) + recency
    }

    /** 现在一共记了多少对（测试与设置页读数用） */
    val pairCount: Int
        get() = synchronized(lock) { ensureLoaded(); totalPairs }

    /** 现在一共记了多少条三元组 */
    val trigramCount: Int
        get() = synchronized(lock) { ensureLoaded(); totalTrigrams }

    /** 现在一共多少个不同的 prev（测试与设置页读数用） */
    val prevCount: Int
        get() = synchronized(lock) { ensureLoaded(); table.size }

    // ---- 落盘 ----

    private data class Snapshot(
        val generation: Long,
        val seq: Long,
        val pairs: List<Pair<String, Map<String, Triple<Int, Long, Long>>>>,
        val trigrams: List<Pair<String, Map<String, Pair<Int, Long>>>>,
        val tombstones: Map<String, Long>,
        val demoted: Map<String, Long>,
    )

    /** 供后台 IO 线程预热读盘，把首次 JSON 解析尽量移出主线程 */
    fun preload() {
        synchronized(lock) { ensureLoaded() }
    }

    /** 导出稳定词对（默认 count >= 2，过滤单次偶发隐私输入，并保留真实 updatedMs）与墓碑快照 */
    fun exportStable(minCount: Int = 2): List<BigramExport> {
        synchronized(lock) {
            ensureLoaded()
            val out = ArrayList<BigramExport>()
            table.forEach { (prev, row) ->
                row.forEach { (next, stat) ->
                    if (stat.count >= minCount) out += BigramExport(prev, next, stat.count, stat.updatedMs)
                }
            }
            return out
        }
    }

    /**
     * 词库管理「联想词库」页用：按频次降序枚举全部已学习词对（含符号搭配，不含三元组）。
     * 同频按 前词 / 联想词 字典序稳定排序；limit 用于界面分页上限。
     */
    fun allPairs(limit: Int = Int.MAX_VALUE): List<BigramExport> {
        if (limit <= 0) return emptyList()
        synchronized(lock) {
            ensureLoaded()
            val out = ArrayList<BigramExport>(totalPairs)
            table.forEach { (prev, row) ->
                row.forEach { (next, stat) -> out += BigramExport(prev, next, stat.count) }
            }
            return out
                .sortedWith(
                    compareByDescending<BigramExport> { it.count }
                        .thenBy { it.prev }
                        .thenBy { it.next },
                )
                .take(limit)
        }
    }

    fun tombstonesSnapshot(): Map<String, Long> =
        synchronized(lock) {
            ensureLoaded()
            HashMap(tombstones)
        }

    /**
     * 合入远端稳定词对与墓碑：按 (prev,next) 取 max(count)；墓碑更新的词对不拉回。
     * 返回是否有本地变化。
     */
    fun mergeSynced(
        pairs: List<BigramExport>,
        remoteTombstones: Map<String, Long>,
        minCount: Int = 2,
        tombstoneTtlMs: Long = 30L * 24 * 3600 * 1000,
    ): Boolean {
        var changed = false
        val now = System.currentTimeMillis()
        synchronized(lock) {
            ensureLoaded()
            // 吸收墓碑
            for ((key, ts) in remoteTombstones) {
                if (now - ts > tombstoneTtlMs) continue
                val sep = key.indexOf('\u0001')
                if (sep <= 0 || sep >= key.length - 1) continue
                val prev = LearnableWord.normalize(key.substring(0, sep)) ?: continue
                val next = LearnableWord.normalize(key.substring(sep + 1)) ?: continue
                val normKey = pairKey(prev, next)
                val localTs = tombstones[normKey]
                if (localTs == null || ts > localTs) {
                    tombstones[normKey] = ts
                    changed = true
                }
                // 本地若还有这条且远端墓碑晚于本地最后一次上屏时刻，才删除（修复原 ts(ms) 与 lastSeq 错位比较 bug）
                val row = table[prev]
                val localStat = row?.get(next)
                if (row != null && localStat != null && ts >= localStat.updatedMs) {
                    row.remove(next)
                    totalPairs--
                    if (row.isEmpty()) table.remove(prev)
                    changed = true
                }
            }
            for (item in pairs) {
                if (item.count < minCount) continue
                val prev = LearnableWord.normalize(item.prev) ?: continue
                val next = LearnableWord.normalize(item.next) ?: continue
                val key = pairKey(prev, next)
                val tomb = tombstones[key]
                if (tomb != null && now - tomb <= tombstoneTtlMs) continue
                val row = table.getOrPut(prev) { LinkedHashMap() }
                val existing = row[next]
                if (existing == null) {
                    if (row.size >= maxNextPerPrev) dropWeakestPair(row)
                    row[next] = EntryStat(item.count, ++seq, now)
                    totalPairs++
                    changed = true
                } else if (item.count > existing.count) {
                    existing.count = item.count
                    existing.lastSeq = ++seq
                    existing.updatedMs = now
                    changed = true
                }
            }
            if (changed) dirty = true
        }
        if (changed) scheduleFlush()
        return changed
    }

    private fun pairKey(prev: String, next: String): String = "$prev\u0001$next"

    /**
     * 把内存里的计数写进文件（超过上限时先淘汰）。
     *
     * 平时由 1.2 秒的节流任务调，测试与 `onDestroy` 直接调。
     */
    fun flush() {
        val snapshot: Snapshot
        synchronized(lock) {
            ensureLoaded()
            trimLocked()
            trimTrigramsLocked()
            if (!dirty) return
            dirty = false
            snapshot =
                Snapshot(
                    generation = ++generation,
                    seq = seq,
                    pairs =
                        table.map { (prev, row) ->
                            prev to row.mapValues { (_, st) -> Triple(st.count, st.lastSeq, st.updatedMs) }
                        },
                    trigrams =
                        trigrams.map { (key, row) ->
                            key to row.mapValues { (_, st) -> st.count to st.lastSeq }
                        },
                    tombstones = HashMap(tombstones),
                    demoted = LinkedHashMap(demoted),
                )
        }
        writeSnapshot(snapshot)
    }

    /** 服务销毁时调：最后一次落盘 + 停掉后台线程 */
    fun close() {
        synchronized(lock) {
            closed = true
            flushScheduled = false
        }
        flush()
        flusher.shutdown()
        runCatching { flusher.awaitTermination(2, TimeUnit.SECONDS) }
    }

    private fun scheduleFlush() {
        synchronized(lock) {
            if (closed || flushScheduled) return
            flushScheduled = true
        }
        runCatching {
            flusher.schedule(
                {
                    synchronized(lock) { flushScheduled = false }
                    flush()
                },
                flushDelayMs,
                TimeUnit.MILLISECONDS,
            )
        }.onFailure { synchronized(lock) { flushScheduled = false } }
    }

    private fun writeSnapshot(snapshot: Snapshot) {
        synchronized(writeLock) {
            if (snapshot.generation < lastWrittenGeneration) return
            val text = StringBuilder(128 + (snapshot.pairs.size + snapshot.trigrams.size) * 64)
            text.append("{\"version\":2,\"seq\":").append(snapshot.seq)
            text.append(",\"pairs\":{")
            appendPairMap(text, snapshot.pairs) { it.first.toLong() }
            text.append("},\"pairSeq\":{")
            appendPairMap(text, snapshot.pairs) { it.second }
            text.append("},\"pairUpdated\":{")
            appendPairMap(text, snapshot.pairs) { it.third }
            text.append("},\"trigrams\":{")
            appendMap(text, snapshot.trigrams) { it.first.toLong() }
            text.append("},\"trigramSeq\":{")
            appendMap(text, snapshot.trigrams) { it.second }
            text.append("},\"tombstones\":{")
            var firstTomb = true
            snapshot.tombstones.forEach { (key, ts) ->
                if (!firstTomb) text.append(',')
                firstTomb = false
                text.append('"').append(escape(key)).append("\":").append(ts)
            }
            text.append("},\"demoted\":{")
            var firstDemoted = true
            snapshot.demoted.forEach { (word, ts) ->
                if (!firstDemoted) text.append(',')
                firstDemoted = false
                text.append('"').append(escape(word)).append("\":").append(ts)
            }
            text.append("}}")
            val ok = runCatching { writeAtomically(text.toString()) }.isSuccess
            if (ok) {
                lastWrittenGeneration = snapshot.generation
            } else {
                synchronized(lock) { dirty = true }
            }
        }
    }

    private fun appendPairMap(
        out: StringBuilder,
        entries: List<Pair<String, Map<String, Triple<Int, Long, Long>>>>,
        pick: (Triple<Int, Long, Long>) -> Long,
    ) {
        entries.forEachIndexed { index, (prev, row) ->
            if (index > 0) out.append(',')
            out.append('"').append(escape(prev)).append("\":{")
            var first = true
            row.forEach { (next, triple) ->
                if (!first) out.append(',')
                first = false
                out.append('"').append(escape(next)).append("\":").append(pick(triple))
            }
            out.append('}')
        }
    }

    private fun appendMap(
        out: StringBuilder,
        entries: List<Pair<String, Map<String, Pair<Int, Long>>>>,
        pick: (Pair<Int, Long>) -> Long,
    ) {
        entries.forEachIndexed { index, (prev, row) ->
            if (index > 0) out.append(',')
            out.append('"').append(escape(prev)).append("\":{")
            var first = true
            row.forEach { (next, pair) ->
                if (!first) out.append(',')
                first = false
                out.append('"').append(escape(next)).append("\":").append(pick(pair))
            }
            out.append('}')
        }
    }

    /** 写 `.tmp` → `rename`。rename 到已存在的目标在 POSIX 上是原子的覆盖。 */
    private fun writeAtomically(text: String) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory) parent.mkdirs()
        val tmp = File(parent, file.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (tmp.renameTo(file)) return
        // 少数文件系统 rename 到已存在文件会失败：先删再改名，仍然只暴露一份完整文件
        if (file.exists() && !file.delete()) error("cannot replace ${file.absolutePath}")
        if (!tmp.renameTo(file)) {
            tmp.delete()
            error("cannot rename ${tmp.absolutePath} -> ${file.absolutePath}")
        }
    }

    // ---- 淘汰 ----

    /** 锁内：超过阈值才动手（5% 余量，避免每加一对就排序一次） */
    private fun trimLocked() {
        if (table.size > maxPrev + maxPrev / 20) trimPrevLocked()
        if (totalPairs > maxPairs + maxPairs / 20) trimPairsLocked()
    }

    /** 丢「总出现次数最少」的 prev（连同它名下的对） */
    private fun trimPrevLocked() {
        val totals = HashMap<String, Int>(table.size)
        table.forEach { (prev, row) -> totals[prev] = row.values.sumOf { it.count } }
        val keep =
            totals.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .take(maxPrev)
                .mapTo(HashSet()) { it.key }
        val iterator = table.keys.iterator()
        while (iterator.hasNext()) {
            val prev = iterator.next()
            if (prev in keep) continue
            totalPairs -= table[prev]?.size ?: 0
            iterator.remove()
        }
    }

    /** 全表按「频次 + 近因」留前 [maxPairs] 对 */
    private fun trimPairsLocked() {
        if (totalPairs <= maxPairs) return
        data class Entry(
            val prev: String,
            val next: String,
            val stat: EntryStat,
            val score: Double,
        )
        val currentSeq = seq
        val all = ArrayList<Entry>(totalPairs)
        table.forEach { (prev, row) ->
            row.forEach { (next, stat) -> all += Entry(prev, next, stat, rankScore(stat, currentSeq)) }
        }
        all.sortWith(compareByDescending<Entry> { it.score }.thenBy { it.prev }.thenBy { it.next })
        val kept = all.subList(0, maxPairs)
        table.clear()
        totalPairs = 0
        for (entry in kept) {
            val row = table.getOrPut(entry.prev) { LinkedHashMap() }
            row[entry.next] = entry.stat
            totalPairs++
        }
    }

    private fun trimTrigramsLocked() {
        if (trigrams.size <= MAX_TRIGRAM_KEYS && totalTrigrams <= MAX_TRIGRAMS) return
        data class Entry(
            val key: String,
            val next: String,
            val stat: EntryStat,
            val score: Double,
        )
        val currentSeq = seq
        val all = ArrayList<Entry>(totalTrigrams)
        trigrams.forEach { (key, row) ->
            row.forEach { (next, stat) -> all += Entry(key, next, stat, rankScore(stat, currentSeq)) }
        }
        all.sortWith(compareByDescending<Entry> { it.score }.thenBy { it.key }.thenBy { it.next })
        val kept = all.take(MAX_TRIGRAMS)
        trigrams.clear()
        totalTrigrams = 0
        for (entry in kept) {
            if (trigrams.size >= MAX_TRIGRAM_KEYS && entry.key !in trigrams) continue
            val row = trigrams.getOrPut(entry.key) { LinkedHashMap() }
            row[entry.next] = entry.stat
            totalTrigrams++
        }
    }

    /** 同一个 prev 名下超员：优先丢频次最低且最久未用的那条 */
    private fun dropWeakestPair(row: LinkedHashMap<String, EntryStat>) {
        val weakest =
            row.entries
                .minWithOrNull(
                    compareBy<Map.Entry<String, EntryStat>> { it.value.count }
                        .thenBy { it.value.lastSeq }
                        .thenByDescending { it.key },
                ) ?: return
        row.remove(weakest.key)
        totalPairs--
    }

    private fun dropWeakestTrigram(row: LinkedHashMap<String, EntryStat>) {
        val weakest =
            row.entries
                .minWithOrNull(
                    compareBy<Map.Entry<String, EntryStat>> { it.value.count }
                        .thenBy { it.value.lastSeq }
                        .thenByDescending { it.key },
                ) ?: return
        row.remove(weakest.key)
        totalTrigrams--
    }

    // ---- 读盘 ----

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        if (!file.isFile || file.length() == 0L) return
        val root = runCatching { MiniJson.parse(file.readText(Charsets.UTF_8)) as? Map<*, *> }.getOrNull() ?: return
        val loadedSeq = (root["seq"] as? Double)?.toLong()?.coerceAtLeast(0L) ?: 0L
        var maxSeenSeq = loadedSeq
        val pairs = readCountMap(root["pairs"])
        val pairSeqs = readSeqMap(root["pairSeq"])
        val pairUpdated = readSeqMap(root["pairUpdated"])
        for ((prev, row) in pairs) {
            val p = LearnableWord.normalize(prev) ?: continue
            val existing = table[p]
            val target = existing ?: LinkedHashMap()
            val prevSize = target.size
            val seqRow = pairSeqs[prev]
            val updatedRow = pairUpdated[prev]
            for ((next, count) in row) {
                val n = LearnableWord.normalize(next) ?: next.trim().takeIf { SymbolRules.isSymbol(it) } ?: continue
                if (count > 0 && (n in target || target.size < maxNextPerPrev)) {
                    val stSeq = seqRow?.get(next) ?: 0L
                    val stUpdated = updatedRow?.get(next) ?: 0L
                    if (stSeq > maxSeenSeq) maxSeenSeq = stSeq
                    val old = target[n]
                    if (old == null || count > old.count) {
                        target[n] = EntryStat(count, stSeq, stUpdated)
                    }
                }
            }
            if (target.isEmpty() || (existing == null && table.size >= maxPrev * 2)) continue
            if (existing == null) table[p] = target
            totalPairs += target.size - prevSize
        }

        val triCounts = readCountMap(root["trigrams"])
        val triSeqs = readSeqMap(root["trigramSeq"])
        for ((key, row) in triCounts) {
            val sep = key.indexOf(TRIGRAM_SEP)
            if (sep <= 0 || sep == key.length - 1) continue
            val p1 = ChineseWord.normalize(key.substring(0, sep)) ?: continue
            val p2 = ChineseWord.normalize(key.substring(sep + 1)) ?: continue
            val normKey = trigramKey(p1, p2)
            val existing = trigrams[normKey]
            val target = existing ?: LinkedHashMap()
            val prevSize = target.size
            val seqRow = triSeqs[key]
            for ((next, count) in row) {
                val n = ChineseWord.normalize(next) ?: continue
                if (count > 0 && (n in target || target.size < MAX_NEXT_PER_TRIGRAM)) {
                    val stSeq = seqRow?.get(next) ?: 0L
                    if (stSeq > maxSeenSeq) maxSeenSeq = stSeq
                    val old = target[n]
                    if (old == null || count > old.count) {
                        target[n] = EntryStat(count, stSeq)
                    }
                }
            }
            if (target.isEmpty() || (existing == null && trigrams.size >= MAX_TRIGRAM_KEYS * 2)) continue
            if (existing == null) trigrams[normKey] = target
            totalTrigrams += target.size - prevSize
        }
        (root["tombstones"] as? Map<*, *>)?.forEach { (key, value) ->
            if (key is String && value is Double && value > 0) tombstones[key] = value.toLong()
        }
        (root["demoted"] as? Map<*, *>)?.forEach { (word, value) ->
            if (word is String && value is Double && value > 0) {
                val w = normalizeDemoteKey(word)
                if (w != null) demoted[w] = value.toLong()
            }
        }
        while (demoted.size > MAX_DEMOTED) {
            val eldest = demoted.keys.firstOrNull() ?: break
            demoted.remove(eldest)
        }
        seq = maxSeenSeq
        trimLocked()
        trimTrigramsLocked()
    }

    private fun readCountMap(raw: Any?): Map<String, Map<String, Int>> {
        val pairs = raw as? Map<*, *> ?: return emptyMap()
        val result = LinkedHashMap<String, Map<String, Int>>(pairs.size)
        pairs.forEach { (prev, row) ->
            if (prev is String && row is Map<*, *>) {
                val counts = LinkedHashMap<String, Int>(row.size)
                row.forEach { (next, value) ->
                    if (next is String && value is Double && value > 0) counts[next] = value.toInt()
                }
                if (counts.isNotEmpty()) result[prev] = counts
            }
        }
        return result
    }

    private fun readSeqMap(raw: Any?): Map<String, Map<String, Long>> {
        val pairs = raw as? Map<*, *> ?: return emptyMap()
        val result = LinkedHashMap<String, Map<String, Long>>(pairs.size)
        pairs.forEach { (prev, row) ->
            if (prev is String && row is Map<*, *>) {
                val seqs = LinkedHashMap<String, Long>(row.size)
                row.forEach { (next, value) ->
                    if (next is String && value is Double && value > 0) seqs[next] = value.toLong()
                }
                if (seqs.isNotEmpty()) result[prev] = seqs
            }
        }
        return result
    }

    private fun trigramKey(
        p1: String,
        p2: String,
    ): String = "$p1$TRIGRAM_SEP$p2"

    companion object {
        /** `filesDir` 下的文件名 */
        const val FILE_NAME = "context_bigram.json"

        const val MAX_PAIRS = 20_000
        const val MAX_PREV = 5_000
        const val MAX_NEXT_PER_PREV = 64

        const val MAX_TRIGRAMS = 8_000
        const val MAX_TRIGRAM_KEYS = 3_000
        const val MAX_NEXT_PER_TRIGRAM = 24
        private const val TRIGRAM_SEP = '\u0001'

        /** 持久化屏蔽/降权词上限 */
        const val MAX_DEMOTED = 200

        /** 近因最大加分（< 1.0，避免单次噪声压过老高频，但同频与相近频次下新词迅速胜出） */
        private const val RECENCY_BONUS = 0.85

        /** 近因新鲜窗口（最近 16 次上屏视为同等新鲜，同频排序稳定） */
        private const val RECENCY_FRESH_WINDOW = 16L

        /** 近因半衰窗口（上屏次数） */
        private const val RECENCY_HALF_LIFE = 25.0

        /** 长周期频次半衰窗口（每 400 次上屏衰减一半，避免陈旧习惯永久压死新习惯） */
        private const val COUNT_DECAY_HALF_LIFE = 400.0

        /** 置信度贝叶斯平滑先验：count=1 → ~0.53，count=2 → ~0.69，count=5 → ~0.85 */
        private const val CONFIDENCE_PRIOR = 0.9
        private const val MIN_CONFIDENCE = 0.35

        /** 默认给几条（候选栏最多塞 3 条本地预测，再多就把静态词库挤没了） */
        const val DEFAULT_LIMIT = 3

        /** 默认给几条符号：两个（`！，`）就是完整收尾，再多是噪音 */
        const val DEFAULT_SYMBOL_LIMIT = 2

        /** 写入节流：上屏后 1.2 秒没有新的上屏才落盘 */
        const val FLUSH_DELAY_MS = 1_200L
    }
}

/** 携带真实频次与校准置信度的联想查询结果 */
data class ScoredNext(
    val text: String,
    val count: Int,
    val confidence: Double,
    val rankScore: Double,
)

/** 同步导出的单条稳定词对 */
data class BigramExport(
    val prev: String,
    val next: String,
    val count: Int,
    val updatedAtMs: Long = 0L,
)

// ---- 最小 JSON 读写（只服务本文件：`{"version":1,"pairs":{"词":{"词":次数}}}`） ----

private fun escape(text: String): String {
    val out = StringBuilder(text.length + 8)
    text.forEach { ch ->
        when {
            ch == '"' -> out.append("\\\"")
            ch == '\\' -> out.append("\\\\")
            ch == '\n' -> out.append("\\n")
            ch == '\r' -> out.append("\\r")
            ch == '\t' -> out.append("\\t")
            ch < ' ' -> out.append("\\u").append(Integer.toHexString(ch.code).padStart(4, '0'))
            else -> out.append(ch)
        }
    }
    return out.toString()
}

/**
 * 极简 JSON 解析：对象 / 字符串 / 数字。
 *
 * 为什么不用 `org.json`：它在 Android 单测里是 stub（方法一调就抛），
 * 这份存储必须能在 JVM 上直接用真文件跑测试。
 */
internal object MiniJson {
    fun parse(text: String): Any? {
        val cursor = Cursor(text)
        val value = cursor.value()
        cursor.skipSpace()
        return value
    }

    private class Cursor(
        private val text: String,
    ) {
        private var index = 0

        fun skipSpace() {
            while (index < text.length && text[index].isWhitespace()) index++
        }

        fun value(): Any? {
            skipSpace()
            if (index >= text.length) error("unexpected end")
            return when (text[index]) {
                '{' -> obj()
                '"' -> str()
                else -> num()
            }
        }

        private fun obj(): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipSpace()
            if (peek() == '}') {
                index++
                return map
            }
            while (true) {
                skipSpace()
                val key = str()
                skipSpace()
                expect(':')
                map[key] = value()
                skipSpace()
                when (next()) {
                    ',' -> Unit
                    '}' -> return map
                    else -> error("bad object at $index")
                }
            }
        }

        private fun str(): String {
            expect('"')
            val out = StringBuilder()
            while (index < text.length) {
                when (val ch = text[index++]) {
                    '"' -> return out.toString()
                    '\\' -> out.append(escaped())
                    else -> out.append(ch)
                }
            }
            error("unterminated string")
        }

        private fun escaped(): Char {
            if (index >= text.length) error("unterminated escape")
            return when (val ch = text[index++]) {
                '"' -> '"'
                '\\' -> '\\'
                '/' -> '/'
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    if (index + 4 > text.length) error("bad unicode escape")
                    val code = text.substring(index, index + 4).toInt(16)
                    index += 4
                    code.toChar()
                }
                else -> error("bad escape \\$ch")
            }
        }

        private fun num(): Double {
            val start = index
            while (index < text.length && (text[index].isDigit() || text[index] in "-+.eE")) index++
            if (start == index) error("unexpected '${text[index]}' at $index")
            return text.substring(start, index).toDouble()
        }

        private fun peek(): Char {
            if (index >= text.length) error("unexpected end at $index")
            return text[index]
        }

        private fun next(): Char {
            if (index >= text.length) error("unexpected end at $index")
            return text[index++]
        }

        private fun expect(ch: Char) {
            skipSpace()
            if (index >= text.length || text[index] != ch) error("expected '$ch' at $index")
            index++
        }
    }
}
