/*
 * 离线朗读引擎：sherpa-onnx piper-zh_CN VITS（反射调用，与 OfflineSherpaEngine 同模式）。
 *
 * 全程本地：模型由 TtsModelStore 管理，运行时不联网。合成走 native（同一份
 * libsherpa-onnx-jni.so + ORT core，无需新增 so），播放走 Android AudioTrack。
 * 反射是为兼容 sherpa 版本间 Kotlin/Java 签名差异，并让宿主 minSdk 21 保持可用
 * （TTS 实际需要 API 21+ AudioTrack，native 由 isAvailable 门槛判断）。
 */
package com.osfans.trime.ime.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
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

    private val speaking = AtomicBoolean(false)

    val isSpeaking: Boolean get() = speaking.get()

    /** 引擎可用：类存在 + Android 9+（与翻译/推理一致的门槛）。 */
    fun isAvailable(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            runCatching { Class.forName("com.k2fsa.sherpa.onnx.OfflineTts") }.isSuccess

    /** 模型就绪（懒判断，不加载 native）。 */
    fun isReady(context: Context): Boolean = isAvailable() && TtsModelStore.isReady(context)

    /**
     * 朗读一段文字。重复调用会打断上一次。
     * @param speed 语速（1.0 正常）
     * @param speakerId 说话人编号（单说话人模型恒为 0）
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
                val audio = generate.invoke(tts, text, speakerId, speed) ?: return@runCatching false
                val samples = audio.javaClass.getMethod("getSamples").invoke(audio) as? FloatArray
                    ?: return@runCatching false
                val sampleRate = audio.javaClass.getMethod("getSampleRate").invoke(audio) as? Int
                    ?: return@runCatching false
                if (samples.isEmpty()) return@runCatching false
                playPcm(samples, sampleRate)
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

    /** 释放 native TTS 模型（删除模型文件前调用）。 */
    suspend fun unload() {
        stop()
        mutex.withLock {
            val tts = cachedTts
            cachedTts = null
            cachedKey = null
            if (tts != null) {
                runCatching {
                    tts.javaClass.getMethod("release").invoke(tts)
                }.onFailure { Timber.w(it, "tts release failed") }
            }
        }
    }

    /** 懒加载并缓存 TTS；模型路径或内容变化时重建。 */
    private suspend fun obtain(context: Context): Any {
        val paths = TtsModelStore.paths(context)
            ?: throw IllegalStateException("朗读模型未就绪")
        val key = buildString {
            paths.entries.sortedBy { it.key }.forEach { append(it.key).append('=').append(it.value).append(';') }
        }
        cachedTts?.let { if (cachedKey == key) return it }
        return mutex.withLock {
            cachedTts?.let { if (cachedKey == key) return@withLock it }
            val tts = createTts(context, paths)
            cachedTts = tts
            cachedKey = key
            Timber.i("tts: OfflineTts loaded")
            tts
        }
    }

    /** 反射构造：OfflineTts(AssetManager=null, OfflineTtsConfig)。 */
    private fun createTts(context: Context, paths: Map<String, String>): Any {
        val clsTts = Class.forName("com.k2fsa.sherpa.onnx.OfflineTts")
        val clsCfg = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsConfig")
        val clsModelCfg = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsModelConfig")
        val clsVits = Class.forName("com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig")

        val vits = clsVits.getDeclaredConstructor().newInstance()
        sherpaTrySetField(vits, "model", paths.getValue("model"))
        sherpaTrySetField(vits, "tokens", paths.getValue("tokens"))
        sherpaTrySetField(vits, "lexicon", paths.getValue("lexicon"))

        val modelCfg = clsModelCfg.getDeclaredConstructor().newInstance()
        sherpaTrySetField(modelCfg, "vits", vits)
        sherpaTrySetField(modelCfg, "numThreads", 2)
        sherpaTrySetField(modelCfg, "debug", false)

        val cfg = clsCfg.getDeclaredConstructor().newInstance()
        // 字段名是 model（不是 modelConfig），javap 确认：OfflineTtsConfig.model: OfflineTtsModelConfig
        sherpaTrySetField(cfg, "model", modelCfg)
        sherpaTrySetField(cfg, "ruleFsts", paths["fst"].orEmpty())
        sherpaTrySetField(cfg, "maxNumSentences", 1)
        // 合成单句，避免长文本分句带来的额外延迟。
        sherpaTrySetField(cfg, "silenceScale", 0.05f)

        // 绝对路径加载必须 assetManager = null（见 sherpa-onnx issue 2562，与 ASR 一致）。
        return try {
            clsTts.getDeclaredConstructor(android.content.res.AssetManager::class.java, clsCfg)
                .newInstance(null, cfg)
        } catch (_: Throwable) {
            clsTts.getDeclaredConstructor(clsCfg).newInstance(cfg)
        }
    }

    /** AudioTrack 播放 float PCM。 */
    private fun playPcm(samples: FloatArray, sampleRate: Int) {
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
            // 播放期间用户可能点停止（activeTrack 会被置空并 release），及时退出写入循环。
            if (activeTrack !== track) return
            val n = track.write(pcm, offset, minOf(4096, pcm.size - offset))
            if (n <= 0) break
            offset += n
        }
        // 等播放完再 release，否则尾音被截断。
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
    }
}
