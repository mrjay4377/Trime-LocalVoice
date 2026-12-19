/*
 * 离线朗读引擎：sherpa-onnx Kokoro multi-lang v1_1 int8（反射调用，与 OfflineSherpaEngine 同模式）。
 *
 * 全程本地：模型由 TtsModelStore 管理，运行时不联网。合成走 native（同一份
 * libsherpa-onnx-jni.so + ORT core，无需新增 so），播放走 Android AudioTrack。
 * Kokoro 单模型直接合成中英混排文本，音色统一、不分段切换。
 * 反射是为兼容 sherpa 版本间 Kotlin/Java 签名差异，并让宿主 minSdk 21 保持可用。
 */
package com.osfans.trime.ime.voice

import android.content.Context
import android.content.res.AssetManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicBoolean

private fun ttsFindMethod(cls: Class<*>, name: String, vararg params: Class<*>): Method =
    try {
        cls.getMethod(name, *params)
    } catch (_: Throwable) {
        cls.getDeclaredMethod(name, *params).apply { isAccessible = true }
    }

/** 一次朗读的句柄，调用方可据此停止。 */
class TtsPlayback(private val stopFn: () -> Unit) {
    fun stop() = stopFn()
}

object OfflineTtsEngine {
    /**
     * 英文句使用的通用音色：v1_1 的 0 = af_maple（美式女声）。
     * kokoro v1_1-zh 只有 sid 0/1/2 三个英文说话人（af/bf），能读中英混排；
     * sid>=3 的中文说话人（zf/zm）针对中文训练，读英文会吞音/中文腔。
     */
    private const val ENGLISH_SPEAKER = 0

    /** 中文数字与数量单位，供 [normalizeNumbers] 把阿拉伯数字转成可朗读的中文读法。 */
    private val CN_DIGITS = arrayOf("零", "一", "二", "三", "四", "五", "六", "七", "八", "九")
    private val CN_UNITS = arrayOf("", "十", "百", "千")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    @Volatile
    private var cachedTts: Any? = null

    @Volatile
    private var cachedKey: String? = null

    @Volatile
    private var activeTrack: AudioTrack? = null

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var warmupJob: Job? = null

    private val speaking = AtomicBoolean(false)

    val isSpeaking: Boolean get() = speaking.get()

    /** 引擎可用：类存在 + Android 9+（与翻译/推理一致的门槛）。 */
    fun isAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            runCatching { Class.forName("com.k2fsa.sherpa.onnx.OfflineTts") }.isSuccess

    /** 模型就绪（懒判断，不加载 native）。lang 兼容旧调用，忽略。 */
    @JvmOverloads
    fun isReady(context: Context, lang: TtsModelStore.Lang = TtsModelStore.Lang.ZH): Boolean =
        isAvailable() && TtsModelStore.isReady(context)

    /** 兼容旧调用：单模型就绪即任一就绪。 */
    fun isAnyReady(context: Context): Boolean = isReady(context)

    /**
     * 键盘弹出时后台预热：提前把模型加载进 native，首次朗读零延迟。
     * 不阻塞调用方；重复调用复用同一 Job。模型未就绪则跳过。
     */
    fun prewarm(context: Context) {
        if (!isAvailable()) return
        if (warmupJob?.isActive == true) return
        val app = context.applicationContext
        warmupJob = scope.launch {
            if (!TtsModelStore.isReady(app)) return@launch
            runCatching { obtain(app) }
                .onFailure { Timber.w(it, "tts: prewarm failed") }
            Timber.i("tts: prewarm done")
        }
    }

