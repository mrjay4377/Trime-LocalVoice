/*
 * SPDX-FileCopyrightText: 2026 Wanwen IME
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.candidates.rerank

/**
 * 「这个词后面一般跟什么标点」的静态先验。
 *
 * 为什么需要它：本机词对只能学到「用户自己打过的」，冷启动时一句话都没学，联想就只剩
 * 下一词（而且用户没打过时连下一词也没有）。标点不一样——「你好」后面是「！」这件事
 * 与这个人打过什么无关，写死就有效，而且**零延迟、零流量、可单测**。
 *
 * ## 只认全角中文标点
 *
 * [SYMBOLS] 是唯一白名单：ASCII（`,` `.` `!`）与 emoji 一律不算。理由有两条——
 * 1. 中文输入法上屏的标点本来就该是全角，候选里混进半角是错字；
 * 2. 符号要进同一张词对表学习（[LocalBigramStore.recordSymbol]），判据必须唯一，
 *    否则「，」与「,」会被当成两个不同的 next，学出来的次数各算一半。
 *
 * ## 匹配优先级（[predict]）
 *
 * 1. **整词命中**（[EXACT]）：词本身就是规则里的那个词，例如「谢谢」「大家好」；
 * 2. **后缀命中**：以「吗 / 呢」结尾的一律当疑问句——这两条覆盖不了的长度也能吃到；
 * 3. **前缀命中**（[PREFIXES]，长前缀先比）：例如「祝你生日快乐」「恭喜发财」「老师你好」；
 * 4. 都不中 → **空表**。不写「所有词后面都加 ！」那种默认：那等于给每个词都编一个
 *    不存在的规律，候选栏会一直挂着一条没用的「！」。
 *
 * 整词优先于前缀，是为了让「大家好」（问候 → `！`）不被前缀「大家」（称呼 → `，`）抢走。
 */
object SymbolRules {
    /** 白名单：全角中文标点。顺序无关，只做包含判断 */
    private const val SYMBOLS = "，。！？、：；…“”‘’（）【】《》—～·"

    /** 一个词最多给几条符号（两个已经是「！，」这种完整收尾，再多就是噪音） */
    const val MAX_SYMBOLS = 2

    private const val BANG = "！"
    private const val COMMA = "，"
    private const val QUESTION = "？"
    private const val DUN = "、"
    private const val COLON = "："

    /** 问候 / 告别：一句话说完，感叹号收，稍缓的用逗号 */
    private val GREETING = listOf(BANG, COMMA)

    /** 感谢：同上——「谢谢！」「谢谢，」 */
    private val THANKS = listOf(BANG, COMMA)

    /** 道歉：先说事再表态，逗号起头更像话（「对不起，我迟到了」） */
    private val APOLOGY = listOf(COMMA, BANG)

    /** 疑问：问号在前 */
    private val QUESTION_MARKS = listOf(QUESTION, BANG)

    /** 祝贺 / 打气：感叹号 */
    private val CHEER = listOf(BANG, COMMA)

    /** 列举：顿号 → 冒号 → 逗号 */
    private val LISTING = listOf(DUN, COLON, COMMA)

    /** 称呼：后面跟的是话，逗号或冒号（「各位：」多用于书面） */
    private val ADDRESS = listOf(COMMA, COLON)

    /** 语气停顿 / 回应：句中转折或简短确认，逗号优先 */
    private val PAUSE = listOf(COMMA, "。")

    /** 整词 → 符号（先比这张表） */
    private val EXACT: Map<String, List<String>> =
        buildMap {
            // 问候 / 告别
            listOf("你好", "您好", "大家好", "早上好", "晚上好", "晚安", "再见").forEach { put(it, GREETING) }
            // 感谢
            listOf("谢谢", "多谢", "感谢", "辛苦了").forEach { put(it, THANKS) }
            // 道歉
            listOf("对不起", "抱歉", "不好意思").forEach { put(it, APOLOGY) }
            // 疑问
            listOf("什么", "为什么", "怎么", "怎么样", "哪里", "哪儿", "谁", "什么时候", "多少")
                .forEach { put(it, QUESTION_MARKS) }
            // 「吧」不是一律问句：单独「走吧 / 好吧」是收尾，「是吧 / 对吧」才是问句
            listOf("是吧", "对吧", "好吗", "行吗", "可以吗").forEach { put(it, QUESTION_MARKS) }
            listOf("走吧", "去吧", "来吧", "好吧").forEach { put(it, CHEER) }
            // 祝贺 / 打气
            listOf("祝", "恭喜", "生日快乐", "新年快乐", "加油").forEach { put(it, CHEER) }
            // 列举
            listOf("第一", "第二", "首先", "其次", "最后", "比如", "例如").forEach { put(it, LISTING) }
            // 称呼
            listOf("各位", "大家", "老师", "亲").forEach { put(it, ADDRESS) }
            // 高频回应与话语连接词（克制收口，只给高确定性停顿标点）
            listOf("好的", "收到", "明白", "知道了", "没问题", "没事", "没关系").forEach { put(it, PAUSE) }
            listOf("但是", "不过", "所以", "因为", "如果", "虽然", "而且", "另外", "其实", "对了", "请问")
                .forEach { put(it, listOf(COMMA)) }
            listOf("哈哈", "哈哈哈").forEach { put(it, GREETING) }
        }

