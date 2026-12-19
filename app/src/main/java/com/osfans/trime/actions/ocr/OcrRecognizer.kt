// SPDX-FileCopyrightText: 2026 Rime community
//
// SPDX-License-Identifier: GPL-3.0-or-later

package com.osfans.trime.actions.ocr

import android.content.Context
import android.graphics.Bitmap
import com.osfans.trime.ime.voice.LocalVoiceSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 拍照识别的 Kotlin 侧封装：加载模型、把 Bitmap 转成 RGB 缓冲、调用 native。
 *
 * 线程：`recognize()` 会阻塞（det + rec 推理，几十到几百毫秒），只能在后台线程调。
 * 模型只加载一次，之后常驻；[release] 用于低内存时释放。
 *
 * 首次 [ensureReady] 会触发模型下载（约 31MB，后台线程），进度经
 * [OcrModelStore.downloadProgress] 上报。
 */
object OcrRecognizer {
    /** 识别前图片长边上限：超过就等比降采样，防止输入法进程 OOM 白屏。 */
    private const val MAX_RECOGNIZE_SIDE = 1280

    private val lock = Any()

    @Volatile
    private var ready = false

    private var signature: String? = null

    /** 最近一次失败的原因，给 UI 提示用。 */
    @Volatile
    var lastError: String? = null
        private set

    /** 是否可用（模型已加载或可以加载）。 */
    fun isReady(): Boolean = ready

    /**
     * 确保模型已加载。多次调用只真正加载一次；模型文件变了会重新加载。
     */
    fun ensureReady(context: Context): Boolean =
        synchronized(lock) {
            // 英文词间空格后处理依赖 assets 词表，随模型初始化一次性加载。
            OcrTextPostprocess.init(context)
            val entry =
                try {
                    OcrModelStore.ensureInstalled(context)
                } catch (error: Throwable) {
                    Timber.w(error, "ocr: install models failed")
                    lastError = "模型文件缺失"
                    return false
                }
            if (!entry.ready) {
                lastError = "识别模型未下载，点一次拍照会重试"
                return false
            }
            // 方向模型可选：开启开关时尝试就绪（失败不影响主链路）。
            var clsPath = ""
            if (OcrPrefs.useCls && OcrModelStore.ensureCls(context)) {
                clsPath = entry.cls.absolutePath
            }
            val clsFlag = if (clsPath.isEmpty()) "none" else entry.cls.length().toString()
            val sign = "${entry.det.absolutePath}|${entry.det.length()}|${entry.rec.length()}|$clsFlag"
            if (ready && sign == signature) {
                applyOptions()
                return true
            }

            if (ready) {
                runCatching { OcrNative.nativeRelease() }
                ready = false
            }
            val alphabet =
                try {
                    // 第 0 项留给 CTC blank。V6 字典 18708 行 + 末尾换行，
                    // 模型输出 18710 类 = 1(blank) + 18709，所以必须按 "\n" 切分、
                    // **保留末尾那个空行**；用 readLines() 会把它丢掉，少一类，
                    // C++ 侧类别校验不过就直接返回空。
                    arrayListOf("").apply {
                        addAll(entry.chars.readText(Charsets.UTF_8).split("\n"))
                    }.toTypedArray()
                } catch (error: Throwable) {
                    Timber.w(error, "ocr: read alphabet failed")
                    lastError = "字典读取失败"
                    return false
                }
            if (alphabet.size < 2) {
                lastError = "字典为空"
                return false
            }
            val ok =
                runCatching {
                    OcrNative.nativeInit(entry.det.absolutePath, entry.rec.absolutePath, clsPath) &&
                        OcrNative.nativeSetAlphabet(alphabet)
                }.getOrElse { error ->
                    Timber.w(error, "ocr: native init failed")
                    false
                }
            if (!ok) {
                lastError = "识别模型加载失败"
                return false
            }
            signature = sign
            ready = true
            applyThresholds()
            applyOptions()
            lastError = null
            Timber.d("ocr: models ready, ${alphabet.size} chars")
            true
        }

    /**
     * 识别一张图（已经在调用方裁好取景框）。返回按行拼接的文本，没认出来返回 null。
     */
    fun recognize(bitmap: Bitmap, single: Boolean = false): String? {
        if (!ready) {
            lastError = "识别模型未就绪"
            return null
        }
        // 全屏取景 / 相册整图可能到 2000px 以上：Kotlin 侧 RGB 缓冲(w*h*4) + native 侧 det/rec
        // 中间张量叠加，输入法进程内存紧张时极易 OOM，进程被杀后表现为「识别完整个屏幕白屏」。
        // 识别前把长边压到 MAX_RECOGNIZE_SIDE，从根上限制峰值内存；文字识别在这个尺度足够清晰。
        val source = downscaleIfNeeded(bitmap)
        val width = source.width
        val height = source.height
        if (width <= 0 || height <= 0) return null
        val argb = IntArray(width * height)
        source.getPixels(argb, 0, width, 0, 0, width, height)
        val rgb = ByteArray(width * height * 3)
        var index = 0
        for (color in argb) {
            rgb[index++] = (color shr 16).toByte()
            rgb[index++] = (color shr 8).toByte()
            rgb[index++] = color.toByte()
        }
        val raw = runCatching { OcrNative.nativeRecognize(rgb, width, height, single) }
            .getOrElse { error ->
                Timber.w(error, "ocr: recognize failed")
                lastError = "识别失败"
                return null
            } ?: return null
        var processed = raw
        if (OcrPrefs.autoSpace) {
            processed = OcrTextPostprocess.autoSpace(processed)
            // PP-OCR 中文字典没有空格 token，英文单词会粘在一起；用词表分词补回词间空格。
            processed = OcrTextPostprocess.restoreEnglishSpaces(processed)
        }
        if (OcrPrefs.traditionalOutput) processed = OcrTextPostprocess.toTraditional(processed)
        return processed
    }