    /**
     * 朗读一段文字（中英混排直接整段合成）。重复调用会打断上一次。
     *
     * 流式播放：按句切成短段，逐段「合成 → 播放」，首段几帧就出声。
     * 整段一次性 `generate` 会让长文本先合成十几秒才开播，听感是「点一下半天没反应」。
     *
     * @param speed 语速（1.0 正常）
     * @param speakerId Kokoro 音色编号（v1_1 为 0-102，见设置页音色表）
     * @param onDone 完成/失败回调（均在 IO 线程）
     */
    fun speak(
        context: Context,
        text: String,
        speed: Float = 1.0f,
        speakerId: Int = 0,
        onDone: ((Boolean) -> Unit)? = null,
    ): TtsPlayback {
        stop()
        val app = context.applicationContext
        val job = scope.launch {
            val ok = runCatching {
                if (text.isBlank()) return@runCatching true
                val tts = obtain(app)
                // generate(text, sid, speed) → GeneratedAudio(samples, sampleRate)
                val generate = ttsFindMethod(
                    tts.javaClass,
                    "generate",
                    String::class.java,
                    Int::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!,
                )
                // 流水线：合成协程提前把后续段合成好放进 Channel（预取 2 段），
                // 播放协程边播边取。合成比播放慢（RTF≈2.6），若串行则每段前要静默等合成，
                // 标点/换行处停顿被放大；流水线让播放与合成重叠，段间几乎无等待。
                // 预取缓冲从 2 提到 4：RTF≈2（合成比播放慢约 1 倍），缓冲越大，
                // 播放端越不容易"等合成"；首段短保证首字快，缓冲保证后续段连续。
                val channel = Channel<Pair<FloatArray, Int>>(capacity = 4)
                val producer =
                    launch {
                        try {
                            for (rawSegment in splitSentences(text.trim())) {
                                if (!currentCoroutineContext().isActive) break
                                // 按句判断语言：v1.1-zh 的中文音色（sid>=3）读英文会吞音/中文腔，
                                // 官方示例用英文音色 af_maple（sid=0）读中英混排。英文句切到英文音色，
                                // 中文句保留用户所选音色；混排时逐句各用最合适的音色。
                                val english = isMostlyEnglish(rawSegment)
                                // 中文 lexicon 无阿拉伯数字条目（实测 "2024" 被 OOV skipped），
                                // 中文句把数字转中文读法；英文句保留原数字交给 lexicon/espeak。
                                val segment = if (english) rawSegment else normalizeNumbers(rawSegment)
                                val sid = if (english && speakerId >= 3) ENGLISH_SPEAKER else speakerId
                                val audio = generate.invoke(tts, segment, sid, speed) ?: break
                                val rawSamples =
                                    audio.javaClass.getMethod("getSamples").invoke(audio) as? FloatArray
                                        ?: break
                                val rate =
                                    audio.javaClass.getMethod("getSampleRate").invoke(audio) as? Int
                                        ?: 24_000
                                // 压缩模型在标点/句尾生成的长静音：这是"标点与换行停顿太长"的直接来源。
                                val samples = compressSilence(rawSamples, rate)
                                if (samples.isNotEmpty()) channel.send(samples to rate)
                            }
                        } catch (_: CancellationException) {
                            // stop() 取消：正常退出。
                        } finally {
                            channel.close()
                        }
                    }
                // 播放协程：边播边取；playPcm 返回 false = 本段未念完就被 stop() 打断。
                for ((samples, rate) in channel) {
                    if (!currentCoroutineContext().isActive) break
                    if (!playPcm(samples, rate)) break
                }
                producer.cancel()
                true
            }.getOrElse {
                Timber.w(it, "tts speak failed")
                false
            }
            speaking.set(false)
            onDone?.invoke(ok)
        }
        activeJob = job
        speaking.set(true)
        return TtsPlayback { stop() }
    }

    /**
     * 切段策略（针对 RTF≈2：合成比播放慢约 1 倍）：
     * - 首段短（≈16 字）：模型预热后首段合成 <<1s，点一下很快出声，解决"反应慢"；
     * - 后续段中等（≈48 字）：段太少则每次合成等待都摊在句间，段太多则 AudioTrack
     *   反复重建。48 字配合预取缓冲 4，播放端基本不"等合成"；
     * - 就近在句号/分号/换行/逗号处断，读起来自然；标点后的长静音由
     *   [compressSilence] 统一压缩，不再靠切段规避。
     */
    private fun splitSentences(text: String): List<String> {
        val t = text.trim()
        if (t.length <= 24) return listOf(t)
        val out = mutableListOf<String>()
        var start = 0
        var first = true
        while (start < t.length) {
            val softTarget = if (first) 16 else 48
            val remaining = t.length - start
            if (remaining <= softTarget + 8) {
                val tail = t.substring(start).trim()
                if (tail.isNotEmpty()) out += tail
                break
            }
            // 在 [softTarget/2, softTarget] 窗口内从后往前找断点。
            val windowEnd = (start + softTarget).coerceAtMost(t.length)
            var cut = -1
            for (i in windowEnd - 1 downTo start + softTarget / 2) {
                if (t[i] in "。！？!?\n;；，,、") {
                    cut = i + 1
                    break
                }
            }
            if (cut < 0) cut = windowEnd
            val part = t.substring(start, cut).trim()
            if (part.isNotEmpty()) out += part
            start = cut
            first = false
        }
        return if (out.isEmpty()) listOf(t) else out
    }

