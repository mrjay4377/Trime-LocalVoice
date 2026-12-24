/*
 * 本地语音会话：按住语音键开始录音，松手结束并识别上屏。
 * 方法参考 trime-mie 的 BuiltInVoiceController，去掉在线引擎、预览与 UI 相位的依赖。
 * 模型只从「用户目录 / voice」读取，音频只在设备本地推理。
 * 流式引擎的中间结果直接写进目标输入框（composing），候选栏只保留录音波形提示。
 */
package com.osfans.trime.ime.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.osfans.trime.ime.core.TrimeInputMethodService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LocalVoiceController(private val service: TrimeInputMethodService) {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * 在主线程执行清理；调用方已在主线程时立即同步执行，不排队。
     * 会话开始/结束时的 composing 与 stabilizer 清理必须与引擎启停同步——之前一律 main.post
     * 异步排队，快速连按语音键时新会话的 onPartial 可能抢在清理前落地，旧会话残留的落定前缀
     * 与 composing 尾部会叠加到新结果上，表现为「识别错乱 / 重复上次的文字」。
     */
    private inline fun runOnMainNow(noinline block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private class Session(
        val familyId: String,
        val keepAudio: Boolean,
        /** 是否启用「稳定前缀上屏」；翻译 / 简繁转换会改写整句，必须保持整句 composing。 */
        var stableMode: Boolean = false,
    ) {
        /** 只有在开启「保存录音」时才真正缓存整段 PCM；流式识别本身只需计数。 */
        val pcm = ByteArrayOutputStream()
        var pcmBytes = 0
        var engine: AsrEngine? = null
        var recorder: AudioRecorder? = null
        var watchdog: Job? = null
        var timeoutJob: Job? = null
        var finishing = false
        var finished = false
        /** 已拿到最终结果、正在交付（等离线翻译）；此时 finished 仍为 false，超时与取消都有效。 */
        var delivering = false
        var seconds = 0f
        var peakLevel = 0f
        var silentMs = 0
        var heardSpeech = false
        /** 锁定语音：松手不结束，靠短静音判定说完自动结束。 */
        var lockMode: Boolean = false
        var lockSilenceMs: Int = 1500
        /** 自适应底噪门（借鉴 CyIME SpeechEnergyGate），只在锁定语音时启用。 */
        val energyGate = SpeechEnergyGate()

        /** 流式+后备复核：流式定稿后再用离线引擎整段复核，失败保留流式结果。 */
        var backupFamily: String? = null
        var backupModel: ResolvedVoiceModel? = null
        var backupEngine: AsrEngine? = null
        var backupJob: Job? = null
        var backupTimeoutJob: Job? = null
        var backupDone = false
        var streamingText: String? = null
        /** 后备复核需要整段 PCM；只有开启它或「保存录音」时才缓存。 */
        val keepPcm: Boolean get() = keepAudio || backupModel != null
    }

    @Volatile
    private var current: Session? = null

    /** 流式中间结果的稳定前缀决策器；只在主线程由 onPartial 与 start() 的 post 访问。 */
    private val stabilizer = VoiceTextStabilizer()

    val isActive: Boolean get() = current != null

    /** 是否正处于「松手后等待识别结果」阶段（此阶段仍可取消）。 */
    val isRecognizing: Boolean
        get() = current?.let { it.finishing && !it.finished } ?: false

    /** 录音状态（不含识别阶段）：驱动候选栏的语音标注显隐。回调在主线程执行。 */
    @Volatile
    private var recording = false

    /** 「识别中」状态：松手后、结果返回前为 true；用于候选栏常驻「识别中」提示。 */
    @Volatile
    private var recognizing = false

    var onRecordingChanged: ((Boolean) -> Unit)? = null

    /** 实时音量（0..1），驱动候选栏两侧的波形起伏；回调在主线程执行。 */
    var onLevelChanged: ((Float) -> Unit)? = null

    /** 进入/离开「识别中」状态（松手后、结果返回前）；回调在主线程执行。 */
    var onRecognizingChanged: ((Boolean) -> Unit)? = null

    private fun publishRecording(active: Boolean) {
        if (recording == active) return
        recording = active
        if (!active) main.post { onLevelChanged?.invoke(0f) }
        main.post { onRecordingChanged?.invoke(active) }
    }

    /** 进入/离开「识别中」状态：驱动候选栏常驻「识别中」提示，直到结果返回才收起。 */
    private fun publishRecognizing(active: Boolean) {
        if (recognizing == active) return
        recognizing = active
        main.post { onRecognizingChanged?.invoke(active) }
    }

    /** 只保留一个 Toast：多条提示会排队显示，导致上屏文字后仍弹出旧的「正在录音」。 */
    private var toast: Toast? = null

    private fun notice(text: String) {
        main.post {
            runCatching {
                toast?.cancel()
                Toast.makeText(service, text, Toast.LENGTH_SHORT).also { toast = it }.show()
            }.onFailure { Timber.w(it, "LocalVoice toast failed") }
        }
    }

    /** 结果已上屏时立刻收起状态提示。 */
    private fun dismissNotice() {
        main.post {
            runCatching { toast?.cancel() }
            toast = null
        }
    }

    /**
     * 后备引擎解析：auto 时优先 SenseVoice（自带标点、整段准确），其次任一已安装的离线家族。
     * 指定家族但未安装时不擅自换模型，直接退回「仅流式」，避免用户以为用的是所选引擎。
     */
    private fun resolveBackup(context: Context): Pair<String, ResolvedVoiceModel>? {
        val saved = LocalVoiceSettings.streamBackupFamily(context)
        val ids = if (saved == "auto") {
            listOf("sensevoice") + VoiceModels.FAMILIES.map { it.id }
                .filter { it != "sensevoice" && !VoiceModels.isStreaming(it) }
        } else {
            listOf(saved)
        }
        for (id in ids) {
            val model = VoiceModels.status(context, id).resolved ?: continue
            return id to model
        }
        return null
    }

    /**
     * 开始一次录音；失败时已给出提示并返回 false。
     * [lockMode] = 锁定语音（松手不结束，靠短静音判定说完）；普通按住说话传 false。
     */
    fun start(lockMode: Boolean = false): Boolean {
        cancel()
        publishRecording(false)
        // 同步清理：必须在下面 engine.start() 之前把上一会话的 composing/落定前缀与
        // stabilizer 状态清零，否则新会话首批 partial 会把旧文字当成自己的前缀继续累积。
        runOnMainNow {
            stabilizer.reset()
            onLevelChanged?.invoke(0f)
            service.cancelVoiceComposing()
        }
        if (!LocalVoiceSettings.isEnabled(service)) {
            notice("请在设置 → 本地语音识别中启用语音输入")
            return false
        }
        if (!AudioRecorder.hasPermission(service)) {
            notice("请先授予麦克风权限（设置 → 本地语音识别）")
            return false
        }
        // 开启字形转换时先在后台预热映射表，避免首次上屏才读 assets 造成卡顿；
        // 默认「不转换」连表都不会加载。
        if (ChineseConverter.needsTable(LocalVoiceSettings.outputConversion(service))) {
            scope.launch { ChineseConverter.warmUp(service) }
        }
        val familyId = LocalVoiceSettings.vendor(service)
        val status = VoiceModels.status(service, familyId)
        val model = status.resolved ?: run {
            notice("未找到本地模型，请把模型文件放到：${status.root.absolutePath}")
            return false
        }
        // 后备复核只对流式家族有意义；模型缺失时本次自动退化为仅流式，不阻断识别。
        val backup =
            if (VoiceModels.isStreaming(familyId) && LocalVoiceSettings.isStreamBackupEnabled(service)) {
                resolveBackup(service)
            } else {
                null
            }
        if (backup == null && VoiceModels.isStreaming(familyId) &&
            LocalVoiceSettings.isStreamBackupEnabled(service)
        ) {
            notice("未找到后备离线模型，本次只用流式结果")
        }
        // 按住瞬间就在后台预热离线识别器：录音与加载并行，松手解码通常直接命中缓存。
        // 不改动卸载策略，流式家族仍走「按住时按需加载」。
        VoiceLifecycle.ensureLoaded(service, familyId, model)
        // 后备模型与流式模型并行预热：录音期间加载，松手后不必再等几百 MB 冷启动。
        backup?.let { (family, backupModel) ->
            VoiceLifecycle.ensureLoaded(service, family, backupModel)
        }
        // 神经自动标点：按住期间后台预加载 CT-Transformer 模型，定稿时直接命中；
        // 模型未下载或加载失败时 handleFinal 会自动回退启发式句末补标点。
        if (LocalVoiceSettings.isNeuralPunctuationEnabled(service)) {
            NeuralPunctuator.ensureLoaded(service)
        }
        // 热词 = 自定义热词 + Rime 用户词库快照 + 光标前文字，全部本地处理。
        val contextText =
            if (LocalVoiceSettings.isHotwordsContextEnabled(service)) service.voiceContextText() else ""
        val hotwordsForAsr = VoiceHotwords.build(service, contextText)
        // 只有 Transducer 架构能接 createStream(String hotwords)；给其它架构传会触发
        // sherpa-onnx 的 SHERPA_ONNX_EXIT(-1)。
        val streamHotwords =
            if (VoiceHotwords.supportsStreamHotwords(familyId)) hotwordsForAsr.tokenized else ""
        // LLM 架构（Qwen3-ASR / FunASR Nano）：每次会话用 stream.setOption("hotwords", csv)
        // 覆盖词表。ASCII 逗号纯词表，且可以包含实时输入框上下文、不会重建识别器。
        val sessionHotwords =
            if (VoiceHotwords.supportsSessionHotwords(familyId)) {
                VoiceHotwords.buildCsv(service, contextText)
            } else {
                ""
            }
        // 翻译与简繁转换会整体改写最终文本，稳定化只能用于「原样上屏」的流式会话。
        val stableMode = VoiceModels.isStreaming(familyId) &&
            backup == null &&
            !LocalVoiceSettings.isTranslateEnabled(service) &&
            !ChineseConverter.needsTable(LocalVoiceSettings.outputConversion(service))

        val powerSave = LocalVoiceSettings.isPowerSave(service)
        val session = Session(
            familyId,
            keepAudio = LocalVoiceSettings.isSaveRecording(service),
            stableMode = stableMode,
        ).apply {
            this.lockMode = lockMode
            this.lockSilenceMs = LocalVoiceSettings.spaceVoiceLockSilenceMs(service)
            if (backup != null) {
                this.backupFamily = backup.first
                this.backupModel = backup.second
            }
        }
        current = session
        val listener = object : AsrListener {
            override fun onFinal(text: String) {
                main.post {
                    if (current !== session || session.finished || session.delivering) return@post
                    // 这里不能置 finished：后备复核 / 离线翻译耗时长、也可能抛异常，会话必须
                    // 保持「未完成」，否则超时兜底与用户取消都会被 finished 短路。
                    session.delivering = true
                    if (session.backupModel != null && session.backupFamily != null) {
                        // 流式定稿先留住，后备引擎失败/超时就直接用它上屏，不丢结果。
                        session.streamingText = text
                        notice("正在用后备引擎复核…")
                        scope.launch { runBackup(session) }
                        return@post
                    }
                    handleFinal(session, text)
                }
            }

            /** 文本后处理 / 翻译 / 上屏，流式与后备复核共用的唯一出口。 */
            private fun handleFinal(session: Session, text: String) {
                main.post {
                    if (current !== session || session.finished) return@post
                    if (text.isBlank()) {
                        val hint =
                            if (session.peakLevel < 0.02f) {
                                "没有识别到文字：录音几乎是静音，请检查麦克风"
                            } else {
                                "没有识别到文字：请确认 voice 目录里的模型与所选引擎匹配"
                            }
                        notice(hint)
                        cleanup(session)
                        return@post
                    }
                    // 标点后处理：保留模型自带标点（中文全角/英文半角）、合并连续标点、
                    // 去掉 SenseVoice 汉字间的 token 空格；语义移植自 CyIME，纯字符串处理。
                    // 放在纠错之前，让规则表作用在规范化后的原文上，翻译输入也随之受益。
                    val polished = SpeechTextCleaner.clean(text)
                    // 神经自动标点（CT-Transformer）接管时补全句中/句末标点。native 调用
                    // 与模型加载都放到 IO 协程，避免主线程卡顿；加载未完成或调用失败时
                    // 回退启发式句末补标点。两者互斥：神经启用且就绪时不再走 appendEndMark。
                    val neuralOn = LocalVoiceSettings.isNeuralPunctuationEnabled(service) &&
                        PunctuationModels.isReady(service)
                    if (neuralOn) {
                        scope.launch {
                            val punctuated = NeuralPunctuator.punctuate(service, polished) ?: polished
                            deliverFinal(session, punctuated)
                        }
                    } else {
                        val punctuated = if (LocalVoiceSettings.isEndPunctuationEnabled(service)) {
                            SpeechPunctuator.appendEndMark(polished)
                        } else {
                            polished
                        }
                        deliverFinal(session, punctuated)
                    }
                }
            }

            /**
             * 文本层纠错 / 简繁转换 / 可选离线翻译 / 上屏。标点已在传入前决定
             * （神经或启发式），这里只处理标点之后的链路，避免重复。
             */
            private fun deliverFinal(session: Session, punctuated: String) {
                main.post {
                    if (current !== session || session.finished) return@post
                    // 文本层纠错只作用于「识别原文」一次，随后才做简繁转换：
                    // 规则表统一写简体，转换结果仍然跟随用户的输出设置。
                    // 覆盖 SenseVoice / Paraformer / CTC 等所有不吃 ASR 热词的家族。
                    val corrected = VoiceCorrections.apply(service, punctuated)
                    // 上屏前按设置做离线简繁转换；转换失败时 ChineseConverter 原样返回。
                    val mode = LocalVoiceSettings.outputConversion(service)
                    val traditional = service.isTraditionalMode
                    val original = ChineseConverter.convert(service, corrected, mode, traditional)
                    Timber.i(
                        "LocalVoice result %d -> %d -> %d chars, corrected=%s, mode=%s, traditional=%s (%.1fs audio)",
                        punctuated.length, corrected.length, original.length, punctuated != corrected,
                        mode, traditional, session.seconds,
                    )

                    fun deliver(output: String, fallbackNotice: String?) {
                        // 翻译返回前会话可能已被超时兜底或用户取消，此时不能再上屏。
                        if (current !== session || session.finished) return
                        dismissNotice()
                        service.commitVoiceText(output) { msg -> notice(msg) }
                        if (fallbackNotice != null) notice(fallbackNotice)
                        // 离线朗读（同包直接引用 TtsController）：一次识别只读最终上屏内容，
                        // 译文走「翻译结果朗读」开关，原文走「识别结果朗读」开关，避免读两遍打架。
                        // TtsController 内部再检查总开关与模型就绪。
                        val shouldSpeak =
                            if (output != original) {
                                LocalVoiceSettings.isTtsOnTranslate(service)
                            } else {
                                LocalVoiceSettings.isTtsOnRecognize(service)
                            }
                        if (shouldSpeak) TtsController.speak(service, output)
                        cleanup(session)
                    }

                    val translateOn = LocalVoiceSettings.isTranslateEnabled(service)
                    if (translateOn && OfflineTranslator.isAvailable()) {
                        notice("正在离线翻译…")
                        val direction = LocalVoiceSettings.translateDirection(service)
                        scope.launch {
                            // 翻译抛异常时原来整个协程静默死掉：结果丢失、提示不收起、
                            // composing 残留，超时兜底又因为 finished 已提前置位而不触发。
                            // 现在统一降级为「按原文上屏」，失败也不会把会话挂在半空。
                            val outcome = runCatching {
                                OfflineTranslator.translate(service, original, direction)
                            }
                            outcome.onFailure {
                                // 协程被取消属于正常收尾，不能当成翻译失败再上屏一次。
                                if (it is CancellationException) throw it
                                Timber.w(it, "LocalVoice translation failed, fallback to original")
                            }
                            val translated = outcome.getOrNull()
                            main.post {
                                if (current !== session || session.finished) return@post
                                if (translated == null) {
                                    deliver(original, "离线翻译未就绪或失败，已按原文上屏 · 请在设置里检查语言包")
                                } else if (
                                    translated != original &&
                                    LocalVoiceSettings.isTranslationReviewEnabled(service)
                                ) {
                                    // 译文复核：两跳中转可能误译，先展示原文/译文对照，由用户确认上屏哪一份。
                                    dismissNotice()
                                    val dir = LocalVoiceSettings.translateDirection(service)
                                    val label = OfflineTranslator.chain(dir, OfflineTranslator.isChinese(original)).label
                                    val view = service.currentInputView
                                    if (view == null) {
                                        deliver(translated, null)
                                    } else {
                                        view.showTranslationReview(original, translated, label) { chosen ->
                                            if (chosen == null) {
                                                dismissNotice()
                                                cleanup(session)
                                            } else {
                                                deliver(chosen, null)
                                            }
                                        }
                                    }
                                } else {
                                    deliver(translated, null)
                                }
                            }
                        }
                    } else {
                        deliver(original, null)
                    }
                }
            }

            /**
             * 后备复核：把流式期间缓存的整段 PCM 再喂给一套离线引擎。
             * 离线引擎自带标点与整段语言模型，结果比流式词表更符合书面表达；
             * 它的 onFinal/onError 都汇到 [finishBackup]，只交付一次。
             */
            private fun runBackup(session: Session) {
                val family = session.backupFamily ?: return
                val model = session.backupModel ?: return
                val backupListener = object : AsrListener {
                    override fun onFinal(text: String) {
                        main.post { finishBackup(session, text, null) }
                    }

                    override fun onError(message: String) {
                        main.post { finishBackup(session, session.streamingText.orEmpty(), message) }
                    }
                }
                val engine = OfflineSherpaEngine(
                    context = service,
                    scope = scope,
                    listener = backupListener,
                    familyId = family,
                    model = model,
                    // 后备引擎只做整段复核：热词交给流式引擎，避免不同架构的词表接口差异。
                    hotwords = "",
                    sessionHotwords = "",
                    onLoadStart = { main.post { notice("正在加载后备模型…") } },
                )
                session.backupEngine = engine
                engine.start()
                if (!engine.isRunning) return
                val pcm = session.pcm.toByteArray()
                if (pcm.size < 3200) {
                    finishBackup(session, session.streamingText.orEmpty(), "录音太短")
                    return
                }
                engine.feed(pcm)
                engine.stop()
                session.backupTimeoutJob = scope.launch {
                    delay(30_000)
                    main.post {
                        if (!session.backupDone && current === session && !session.finished) {
                            finishBackup(session, session.streamingText.orEmpty(), "后备引擎超时")
                        }
                    }
                }
            }

            /** 后备结果只交付一次；失败时保留流式定稿，不打断上屏。 */
            private fun finishBackup(session: Session, backupText: String, errorMessage: String?) {
                if (session.backupDone || current !== session || session.finished) return
                session.backupDone = true
                session.backupTimeoutJob?.cancel()
                session.backupEngine?.cancel()
                val chosen = backupText.ifBlank { session.streamingText.orEmpty() }
                if (errorMessage != null && chosen.isNotBlank()) {
                    notice("后备引擎未完成（$errorMessage），已保留流式结果")
                }
                handleFinal(session, chosen)
            }

            /** 流式引擎：中间结果直接写进目标输入框，松手后仍走 onFinal 定稿上屏。 */
            override fun onPartial(text: String) {
                main.post {
                    if (current !== session || session.finished || !recording) return@post
                    // 预览与定稿共用同一套标点规范化，避免松手上屏时文字突然跳动。
                    val polished = SpeechTextCleaner.clean(text)
                    if (session.stableMode) {
                        // 稳定前缀：不变的部分 commitText 落定，只让末尾几个字留在 composing。
                        val step = stabilizer.onPartial(polished)
                        if (!service.updateVoiceComposing(step.tail, step.commitDelta)) {
                            // 本帧没写进输入框（ic 为空或 batch edit 抛错）：必须回滚 stabilizer，
                            // 否则后续帧都按「这段已落定」计算 tail，文字会永久缺字。
                            stabilizer.rollback(step)
                        }
                    } else {
                        // 翻译 / 简繁转换会改写整句，保持原来的整句 composing 替换。
                        service.updateVoiceComposing(polished)
                    }
                }
            }

            /** 加载提示统一用 Toast，不再占用候选栏或输入框。 */
            override fun onStatus(text: String) {
                // 中间结果走目标输入框 composing，状态文字不再单独占一行。
            }

            override fun onError(message: String) {
                main.post {
                    // 最终结果已到、正在等翻译时，引擎迟到的错误不该打断上屏。
                    if (current !== session || session.finished || session.delivering) return@post
                    notice(message)
                    cleanup(session)
                }
            }
        }

        // 流式家族用 OnlineRecognizer 增量解码；其余家族保持松手后整段推理。
        // 加载时机与其它引擎统一：不在键盘弹出时给流式单独预加载，按住语音键时按需加载，
        // 加载完成前 PCM 先排队，加载好后回放再逐块出字，开头语音不会丢。
        val engine: AsrEngine = if (VoiceModels.isStreaming(familyId)) {
            StreamingSherpaEngine(
                context = service,
                scope = scope,
                listener = listener,
                model = model,
                familyId = familyId,
                hotwords = streamHotwords,
                onLoadStart = { notice("正在加载本地模型，首次加载可能较慢…") },
            )
        } else {
            OfflineSherpaEngine(
                context = service,
                scope = scope,
                listener = listener,
                familyId = familyId,
                model = model,
                hotwords = streamHotwords,
                onLoadStart = { notice("正在加载本地模型，首次加载可能较慢…") },
                sessionHotwords = sessionHotwords,
            )
        }
        session.engine = engine
        engine.start()
        if (!engine.isRunning) return false

        session.recorder = AudioRecorder(
            context = service,
            scope = scope,
            onError = { message -> listener.onError(message) },
            // 候选栏的语音标注已是明确的录音反馈，不再弹 Toast，
            // 否则与「正在识别」提示排队，会在文字上屏之后才冒出来。
            onStarted = {},
            onChunk = { chunk ->
                // 关键：PCM 必须同时喂给识别引擎。只存 session.pcm 会让引擎拿到空 buffer，
                // stop() 直接返回空文本，表现为「按住有语音栏、松手却没有文字」。
                // 流式引擎自己持有队列，这里不必再缓存整段录音（省内存 / 少 GC / 更省电）。
                session.pcmBytes += chunk.size
                // 后备复核需要整段 PCM；仅在开启它或「保存录音」时才缓存，不白占内存。
                if (session.keepPcm) session.pcm.write(chunk)
                session.engine?.feed(chunk)
                val level = AudioRecorder.pcmLevel(chunk)
                if (level > session.peakLevel) session.peakLevel = level
                main.post {
                    if (recording && current === session) onLevelChanged?.invoke(level)
                }
                // 静音自动结束：
                // · 锁定语音必须靠它判定「说完」——松手不结束，连续静音到短阈值就自动识别；
                //   判定用自适应底噪门（学习环境噪声）替代固定 0.02f，安静房间/嘈杂环境都更稳。
                // · 普通按住说话沿用省电开关的固定阈值 + 长阈值（说完还按着键 / 完全没说话时提前收工）。
                val autoStop = powerSave || session.lockMode
                if (autoStop && !session.finishing && !session.finished) {
                    val speaking =
                        if (session.lockMode) {
                            !session.energyGate.quiet(AudioRecorder.pcmRms(chunk))
                        } else {
                            level > 0.02f
                        }
                    if (speaking) {
                        session.heardSpeech = true
                        session.silentMs = 0
                    } else {
                        session.silentMs += AudioRecorder.CHUNK_MILLIS
                        val limit =
                            if (session.lockMode && session.heardSpeech) {
                                session.lockSilenceMs
                            } else if (session.heardSpeech) {
                                10_000
                            } else {
                                20_000
                            }
                        if (session.silentMs >= limit) {
                            main.post {
                                if (current === session && !session.finishing && !session.finished) {
                                    notice(if (session.heardSpeech) "检测到静音，自动结束录音" else "未检测到语音，自动结束录音")
                                    finish()
                                }
                            }
                        }
                    }
                }
            },
        )
        if (session.recorder?.start() != true) {
            listener.onError("无法开始录音，请检查麦克风权限")
            return false
        }
        // 最长录制 2 分钟，避免忘记结束导致一直占用麦克风。
        session.watchdog = scope.launch {
            delay(120_000)
            main.post {
                if (current === session && !session.finished && !session.finishing) {
                    notice("录音已达 2 分钟，自动开始识别")
                    finish()
                }
            }
        }
        publishRecording(true)
        return true
    }

    /** 结束录音并触发离线识别；结果经 onFinal 上屏。 */
    fun finish() {
        val session = current ?: return
        if (session.finishing || session.finished) return
        session.finishing = true
        // 松手后保留语音态并常驻「识别中」提示，直到 onFinal/onError 才 cleanup 退出。
        publishRecording(false)
        publishRecognizing(true)
        session.watchdog?.cancel()
        scope.launch {
            session.recorder?.stopAndJoin()
            session.seconds = session.pcmBytes / (AudioRecorder.SAMPLE_RATE * 2f)
            if (session.keepAudio) saveRecording(session.pcm.toByteArray())
            Timber.i(
                "LocalVoice captured %.1fs (%d bytes), peak level %.2f",
                session.seconds,
                session.pcmBytes,
                session.peakLevel,
            )
            if (current === session && !session.finished) {
                // 离线整段推理可能要几十秒：候选栏已常驻「识别中…」提示，不再额外弹 Toast，
                // 避免和「识别中」提示排队、在文字上屏之后才冒出来。
                withContext(Dispatchers.Main) {
                    if (current === session && !session.finished) session.engine?.stop()
                }
            }
        }
        // 识别 / 翻译结果迟迟不返回时兜底释放会话（首次翻译要加载模型，放宽到 5 分钟）。
        session.timeoutJob = scope.launch {
            delay(300_000)
            main.post {
                if (current === session && !session.finished) {
                    notice("识别或翻译超时，请检查模型文件与可用内存")
                    session.finished = true
                    cleanup(session)
                }
            }
        }
    }

    /** 放弃本次会话，不再上屏。录音中或识别中均可取消：直接中止引擎。 */
    fun cancel() {
        val session = current ?: return
        if (session.finished) return
        // 识别阶段（finishing && !finished）同样允许取消：直接中止引擎，不再等待结果上屏。
        cleanup(session)
    }

    fun dispose() {
        cancel()
        scope.cancel()
    }

    private fun cleanup(session: Session) {
        publishRecording(false)
        publishRecognizing(false)
        // 结果成功上屏后 voiceComposingActive 已置 false，这里只清理「取消 / 失败」残留的半句话。
        // 同步撤销：避免新会话已经开始写 composing 后才撤销到新文字上。
        runOnMainNow { service.cancelVoiceComposing() }
        session.finished = true
        session.watchdog?.cancel()
        session.timeoutJob?.cancel()
        session.backupTimeoutJob?.cancel()
        session.recorder?.stop()
        session.engine?.cancel()
        session.backupEngine?.cancel()
        if (current === session) current = null
    }

    /** 可选：把最近一次录音以 wav 保存到用户目录 / voice。 */
    private fun saveRecording(pcm: ByteArray) {
        runCatching {
            val dir = VoiceModels.ensureRoot(service)
            val out = File(dir, "last_recording.wav")
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + pcm.size)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1) // PCM
                putShort(1) // mono
                putInt(AudioRecorder.SAMPLE_RATE)
                putInt(AudioRecorder.SAMPLE_RATE * 2) // byte rate
                putShort(2) // block align
                putShort(16) // bits per sample
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(pcm.size)
            }
            out.outputStream().use { stream ->
                stream.write(header.array())
                stream.write(pcm)
            }
        }.onFailure { Timber.w(it, "LocalVoice: save recording failed") }
    }
}