    /**
     * 识别前限制图片长边：超限时按比例缩到 [MAX_RECOGNIZE_SIDE]，控制 RGB 缓冲和 native
     * 张量的峰值内存。返回原图（未创建新 Bitmap）当不需要缩放，避免无谓开销。
     */
    private fun downscaleIfNeeded(bitmap: Bitmap): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= MAX_RECOGNIZE_SIDE) return bitmap
        val ratio = MAX_RECOGNIZE_SIDE.toFloat() / longest
        val targetW = maxOf(1, (bitmap.width * ratio).toInt())
        val targetH = maxOf(1, (bitmap.height * ratio).toInt())
        return runCatching {
            Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        }.getOrElse { error ->
            Timber.w(error, "ocr: downscale failed, use original")
            bitmap
        }
    }

    /** 把设置页的运行选项下发给 native（模型加载后或切换开关后都能调）。 */
    fun applyOptions() {
        runCatching {
            // v157：强制回到 v146 的纯贪心识别行为。
            // v147 引入的 cls(方向分类)/beam search/deskew 三个增强会让部分图识别结果为空
            // （用户实测退回 v147 也不行，而 v147 相对 v146 唯一的识别差异就是这三个增强）。
            // 用户明确要求「以 146 的代码修复」，故这里恒定为 false。
            // 注意：老用户偏好里三项已存为 true，改默认值无效，必须在下发处强制。
            OcrNative.nativeSetOptions(
                OcrPrefs.detMaxArea,
                false, // useCls
                false, // useBeamSearch
                false, // useDeskew
            )
        }.onFailure { Timber.w(it, "ocr: applyOptions failed") }
    }

    /** 把设置页里的三个阈值下发给 native（模型加载前后都能调）。 */
    fun applyThresholds() {
        runCatching {
            OcrNative.nativeSetThresholds(
                OcrPrefs.confidence,
                OcrPrefs.detThreshold,
                OcrPrefs.boxScore,
            )
        }.onFailure { Timber.w(it, "ocr: applyThresholds failed") }
    }

    // ---- 驻留生命周期（与语音 / 翻译同一套档位语义）----
    // -1 常驻；-2 跟随键盘（面板挂上预热 / 隐藏延迟卸载）；0 用完即卸；>0 空闲 N 分钟后卸载。
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var unloadJob: Job? = null

    /** 取消待执行的空闲卸载（面板再次挂上 / 再次识别 / 切换策略）。 */
    fun cancelScheduledUnload() {
        unloadJob?.cancel()
        unloadJob = null
    }

    /** 面板挂上：取消待卸载；跟随键盘档在模型已安装时后台预热（不触发下载）。 */
    fun onPanelShown(context: Context) {
        val ctx = context.applicationContext
        cancelScheduledUnload()
        if (OcrPrefs.keepAliveMinutes != LocalVoiceSettings.MODE_FOLLOW_KEYBOARD) return
        // 只在已下载的模型上预热：键盘弹出时突然下 31MB 会打扰用户，
        // 下载仍由「拍照识字」面板的 warmupModel 负责。
        if (!OcrModelStore.entry(ctx).ready) return
        scope.launch { runCatching { ensureReady(ctx) }.onFailure { Timber.w(it, "ocr: prewarm failed") } }
    }

    /** 面板隐藏：仅「跟随键盘」档安排延迟卸载，复用语音的关闭延迟值。 */
    fun onPanelHidden(context: Context) {
        if (OcrPrefs.keepAliveMinutes != LocalVoiceSettings.MODE_FOLLOW_KEYBOARD) return
        val delayMs = LocalVoiceSettings.unloadDelayMinutes(context).toLong() * 60_000L
        unloadJob =
            scope.launch {
                delay(delayMs)
                release()
                Timber.d("ocr: model unloaded after idle follow-keyboard")
            }
    }

    /** 一次识别完成后按档位调度卸载（0 用完即卸 / >0 空闲 N 分钟）。 */
    fun onRecognized(context: Context) {
        val minutes = OcrPrefs.keepAliveMinutes
        cancelScheduledUnload()
        when {
            minutes == -1 || minutes == LocalVoiceSettings.MODE_FOLLOW_KEYBOARD -> Unit
            minutes == 0 -> release()
            minutes > 0 -> {
                unloadJob =
                    scope.launch {
                        delay(minutes.toLong() * 60_000L)
                        release()
                        Timber.d("ocr: model unloaded after idle $minutes min")
                    }
            }
        }
    }

    /** 设置页切档：取消计时并释放，下次按新档位重新预热。 */
    fun onPolicyChanged() {
        cancelScheduledUnload()
        release()
    }

    /** 输入法服务销毁：立即释放，不留常驻 native 会话。 */
    fun shutdown() {
        cancelScheduledUnload()
        release()
    }

    fun release() {
        synchronized(lock) {
            if (!ready) return
            runCatching { OcrNative.nativeRelease() }
            ready = false
            signature = null
        }
    }
}
