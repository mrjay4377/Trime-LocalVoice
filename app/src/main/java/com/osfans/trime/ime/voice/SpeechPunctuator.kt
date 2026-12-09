/*
 * 语音识别结果的「句末补标点」。
 *
 * 语义移植自 Xime（github.com/ximeiorg/Xime）的 VoiceRecognitionHandler.kt：
 * addPunctuation / heuristicPunctuation / heuristicLatinPunctuation。
 * 只移植纯文本启发式；Xime 的 normalizeAsrText 角色由本支 SpeechTextCleaner 承担，
 * 所以这里假定输入已经过 clean() 规整，不再重复做空格与全半角处理。
 *
 * 背景：流式模型（X-ASR 480ms / Paraformer / Zipformer 等）词表没有标点 token，
 * 识别结果全是裸文字。本层在定稿时按语义补一个句末标点（中文 ？/。/，英文 ?/.），
 * 不换模型、不加引擎、不联网。句中逗号不会凭空生成，末尾已有标点不重复追加。
 *
 * 上游项目与许可证见 https://github.com/ximeiorg/Xime 。
 */
package com.osfans.trime.ime.voice

object SpeechPunctuator {
    /** 汉字（基本区/扩展 A/兼容区）与日文假名：判定中文语境用。 */
    private val cjkChar = Regex("[\\u3400-\\u4dbf\\u4e00-\\u9fff\\uf900-\\ufaff\\u3040-\\u309f\\u30a0-\\u30ff]")

    private val latinQuestionStarters = setOf(
        "what", "why", "how", "who", "whom", "whose", "where", "when", "which",
        "do", "does", "did", "is", "are", "was", "were", "am",
        "can", "could", "will", "would", "shall", "should", "may", "might",
        "have", "has", "had",
    )

    /**
     * 定稿文本末尾补标点。输入应已由 [SpeechTextCleaner.clean] 规整过。
     * 末尾已有任何句读（中文或英文）时原样返回，避免「。。」。
     */
    fun appendEndMark(text: String): String {
        if (text.isEmpty()) return text
        val last = text.last()

        if (cjkChar.containsMatchIn(text)) {
            if (last in "。！？；：，、,.!?;:") return text
            return text + heuristicChinese(text)
        }

        // 纯拉丁语境：模型若吐出中文标点则转成半角；已有英文标点不重复追加。
        if (last in "。！？，；：") {
            return text.dropLast(1) + when (last) {
                '。' -> "."
                '！' -> "!"
                '？' -> "?"
                '，' -> ","
                '；' -> ";"
                else -> ":"
            }
        }
        if (last in ",.!?;:") return text
        return text + heuristicLatin(text)
    }

    /** 中文：疑问词 → ？；短句 → ，；其余 → 。 */
    private fun heuristicChinese(text: String): String = when {
        text.any { it in "吗呢么吧" } ||
            text.contains("什么") || text.contains("怎么") ||
            text.contains("为什么") || text.contains("如何") || text.contains("哪") -> "？"
        text.length < 4 -> "，"
        else -> "。"
    }

    /** 英文：首词是疑问词 → ?，否则 . */
    private fun heuristicLatin(text: String): String {
        val firstWord = text.trimStart()
            .substringBefore(' ')
            .trim('"', '\'', '(', '[')
            .lowercase()
        return if (firstWord in latinQuestionStarters) "?" else "."
    }
}