    /**
     * 压缩 PCM 里的长静音：Kokoro 在句号/逗号/换行后生成的静音长达数百毫秒，
     * 是"标点与换行停顿太长"的直接来源。把超过 [keepMs] 的连续静音截短到 keepMs，
     * 首尾静音也裁掉，让段与段衔接紧凑；段内自然语气停顿（<keepMs）完全保留。
     */
    private fun compressSilence(
        samples: FloatArray,
        sampleRate: Int,
        threshold: Float = 0.012f,
        keepMs: Int = 110,
    ): FloatArray {
        val keepFrames = sampleRate * keepMs / 1000
        val out = FloatArray(samples.size)
        var w = 0
        var i = 0
        // 裁掉段首静音。
        while (i < samples.size && kotlin.math.abs(samples[i]) < threshold) i++
        var silenceRun = 0
        while (i < samples.size) {
            if (kotlin.math.abs(samples[i]) < threshold) {
                silenceRun++
                i++
                continue
            }
            // 遇到声音：先补回至多 keepFrames 的静音，再写声音样本。
            if (silenceRun > 0) {
                val keep = minOf(silenceRun, keepFrames)
                repeat(keep) { out[w++] = 0f }
                silenceRun = 0
            }
            out[w++] = samples[i++]
        }
        // 段尾静音不补（裁掉）。
        return if (w == samples.size) samples else out.copyOf(w)
    }

    /**
     * 判断一段文本是否以英文为主：统计英文字母与中日韩表意文字（CJK）数量，
     * 英文字符数 > 中文字符数即视为英文句。纯标点/数字不算英文，避免误判。
     * 这样中英混排里「I am learning 机器学习」判为英文句，用英文音色；
     * 「你好，这是 machine learning」判为中文句，用用户中文音色。
     */
    private fun isMostlyEnglish(text: String): Boolean {
        var latin = 0
        var cjk = 0
        for (ch in text) {
            when {
                ch in 'a'..'z' || ch in 'A'..'Z' -> latin++
                ch in '\u4E00'..'\u9FFF' -> cjk++
            }
        }
        return latin > 0 && latin > cjk
    }

