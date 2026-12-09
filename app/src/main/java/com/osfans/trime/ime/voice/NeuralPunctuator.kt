/*
 * 神经自动标点：用 sherpa-onnx 的 OfflinePunctuation（CT-Transformer 中英标点模型）
 * 在识别定稿时补全句中与句末标点。独立于语音引擎，与 SpeechPunctuator（启发式）
 * 互斥：启用且模型就绪时接管补标点，否则回退启发式。
 *
 * 模型只从应用私有 filesDir/punct/ 加载（PunctuationModels）；绝对路径加载时
 * AssetManager 必须为 null（sherpa-onnx issue 2562，与 OfflineSherpaEngine 一致）。
 * native 库由 OfflinePunctuation 的静态块触发 System.loadLibrary("sherpa-onnx-jni")。
 */
package com.osfans.trime.ime.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflinePunctuation
import com.k2fsa.sherpa.onnx.OfflinePunctuationConfig
import com.k2fsa.sherpa.onnx.OfflinePunctuationModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

object NeuralPunctuator {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    /** 串行化 addPunctuation 调用，避免取消/重入时两个 native 调用并发。 */
    private val callMutex = Mutex()

    @Volatile
    private var punct: OfflinePunctuation? = null

    /** 后台预加载：模型未落盘则跳过；已加载则直接返回。 */
    fun ensureLoaded(context: Context) {
        synchronized(lock) { if (punct != null) return }
        scope.launch { load(context) }
    }

    /** native 构造放 IO 协程；加载完成后才写入 volatile 指针。 */
    private fun load(context: Context) {
        val model = PunctuationModels.modelFile(context)
        if (!model.isFile || model.length() != PunctuationModels.MODEL_SIZE) return
        val created = runCatching {
            OfflinePunctuation(
                null,
                OfflinePunctuationConfig(
                    OfflinePunctuationModelConfig(model.absolutePath, 2, false, "cpu"),
                ),
            )
        }.getOrNull()
        if (created == null) {
            Timber.w("punct model load failed: %s", model.absolutePath)
            return
        }
        synchronized(lock) {
            if (punct == null) punct = created else created.release()
        }
        Timber.i("punct model loaded: %s", model.absolutePath)
    }

    /**
     * 为定稿文本补标点。
     * 模型未加载时返回 null（调用方回退启发式）；已加载则同步调用——模型已预热，
     * 单次调用在毫秒级，且调用方把本方法放在 IO 协程里，不阻塞主线程。
     */
    suspend fun punctuate(context: Context, text: String): String? {
        val p = synchronized(lock) { punct }
        if (p == null) {
            ensureLoaded(context)
            return null
        }
        return callMutex.withLock {
            runCatching { p.addPunctuation(text) }.getOrNull() ?: text
        }
    }

    /** 释放 native 资源；设置页卸载 / 重装模型时调用。 */
    fun release() {
        val old = synchronized(lock) {
            val p = punct
            punct = null
            p
        }
        old?.release()
    }
}
