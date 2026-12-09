/*
 * 语音识别结果的「标点后处理」。
 *
 * 语义移植自 CyIME（github.com/Cyletix/CyIME）的 SpeechSegmentation.kt：
 * cleanSenseVoiceText / cleanSpeechText / keepSpeechMarks（MIT，Cyletix）。
 * 只取纯文本后处理部分，不引入它的流式断句 / 二次校正架构，也不加标点模型：
 *  - 保留识别模型自带的标点：中文后用全角、英文后用半角；
 *  - 连续标点（含中间空格）合并为最强的一个，重复清理幂等；
 *  - 数字记法（1.5、2.0.1、3:20）、百分号、英文缩写撇号（can't）不受影响；
 *  - 去掉 SenseVoice 在汉字之间插入的 token 空格，英文词间空格保留。
 *
 * 背景：本支原先只去掉 <|...|> 标签，标点全靠模型自带且 SenseVoice 偏弱、token
 * 间常有空格。这一层在识别原文上屏前做一次纯字符串规范化，不联网、不动 native。
 */
package com.osfans.trime.ime.voice

private val richTags = Regex("<\\|[^|]*\\|>")
private val speechPunctuation = Regex("[\\p{P}]")
private val speechWhitespace = Regex("[\\p{Z}\\s]+")

/** 句读标点：中文语境用全角，英文语境在 [keepSpeechMarks] 里换回半角。 */
private val keptMarks = mapOf(
    ',' to '，', '，' to '，', '。' to '。', '.' to '。', '？' to '？', '?' to '？',
    '！' to '！', '!' to '！', '、' to '、', '；' to '；', ';' to '；', '：' to '：', ':' to '：',
)

// 标点先换成私用区占位符，普通清理（标签、空白、数字记法）跑完后再还原。
// 数字之间的 . , : 不占位，交给普通清理按数字记法判断。
private val placeholder =
    keptMarks.values.distinct().withIndex().associate { (i, m) -> m to ('\uE000' + i) }
private val fromPlaceholder = placeholder.entries.associate { (m, p) -> p to m }

/** 标点强度：连续出现时保留最强的那个。 */
private val strength = "、，；：。！？"

object SpeechTextCleaner {
    /**
     * 上屏前调用一次。输入通常是引擎已去掉标签的识别原文；这里再兜底去一次标签无害。
     * 结果对所有引擎生效，流式中间结果与定稿共用，保证预览与上屏一致。
     */
    fun clean(text: String): String {
        if (text.isEmpty()) return text
        val plain = richTags.replace(text, "")
        return keepSpeechMarks(cleanSpeechTextOnly(markPlaceholders(joinCjkTokens(plain))))
    }

    /** 去掉 SenseVoice 之类在汉字之间插入的 token 空格；英文词间空格一律保留。 */
    private fun joinCjkTokens(plain: String): String {
        fun cjk(c: Char) = c in '\u3040'..'\u30ff' || c in '\u3400'..'\u9fff'
        return buildString {
            var i = 0
            while (i < plain.length) {
                val c = plain[i]
                if (!c.isWhitespace()) {
                    append(c)
                    i++
                    continue
                }
                var next = i + 1
                while (next < plain.length && plain[next].isWhitespace()) next++
                val left = lastOrNull()
                val right = plain.getOrNull(next)
                val tokenSpace = left != null && right != null &&
                    (cjk(left) && (cjk(right) || right.isDigit()) || left.isDigit() && cjk(right))
                if (!tokenSpace) append(' ')
                i = next
            }
        }
    }

    private fun markPlaceholders(text: String): String = buildString {
        text.forEachIndexed { i, c ->
            val mark = keptMarks[c]
            val numeric =
                c in ".,:" && text.getOrNull(i - 1)?.isDigit() == true && text.getOrNull(i + 1)?.isDigit() == true
            append(if (mark != null && !numeric) placeholder.getValue(mark) else c)
        }
    }

    /** 占位符还原为真实标点：中文全角、英文半角；数字中性（版本 1.14。保持中文句号）。 */
    private fun keepSpeechMarks(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            val mark = fromPlaceholder[text[i]] ?: run {
                out.append(text[i])
                i++
                continue
            }
            // 连续标点（及其间的空格）压成一个最强的。
            var best: Char = mark
            var j = i + 1
            while (j < text.length && (fromPlaceholder[text[j]] != null || text[j] == ' ')) {
                val next = fromPlaceholder[text[j]]
                if (next != null && strength.indexOf(next) > strength.indexOf(best)) best = next
                j++
            }
            while (out.isNotEmpty() && out.last() == ' ') out.setLength(out.length - 1)
            if (out.isNotEmpty()) {
                val word = out.lastOrNull { !it.isDigit() && it != ' ' && it != '.' }
                if (word != null && word.code < 128 && word.isLetter()) {
                    // 前面的实词是英文：按英文习惯用半角，后面补一个空格。
                    out.append(
                        when (best) {
                            '，', '、' -> ','
                            '。' -> '.'
                            '？' -> '?'
                            '！' -> '!'
                            '；' -> ';'
                            else -> ':'
                        },
                    )
                    if (j < text.length) out.append(' ')
                } else {
                    out.append(best)
                }
            }
            i = j
        }
        return out.toString().trim()
    }

    /** 普通清理：数字/百分号/括号/运算符/英文撇号之外的标点变空格，连续空白压成一个。 */
    private fun cleanSpeechTextOnly(text: String): String {
        val plain = richTags.replace(text, "")
        fun neighbor(from: Int, step: Int): Char? {
            var index = from
            while (index in plain.indices) {
                if (!plain[index].isWhitespace()) return plain[index]
                index += step
            }
            return null
        }
        fun startsNumber(from: Int): Boolean {
            var index = from
            while (index in plain.indices && plain[index].isWhitespace()) index++
            if (plain.getOrNull(index) in listOf('+', '-', '−', '－')) index++
            while (index in plain.indices && plain[index].isWhitespace()) index++
            val first = plain.getOrNull(index)
            return first?.isDigit() == true || first == '(' || first == '（' ||
                (first == '.' && plain.getOrNull(index + 1)?.isDigit() == true)
        }
        return speechWhitespace.replace(
            buildString {
                plain.forEachIndexed { i, c ->
                    if (!speechPunctuation.matches(c.toString())) {
                        append(c)
                        return@forEachIndexed
                    }
                    val before = plain.getOrNull(i - 1)
                    val after = plain.getOrNull(i + 1)
                    val left = neighbor(i - 1, -1)
                    val right = neighbor(i + 1, 1)
                    val numeric = when (c) {
                        '.', '．' ->
                            after?.isDigit() == true &&
                                (before?.isDigit() == true || before == null || before.isWhitespace() || before in "+-−×÷/*=(（")
                        ',' -> before?.isDigit() == true && after?.isDigit() == true
                        '-', '－' -> startsNumber(i + 1)
                        '/', '／', '*', '＊' ->
                            (left?.isDigit() == true || left == ')' || left == '）') && startsNumber(i + 1)
                        ':', '：' -> left?.isDigit() == true && right?.isDigit() == true
                        '%', '％' -> left?.isDigit() == true
                        '(', '（' -> startsNumber(i + 1)
                        ')', '）' ->
                            left?.isDigit() == true || left == '%' || left == '％' || left == ')' || left == '）'
                        // 英文缩写里的撇号是词的一部分（you'd、can't、I'll）。
                        '\'', '’' -> before?.isLetter() == true && after?.isLetter() == true
                        else -> false
                    }
                    append(if (numeric) c else ' ')
                }
            },
            " ",
        ).trim()
    }
}