    /** 后缀 → 符号：疑问语气词结尾一律当问句（「你去吗」「在呢」）；「吧」见 EXACT */
    private val SUFFIXES: List<Pair<String, List<String>>> =
        listOf("吗" to QUESTION_MARKS, "呢" to QUESTION_MARKS)

    /**
     * 前缀 → 符号，**长的排前面**（「怎么样」不能被「怎么」先吃掉，结果虽然一样，规则要可读）。
     *
     * 「亲」故意不在这里：`亲切` / `亲自` / `亲戚` 都是普通词，只有单独一个「亲」才当称呼
     * （已在 [EXACT] 里）。同理「第一」不当前缀——`第一次` 后面不该跟顿号。
     */
    private val PREFIXES: List<Pair<String, List<String>>> =
        listOf(
            "怎么样" to QUESTION_MARKS,
            "为什么" to QUESTION_MARKS,
            "什么" to QUESTION_MARKS,
            "怎么" to QUESTION_MARKS,
            "哪里" to QUESTION_MARKS,
            "哪儿" to QUESTION_MARKS,
            "多少" to QUESTION_MARKS,
            "谁" to QUESTION_MARKS,
            "恭喜" to CHEER,
            "祝" to CHEER,
            "各位" to ADDRESS,
            "大家" to ADDRESS,
            "老师" to ADDRESS,
        )

    /** 是不是一个（中文）符号：非空、1–2 个字符、每个字符都在白名单里 */
    fun isSymbol(text: String?): Boolean {
        val value = text?.trim().orEmpty()
        if (value.isEmpty() || value.length > 2) return false
        return value.all { it in SYMBOLS }
    }

    /**
     * [word] 后面最可能的至多 [limit] 个符号，顺序即优先级。
     *
     * 没有任何规则命中 → 空表（**不猜**：宁可不给，也不给一条用不上的符号）。
     */
    fun predict(
        word: String?,
        limit: Int = MAX_SYMBOLS,
    ): List<String> {
        val value = word?.trim().orEmpty()
        if (value.isEmpty() || limit <= 0) return emptyList()
        val rule =
            EXACT[value]
                ?: SUFFIXES.firstOrNull { value.endsWith(it.first) }?.second
                ?: PREFIXES.firstOrNull { value.startsWith(it.first) }?.second
                ?: return emptyList()
        return rule.take(minOf(limit, rule.size))
    }

    /**
     * 常续写词集合：这类词在口语/打字中后面往往紧接实词续写（如「什么时候」「怎么办」「如果可以」），
     * 标点仅作兜底退让到字词联想之后，避免把问号/逗号硬顶在第 1 格打断输入节奏。
     */
    private val CONTINUATION_WORDS: Set<String> =
        setOf(
            "什么",
            "为什么",
            "怎么",
            "哪里",
            "哪儿",
            "谁",
            "多少",
            "但是",
            "不过",
            "所以",
            "因为",
            "如果",
            "虽然",
            "而且",
            "另外",
            "其实",
            "对了",
            "请问",
            "比如",
            "例如",
            "第一",
            "第二",
            "首先",
            "其次",
            "最后",
        )

    /** 该前词是否属于「常续写词」（true = 静态符号退让到字词联想之后；false = 强句末词优先出符号） */
    fun isContinuationWord(word: String?): Boolean {
        val value = word?.trim().orEmpty()
        if (value.isEmpty()) return false
        return value in CONTINUATION_WORDS
    }

    /** 规则数（诊断 / 单测读数用）：整词 68 + 后缀 2 + 前缀 13 */
    val ruleCount: Int get() = EXACT.size + SUFFIXES.size + PREFIXES.size
}
