/*
 * 本地语音设置：独立 SharedPreferences，不触碰主题与 Rime 数据。
 * 配置结构参考 trime-mie 的 AsrSettings，仅保留离线部分。
 */
package com.osfans.trime.ime.voice

import android.content.Context

object LocalVoiceSettings {
    private const val PREFS_NAME = "local_voice"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 关闭后语音键回退为系统语音输入法。 */
    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean("enabled", true)

    fun setEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("enabled", value).apply()

    /**
     * 长按空格触发语音（默认开）：与主题无关，键盘直接拦截空格长按并转为语音键。
     * 短按空格仍照常上屏，不影响打字；关闭后退回各主题自身的 long_click 映射。
     */
    fun isSpaceVoiceOn(context: Context): Boolean = prefs(context).getBoolean("space_voice", true)

    fun setSpaceVoiceOn(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("space_voice", value).apply()

    /**
     * 长按空格「锁定语音」（默认关）：开启后长按空格开始录音，松手不结束，
     * 检测到连续静音（[spaceVoiceLockSilenceMs]）自动判定说完并上屏，也可再按一次空格主动结束。
     * 仅在 [isSpaceVoiceOn] 开启时生效。
     */
    fun isSpaceVoiceLockOn(context: Context): Boolean =
        prefs(context).getBoolean("space_voice_lock", false)

    fun setSpaceVoiceLockOn(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("space_voice_lock", value).apply()

    /** 锁定语音判定「说完」的静音时长（毫秒）范围与默认值。 */
    const val MIN_LOCK_SILENCE_MS = 800
    const val MAX_LOCK_SILENCE_MS = 5000
    const val DEFAULT_LOCK_SILENCE_MS = 1500

    /** 锁定语音判定「说完」的静音时长（毫秒，默认 1500，范围 800–5000）。 */
    fun spaceVoiceLockSilenceMs(context: Context): Int =
        prefs(context).getInt("space_voice_lock_silence_ms", DEFAULT_LOCK_SILENCE_MS)
            .coerceIn(MIN_LOCK_SILENCE_MS, MAX_LOCK_SILENCE_MS)

    fun setSpaceVoiceLockSilenceMs(context: Context, value: Int) =
        prefs(context).edit()
            .putInt("space_voice_lock_silence_ms", value.coerceIn(MIN_LOCK_SILENCE_MS, MAX_LOCK_SILENCE_MS))
            .apply()

    /**
     * 模型存放位置：true = 优先放在使用者资料夹（需「所有文件访问权限」，native 才能 fopen 读取）；
     * false = 强制应用私有目录。默认开，满足条件时自动生效，未授权或未选资料夹时自动回退私有目录。
     */
    fun useUserDataDir(context: Context): Boolean = prefs(context).getBoolean("use_user_data_dir", true)

    fun setUseUserDataDir(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("use_user_data_dir", value).apply()

    fun vendor(context: Context): String {
        val default = VoiceModels.FAMILIES.first().id
        val saved = prefs(context).getString("vendor", default) ?: default
        return if (VoiceModels.family(saved) == null) default else saved
    }

    fun setVendor(context: Context, value: String) {
        prefs(context).edit().putString("vendor", value).apply()
        notifyConfigChanged()
    }

    /** 选中的可下载模型变体；空串 = 自动扫描 voice 目录（兼容手动放置的模型）。 */
    fun selectedVariant(context: Context, family: String): String =
        prefs(context).getString("loc.$family.variant", "").orEmpty()

    fun setSelectedVariant(context: Context, family: String, value: String) {
        val editor = prefs(context).edit().putString("loc.$family.variant", value)
        // 选中了下载安装的规格模型，就不再沿用手动选中的模型目录，避免两套设置互相打架。
        if (value.isNotBlank()) editor.putString("selected_model_dir", "")
        editor.apply()
        notifyConfigChanged()
    }

    /**
     * 手动放置 / ZIP 导入的模型：用户选中的模型**绝对目录**。
     *
     * 以前只存 `familyId + 目录名`，识别时再拼成 `voice/<family>/<目录名>`；
     * 用户直接把多个引擎的解压包丢进 voice 时，这些目录并不在 `<family>/` 下面，
     * 于是选中项解析失败、回退到自动扫描的第一套模型，表现为「只能识别一个引擎」。
     * 这里直接记住真实路径，VoiceModels.status() 优先按它解析。
     * 空串 = 由下载安装的规格模型 / 自动扫描决定。
     */
    fun selectedModelDir(context: Context): String =
        prefs(context).getString("selected_model_dir", "").orEmpty()

    fun setSelectedModelDir(context: Context, value: String) {
        prefs(context).edit().putString("selected_model_dir", value).apply()
        // 换模型必须让已常驻的 native 识别器失效，否则仍用旧引擎推理。
        notifyConfigChanged()
    }

    /**
     * 键盘「简/繁」键实际切换的 Rime option 名，以及该 option 为 true 时是否输出繁体。
     * 主题与方案的命名经常不一致（主题写 simplification，方案却用 zh_simp / zh_hant），
     * 只有记录键盘按键本身，语音的「跟随输入法简/繁开关」才能真正跟随用户看到的开关。
     */
    fun charsetOption(context: Context): String =
        prefs(context).getString("charset_option", "").orEmpty()

    fun setCharsetOption(context: Context, value: String) =
        prefs(context).edit().putString("charset_option", value).apply()

    fun charsetTraditionalWhenOn(context: Context): Boolean =
        prefs(context).getBoolean("charset_traditional_when_on", false)

    fun setCharsetTraditionalWhenOn(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("charset_traditional_when_on", value).apply()

    /**
     * 省电模式（默认开）：流式推理固定 1 线程、静音 10 秒自动结束录音、
     * 不再为「保存录音」之外的用途缓存整段 PCM。关掉后保持原来的满速行为。
     */
    fun isPowerSave(context: Context): Boolean = prefs(context).getBoolean("power_save", true)

    fun setPowerSave(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("power_save", value).apply()
        // 线程数变化会让识别器缓存指纹失效，必须重建，否则省电开关看起来没生效。
        notifyConfigChanged()
    }

    /**
     * 句末自动补标点（默认开）：流式模型词表普遍没有标点 token，定稿时按语义补一个
     * 句末标点（中文 ？/。/，英文 ?/.）。只补句末、不生成句中逗号；末尾已有标点不重复。
     * 关闭后完全不追加，供自带标点的模型或聊天短句使用。纯文本层，切换不需重建识别器。
     */
    fun isEndPunctuationEnabled(context: Context): Boolean =
        prefs(context).getBoolean("end_punctuation", true)

    fun setEndPunctuationEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("end_punctuation", value).apply()

    /**
     * 神经自动标点（默认关）：用 CT-Transformer 标点模型在定稿时补全句中与句末标点，
     * 比启发式更符合书面表达（能生成句中逗号、按语境选 ？/。）。需先下载标点模型
     * （[PunctuationModels]），模型未就绪时自动回退启发式句末补标点，不影响可用性。
     * 切换只改文本后处理路径，不需重建识别器。
     */
    fun isNeuralPunctuationEnabled(context: Context): Boolean =
        prefs(context).getBoolean("neural_punctuation", false)

    fun setNeuralPunctuationEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("neural_punctuation", value).apply()

    /**
     * 流式 + 后备复核（默认关，只在流式家族生效）：
     * 流式仍逐字预览；松手拿到流式定稿后，再用另一套离线引擎对同一段录音整段复核，
     * 以复核结果作为最终上屏文本（补标点、修正流式词表缺字）。
     * 后备模型缺失、加载/识别失败或超时都会自动保留流式结果，不影响可用性。
     * 开启后本次会话会缓存整段 PCM，直到识别结束才释放。
     */
    fun isStreamBackupEnabled(context: Context): Boolean =
        prefs(context).getBoolean("stream_backup", false)

    fun setStreamBackupEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("stream_backup", value).apply()

    /** 后备引擎家族：auto = 自动选已安装的离线模型（优先 SenseVoice）。 */
    fun streamBackupFamily(context: Context): String {
        val saved = prefs(context).getString("stream_backup_family", "auto") ?: "auto"
        return if (saved == "auto" || VoiceModels.family(saved) != null) saved else "auto"
    }

    fun setStreamBackupFamily(context: Context, value: String) =
        prefs(context).edit()
            .putString("stream_backup_family", if (value == "auto" || VoiceModels.family(value) != null) value else "auto")
            .apply()

    /** 模型下载源：0 = 自动（官方 → 镜像），1 = 官方，2..4 = 镜像。 */
    fun downloadSource(context: Context): Int =
        prefs(context).getInt("download_source", 0).coerceIn(0, ModelCatalog.SOURCES.lastIndex)

    fun setDownloadSource(context: Context, value: Int) =
        prefs(context).edit().putInt("download_source", value.coerceIn(0, ModelCatalog.SOURCES.lastIndex)).apply()

    /**
     * 翻译语言包的下载源：与语音共用同一组档位文案（自动/官方/镜像 1-3），
     * 但键独立，用户在语音页切换源不会影响翻译页。
     */
    fun translationDownloadSource(context: Context): Int =
        prefs(context).getInt("translation_download_source", 0).coerceIn(0, ModelCatalog.SOURCES.lastIndex)

    fun setTranslationDownloadSource(context: Context, value: Int) =
        prefs(context).edit().putInt(
            "translation_download_source",
            value.coerceIn(0, ModelCatalog.SOURCES.lastIndex),
        ).apply()

    fun threads(context: Context, family: String): Int =
        prefs(context).getInt("loc.$family.threads", 2).coerceIn(1, 8)

    fun setThreads(context: Context, family: String, value: Int) {
        prefs(context).edit().putInt("loc.$family.threads", value.coerceIn(1, 8)).apply()
        notifyConfigChanged()
    }

    fun language(context: Context, family: String): String =
        prefs(context).getString("loc.$family.language", "").orEmpty()

    fun setLanguage(context: Context, family: String, value: String) {
        prefs(context).edit().putString("loc.$family.language", value).apply()
        notifyConfigChanged()
    }

    /** 逆文本归一化（ITN）：把「一二三」转成「123」等；仅对支持 ITN 的模型家族生效。 */
    fun isItn(context: Context, family: String): Boolean =
        prefs(context).getBoolean("loc.$family.itn", true)

    fun setItn(context: Context, family: String, value: Boolean) {
        prefs(context).edit().putBoolean("loc.$family.itn", value).apply()
        notifyConfigChanged()
    }

    /** 配置变更后卸载已缓存的识别器，让新模型 / 线程数 / ITN 立即生效。 */
    private fun notifyConfigChanged() {
        // 先掐掉上一档遗留的定时卸载，否则它到点会把刚按新配置加载的模型误卸掉。
        runCatching { SherpaOfflineManager.getInstance().cancelScheduledUnload() }
        runCatching { SherpaOnlineManager.cancelScheduledUnload() }
        runCatching { SherpaOfflineManager.getInstance().unload() }
        runCatching { SherpaOnlineManager.unload() }
    }

    /**
     * -1 常驻内存；-2 跟随键盘（打开时预加载 / 关闭后延迟卸载）；0 即用即卸；>0 空闲 N 分钟后卸载。
     * 默认跟随键盘：既不用每次重新加载大模型，也不会在键盘收起后一直占着内存。
     * >0 的值可以来自设置页的「自定义空闲时间」，不再限于几个预设档。
     */
    fun keepAliveMinutes(context: Context, family: String): Int =
        prefs(context).getInt("loc.$family.keep_alive", MODE_FOLLOW_KEYBOARD)

    /** 自定义空闲卸载允许的最大分钟数（24 小时），防止手滑输入超大值导致永不卸载。 */
    const val MAX_CUSTOM_KEEP_ALIVE_MINUTES = 1440

    fun setKeepAliveMinutes(context: Context, family: String, value: Int) {
        val normalized = if (value > 0) value.coerceIn(1, MAX_CUSTOM_KEEP_ALIVE_MINUTES) else value
        prefs(context).edit().putInt("loc.$family.keep_alive", normalized).apply()
        // 切换后立即释放已常驻的模型；unload() 会等正在进行的识别结束，不会打断本次会话。
        // 同时取消上一档的定时卸载，避免旧任务到点误卸新加载的模型。
        runCatching { SherpaOfflineManager.getInstance().cancelScheduledUnload() }
        runCatching { SherpaOnlineManager.cancelScheduledUnload() }
        runCatching { SherpaOfflineManager.getInstance().unload() }
        runCatching { SherpaOnlineManager.unload() }
    }

    /** 把最近一次录音以 wav 保存到 voice 目录（可选，便于查看语音文件）。 */
    fun isSaveRecording(context: Context): Boolean =
        prefs(context).getBoolean("save_recording", false)

    fun setSaveRecording(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("save_recording", value).apply()

    /**
     * 语音结果上屏前的字形转换（全局，不随引擎家族变化）：
     * off / s2t / s2tw / s2hk / t2s / auto（跟随 Rime 简繁开关）。默认不转换。
     * 与识别引擎无关，切换时不需要卸载已常驻的模型。
     */
    fun outputConversion(context: Context): String {
        val saved = prefs(context).getString("output_conversion", "off") ?: "off"
        return if (saved in OUTPUT_CONVERSIONS) saved else "off"
    }

    fun setOutputConversion(context: Context, value: String) =
        prefs(context).edit()
            .putString("output_conversion", if (value in OUTPUT_CONVERSIONS) value else "off")
            .apply()

    private val OUTPUT_CONVERSIONS = setOf("off", "s2t", "s2tw", "s2hk", "t2s", "auto")

    /** 模型驻留策略中的「跟随键盘」档：-2 = 打开键盘预加载、关闭后延迟卸载。 */
    const val MODE_FOLLOW_KEYBOARD = -2

    /** 键盘关闭后延迟卸载的分钟数，默认 3 分钟。 */
    fun unloadDelayMinutes(context: Context): Int =
        prefs(context).getInt("unload_delay", 3).coerceIn(1, 60)

    fun setUnloadDelayMinutes(context: Context, value: Int) =
        prefs(context).edit().putInt("unload_delay", value.coerceIn(1, 60)).apply()

    /** 语音输入后离线翻译（Foxlet / Mozilla 模型），默认关闭。 */
    fun isTranslateEnabled(context: Context): Boolean =
        prefs(context).getBoolean("translate_enabled", false)

    fun setTranslateEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("translate_enabled", value).apply()

    fun translateDirection(context: Context): String {
        val saved = prefs(context).getString("translate_direction", "auto") ?: "auto"
        return if (saved in TRANSLATE_DIRECTIONS) saved else "auto"
    }

    fun setTranslateDirection(context: Context, value: String) =
        prefs(context).edit()
            .putString("translate_direction", if (value in TRANSLATE_DIRECTIONS) value else "auto")
            .apply()

    private val TRANSLATE_DIRECTIONS = setOf(
        "auto", "zh_en", "en_zh", "zh_ja", "zh_ko", "zh_fr", "zh_de", "zh_es", "zh_ru",
    )

    /**
     * 「选中文本翻译」总开关：编辑器里选中一段文字 → 点「更多」菜单里的「翻译选中文本」
     * 即用 Foxlet 离线翻译整段并替换原文，全程不需语音参与。默认关闭，与「语音输入后翻译」
     * （[isTranslateEnabled]）相互独立，互不影响。
     */
    fun isTextTranslateEnabled(context: Context): Boolean =
        prefs(context).getBoolean("text_translate_enabled", false)

    fun setTextTranslateEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("text_translate_enabled", value).apply()

    /** 文本翻译方向，独立于语音翻译方向；默认 auto（中文 ⇄ 英文，按 isChinese 判定）。 */
    fun textTranslateDirection(context: Context): String {
        val saved = prefs(context).getString("text_translate_direction", "auto") ?: "auto"
        return if (saved in TRANSLATE_DIRECTIONS) saved else "auto"
    }

    fun setTextTranslateDirection(context: Context, value: String) =
        prefs(context).edit()
            .putString("text_translate_direction", if (value in TRANSLATE_DIRECTIONS) value else "auto")
            .apply()

    /**
     * 「输入后自动翻译」（仿搜狗输入法）总开关：打开后键盘上屏的原文进翻译栏，
     * 离线译文实时直接上屏到目标输入框；可切方向、退格改原文，点「确定」/「✕」结束。
     * 默认关闭；关闭时仍可通过快捷工具里的「输入翻译」手动调出。
     * 方向复用 [textTranslateDirection]。
     */
    fun isAutoTranslateEnabled(context: Context): Boolean =
        prefs(context).getBoolean("auto_translate_enabled", false)

    fun setAutoTranslateEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("auto_translate_enabled", value).apply()

    /**
     * 「上下文候选优化」（借鉴 wanwen CandidateReranker）：基于本机上屏词对与近期惯性，
     * 对候选栏前 12 项做轻量重排（无模型兜底，含长按降权常驻）。默认关闭，
     * 不改变原有 Rime 候选顺序与空格盲打习惯。
     */
    fun isContextCandidateRerankEnabled(context: Context): Boolean =
        prefs(context).getBoolean("context_candidate_rerank", false)

    fun setContextCandidateRerankEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("context_candidate_rerank", value).apply()

    /**
     * 「语法模型」（librime-octagram）：基于词级语法模型优化候选顺序。
     * 默认关闭，需手动下载并启用。
     */
    fun isGrammarModelEnabled(context: Context): Boolean =
        prefs(context).getBoolean("grammar_model_enabled", false)

    fun setGrammarModelEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("grammar_model_enabled", value).apply()

    /**
     * 翻译模型驻留策略，档位语义与语音 [keepAliveMinutes] 完全一致：
     * -1 常驻内存；-2 跟随键盘（键盘弹出预热 / 收起后延迟卸载）；0 用完即卸；>0 空闲 N 分钟后卸载。
     * 默认跟随键盘：翻译一次后不重复加载语言包，键盘收起后释放，避免长期占用几十 MB。
     */
    fun translateKeepAliveMinutes(context: Context): Int =
        prefs(context).getInt("translate_keep_alive", MODE_FOLLOW_KEYBOARD)

    fun setTranslateKeepAliveMinutes(context: Context, value: Int) {
        val normalized = if (value > 0) value.coerceIn(1, MAX_CUSTOM_KEEP_ALIVE_MINUTES) else value
        prefs(context).edit().putInt("translate_keep_alive", normalized).apply()
        // 切换档位后立即按新策略收敛：取消旧计时，并释放已驻留的 Foxlet 客户端，
        // 下次翻译按新档位重新加载（0 档用完即卸，其余档由后续翻译/键盘事件重新预热）。
        OfflineTranslator.onPolicyChanged(context)
    }

    // ---- 离线朗读（TTS）----

    /** 朗读总开关：关闭后所有朗读入口都不生效（含菜单、候选、识别、翻译）。默认关。 */
    fun isTtsEnabled(context: Context): Boolean =
        prefs(context).getBoolean("tts_enabled", false)

    fun setTtsEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("tts_enabled", value).apply()

    /** 识别完成后自动朗读结果（需总开关也开）。默认关。 */
    fun isTtsOnRecognize(context: Context): Boolean =
        prefs(context).getBoolean("tts_on_recognize", false)

    fun setTtsOnRecognize(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("tts_on_recognize", value).apply()

    /** 翻译出结果后自动朗读译文（需总开关也开）。默认关。 */
    fun isTtsOnTranslate(context: Context): Boolean =
        prefs(context).getBoolean("tts_on_translate", false)

    fun setTtsOnTranslate(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("tts_on_translate", value).apply()

    /** 语速（0.6–1.6，默认 1.0）。 */
    fun ttsSpeed(context: Context): Float =
        prefs(context).getFloat("tts_speed", 1.0f).coerceIn(0.6f, 1.6f)

    fun setTtsSpeed(context: Context, value: Float) =
        prefs(context).edit().putFloat("tts_speed", value.coerceIn(0.6f, 1.6f)).apply()

    /** Kokoro 音色编号（v1_1 共 103 位：0–102，默认 3 = zf_001 中文女声）。 */
    fun ttsSpeaker(context: Context): Int =
        prefs(context).getInt("tts_speaker", 3).coerceIn(0, 102)

    fun setTtsSpeaker(context: Context, value: Int) =
        prefs(context).edit().putInt("tts_speaker", value.coerceIn(0, 102)).apply()

    /** 朗读引擎："builtin" = 内置 Kokoro 离线模型；"system" = 设备系统 TTS 引擎。默认 builtin。 */
    fun ttsEngine(context: Context): String {
        val p = prefs(context)
        // 一次性迁移：此前试过系统 TTS 的用户可能停留在 system，新版本默认回到内置 Kokoro。
        // 只重置一次；之后用户若主动切到 system，不再被强制改回。
        if (!p.getBoolean("tts_engine_builtin_migrated", false)) {
            p.edit()
                .putString("tts_engine", "builtin")
                .putBoolean("tts_engine_builtin_migrated", true)
                .apply()
        }
        return p.getString("tts_engine", "builtin") ?: "builtin"
    }

    fun setTtsEngine(context: Context, value: String) =
        prefs(context).edit().putString("tts_engine", if (value == "system") "system" else "builtin").apply()

    /** 系统 TTS 具体引擎包名；空串 = 系统默认引擎。 */
    fun systemTtsEngine(context: Context): String =
        prefs(context).getString("system_tts_engine", "") ?: ""

    fun setSystemTtsEngine(context: Context, value: String) =
        prefs(context).edit().putString("system_tts_engine", value).apply()

    // ---- 热词 / 上下文提示（全部本地处理，不联网） ----

    /** 总开关：把自定义热词与光标前文字提供给 ASR（Rime 用户词库功能已移除）。 */
    fun isHotwordsEnabled(context: Context): Boolean =
        prefs(context).getBoolean("hotwords_enabled", true)

    fun setHotwordsEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean("hotwords_enabled", value).apply()
        // 热词改走会话级 setOption，不进 config 指纹，开关切换不需要重建识别器。
    }

    /**
     * 「使用 Rime 用户词库」功能已按需求移除：设置页不再显示开关，后台不再每 30 分钟
     * 导出用户词典快照，热词构建也不再注入词典词条。这里保留恒 false 的读取入口，
     * 让 VoiceHotwords / VoiceLifecycle 的现有调用点无需改动、也不会被旧 prefs 打开。
     */
    @Suppress("UNUSED_PARAMETER")
    fun isHotwordsDictEnabled(context: Context): Boolean = false

    /** 是否把当前输入框光标前文字作为上下文提示。 */
    fun isHotwordsContextEnabled(context: Context): Boolean =
        prefs(context).getBoolean("hotwords_context_enabled", true)

    fun setHotwordsContextEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("hotwords_context_enabled", value).apply()

    /** 用户自定义热词：逗号 / 顿号 / 空格 / 换行分隔。 */
    fun hotwords(context: Context): String =
        prefs(context).getString("hotwords_custom", "").orEmpty()

    fun setHotwords(context: Context, value: String) {
        prefs(context).edit().putString("hotwords_custom", value).apply()
        // 旧版自定义热词已迁移到 hotwords.txt；这里只保留兼容读取，不再触发重建。
    }

    // ---- 识别结果文本纠错（文本层，覆盖全部模型家族，默认关） ----

    /** 是否在识别原文上屏前应用 voice/corrections.txt 的「错词→正词」规则。 */
    fun isVoiceCorrectionsEnabled(context: Context): Boolean =
        prefs(context).getBoolean("voice_corrections_enabled", false)

    fun setVoiceCorrectionsEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("voice_corrections_enabled", value).apply()

    // ---- 严格离线 / 译文复核 / 键盘快捷工具条 ----

    /**
     * 严格离线模式（默认关）：开启后所有模型下载请求在代码层直接拒绝，
     * 包括语音 / 翻译 / 朗读 / 标点 / 手写 / OCR 全部下载源。
     * 手动导入本地 ZIP 不受影响，仍可离线安装模型。
     */
    fun isStrictOffline(context: Context): Boolean =
        prefs(context).getBoolean("strict_offline", false)

    fun setStrictOffline(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("strict_offline", value).apply()

    /** 语音识别后开启翻译时先显示「原文 / 译文」对照复核卡，确认后再上屏（默认开）。 */
    fun isTranslationReviewEnabled(context: Context): Boolean =
        prefs(context).getBoolean("translate_review", true)

    fun setTranslationReviewEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("translate_review", value).apply()

    /** 键盘工具栏显示「快捷工具」按钮（常用语 / 翻译 / 朗读 / 手写 / OCR / 布局），默认开。 */
    fun isQuickToolsOn(context: Context): Boolean =
        prefs(context).getBoolean("quick_tools_on", true)

    fun setQuickToolsOn(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("quick_tools_on", value).apply()
}