    /**
     * 朗读前的数字归一化：中文 lexicon 里没有阿拉伯数字条目，
     * Kokoro 对「110」「123456」这类只能靠 espeak 兜底，中文语流里直接读不出来。
     * 这里把连续数字转成中文读法，任何模型都能正常念。
     *
     * 规则：
     * - 4 位且紧跟「年」按年份逐位读（2024年 → 二零二四年）；
     * - 5 位及以上按号码逐位读（110 → 一一零 这类长串，如手机号 18920240511）；
     * - 其余按数量读（110 → 一百一十、123456 → 十二万三千四百五十六）。
     */
    private fun normalizeNumbers(text: String): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (!c.isDigit()) {
                sb.append(c)
                i++
                continue
            }
            val start = i
            while (i < text.length && text[i].isDigit()) i++
            val run = text.substring(start, i)
            val yearStyle = run.length == 4 && i < text.length && text[i] == '年'
            sb.append(
                if (yearStyle || run.length >= 5) {
                    run.fold("") { acc, d -> acc + CN_DIGITS[d - '0'] }
                } else {
                    numberToCn(run.toLong())
                },
            )
        }
        return sb.toString()
    }

    /** 0–9999 转中文数量读法（一千零二十四、三百二十一）。调用方已保证 ≤4 位。 */
    private fun numberToCn(n: Long): String {
        if (n == 0L) return "零"
        val s = n.toString()
        val len = s.length
        val sb = StringBuilder()
        var zeroPending = false
        for (idx in s.indices) {
            val d = s[idx] - '0'
            if (d == 0) {
                zeroPending = true
                continue
            }
            if (zeroPending) {
                sb.append("零")
                zeroPending = false
            }
            sb.append(CN_DIGITS[d])
            sb.append(CN_UNITS[len - idx - 1])
        }
        // 中文里 10–19 念「十X」而非「一十X」。
        return if (sb.startsWith("一十")) sb.substring(1) else sb.toString()
    }

    /** 立即停止当前朗读（清空 AudioTrack + 取消合成协程）。 */
    fun stop() {
        activeJob?.cancel()
        activeJob = null
        activeTrack?.let { track ->
            runCatching {
                if (track.state == AudioTrack.STATE_INITIALIZED) track.stop()
                track.release()
            }
        }
        activeTrack = null
        speaking.set(false)
    }

    /** 释放 native TTS 模型（删除模型文件前调用）。lang 兼容旧调用，忽略。 */
    @JvmOverloads
    suspend fun unload(lang: TtsModelStore.Lang? = null) {
        stop()
        warmupJob?.cancel()
        warmupJob = null
        mutex.withLock {
            cachedTts?.let { tts ->
                runCatching { tts.javaClass.getMethod("release").invoke(tts) }
                    .onFailure { Timber.w(it, "tts release failed") }
            }
            cachedTts = null
            cachedKey = null
        }
    }

    /** 懒加载并缓存 TTS；模型路径变化时重建。 */
    private suspend fun obtain(context: Context): Any {
        val paths = TtsModelStore.paths(context)
            ?: throw IllegalStateException("Kokoro 朗读模型未就绪")
        val key = paths.entries.sortedBy { it.key }.joinToString(";") { "${it.key}=${it.value}" }
        cachedTts?.let { if (cachedKey == key) return it }
        return mutex.withLock {
            cachedTts?.let { if (cachedKey == key) return@withLock it }
            val tts = createTts(paths)
            cachedTts = tts
            cachedKey = key
            Timber.i("tts: Kokoro OfflineTts loaded")
            tts
        }
    }

    /** 反射构造：OfflineTts(AssetManager=null, OfflineTtsConfig)，Kokoro 单模型配置。 */
    private fun createTts(paths: Map<String, String>): Any {
        val clsTts = Class.forName("com.k2fsa.sherpa.onnx.OfflineTts")
        val clsCfg = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsConfig")
        val clsModelCfg = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsModelConfig")
        val clsKokoro = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig")

        val kokoro = clsKokoro.getDeclaredConstructor().newInstance()
        sherpaTrySetField(kokoro, "model", paths.getValue("model"))
        sherpaTrySetField(kokoro, "voices", paths.getValue("voices"))
        sherpaTrySetField(kokoro, "tokens", paths.getValue("tokens"))
        sherpaTrySetField(kokoro, "dataDir", paths.getValue("dataDir"))
        sherpaTrySetField(kokoro, "lexicon", paths.getValue("lexicon"))

        val modelCfg = clsModelCfg.getDeclaredConstructor().newInstance()
        sherpaTrySetField(modelCfg, "kokoro", kokoro)
        // RTF 随线程数显著下降（横评 2→8 线程：0.295→0.162）。手机多为 8 核，
        // 4 线程在性能与功耗间取平衡，合成更快 → 首字延迟与段间停顿都变小。
        sherpaTrySetField(modelCfg, "numThreads", 4)
        sherpaTrySetField(modelCfg, "debug", false)

        val cfg = clsCfg.getDeclaredConstructor().newInstance()
        // javap 确认字段名是 model（非 modelConfig）。
        sherpaTrySetField(cfg, "model", modelCfg)
        sherpaTrySetField(cfg, "maxNumSentences", 1)
        sherpaTrySetField(cfg, "silenceScale", 0.05f)

        // 绝对路径加载必须 assetManager = null（见 sherpa-onnx issue 2562，与 ASR 一致）。
        return try {
            clsTts.getDeclaredConstructor(AssetManager::class.java, clsCfg)
                .newInstance(null, cfg)
        } catch (_: Throwable) {
            clsTts.getDeclaredConstructor(clsCfg).newInstance(cfg)
        }
    }

    /**
     * AudioTrack 播放 float PCM。返回 false 表示本段未播完就被 [stop] 打断（activeTrack 被替换/释放）。
     * write 本身阻塞，播放保持实时：不会一次性把整段塞进 buffer 再等它播完。
     */
    private fun playPcm(samples: FloatArray, sampleRate: Int): Boolean {
        val pcm = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = (samples[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            pcm[i * 2] = v.toByte()
            pcm[i * 2 + 1] = (v.toInt() shr 8).toByte()
        }
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = maxOf(minBuf, pcm.size)
        val track = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
            bufferSize,
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE,
        )
        activeTrack = track
        track.play()
        var offset = 0
        while (offset < pcm.size) {
            // stop() 会把 activeTrack 置 null 并 release；这里检测到即停，不再往已释放的轨道写。
            if (activeTrack !== track) return false
            val n = track.write(pcm, offset, minOf(4096, pcm.size - offset))
            if (n <= 0) break
            offset += n
        }
        val drainMs = (samples.size / sampleRate.toFloat() * 1000f).toLong() + 120L
        try {
            Thread.sleep(drainMs.coerceIn(120L, 30_000L))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        runCatching {
            if (track.state == AudioTrack.STATE_INITIALIZED) track.stop()
            track.release()
        }
        if (activeTrack === track) activeTrack = null
        return activeTrack == null
    }
}
