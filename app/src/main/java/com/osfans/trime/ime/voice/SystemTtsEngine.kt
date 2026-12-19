/*
 * 系统 TTS 引擎：调用设备已安装的 Android TextToSpeech 引擎朗读。
 *
 * 与内置 Kokoro（OfflineTtsEngine）并列的第二套朗读后端。优势：
 *  - 合成在引擎侧完成，无本地 RTF 瓶颈（不再有「等合成」的停顿）；
 *  - 标点/换行停顿由引擎处理，通常更自然；
 *  - 中英混读取决于所选引擎（讯飞/Google/SherpaTTS/VoxSherpa 等均支持中文）。
 * 局限：依赖设备上装有可用的 TTS 引擎和中文语音数据，设置页提供检测与安装引导。
 *
 * TextToSpeech 初始化是异步的：首次 speak 时创建实例，onInit 成功后才真正朗读。
 * 实例复用（引擎变更才重建），避免每次朗读都初始化。
 */
package com.osfans.trime.ime.voice

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import android.widget.Toast
import com.osfans.trime.util.toast
import java.util.Locale

object SystemTtsEngine {
    private const val TAG = "SystemTts"
    private const val UTTERANCE_ID = "trime-system-tts"
    private val main = Handler(Looper.getMainLooper())

    /** TTS 引擎信息：显示名 + 包名。 */
    data class EngineInfo(val label: String, val packageName: String)

    /** 已知支持中文的引擎包名（用于列表标注，非硬性白名单）。 */
    private val ZH_HINT =
        setOf(
            "com.google.android.tts",
            "com.iflytek.speechsuite",
            "com.iflytek.tts",
            "com.xiaomi.mibrain.speech",
            "com.miui.voiceassist",
            "com.huawei.hiai",
            "com.huawei.vassistant",
            "com.honor.tts.engine",
            "com.heytap.speechassist",
            "com.vivo.multimedia.tts",
            "com.samsung.SMT",
            "org.woheller69.ttsengine", // SherpaTTS
            "org.nobody.multitts", // MultiTTS
            "com.github.jing332.tts_server_android", // tts-server-android
        )

    private var tts: TextToSpeech? = null
    private var currentEngine: String? = null
    private var initialized = false
    private var onDone: ((Boolean) -> Unit)? = null

    /** 枚举设备已安装的 TTS 引擎（Manifest 已声明 TTS_SERVICE 的 queries，Android 11+ 可见）。 */
    fun engines(context: Context): List<EngineInfo> {
        val pm = context.packageManager
        val intent = Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE)
        val services =
            runCatching {
                pm.queryIntentServices(intent, PackageManager.MATCH_ALL)
            }.getOrDefault(emptyList())
        return services
            .mapNotNull { ri ->
                val pkg = ri.serviceInfo?.packageName ?: return@mapNotNull null
                val label =
                    runCatching {
                        ri.serviceInfo.applicationInfo?.loadLabel(pm)?.toString()
                    }.getOrNull() ?: pkg
                EngineInfo(label, pkg)
            }
            .distinctBy { it.packageName }
            .sortedByDescending { it.packageName in ZH_HINT }
    }

    /** 引擎是否疑似支持中文（用于列表副标题；实际以 setLanguage 返回值为准）。 */
    fun likelySupportsChinese(packageName: String): Boolean = packageName in ZH_HINT

    /** 设备上是否装有至少一个 TTS 引擎。 */
    fun isAvailable(context: Context): Boolean = engines(context).isNotEmpty()

    /**
     * 朗读。engine 为空串/null 表示系统默认引擎。
     * 返回 true 表示「已接受朗读请求」（真正播报在 onInit 后异步进行）。
     */
    @JvmOverloads
    fun speak(
        context: Context,
        text: String,
        speed: Float = 1.0f,
        engine: String? = null,
        onDone: ((Boolean) -> Unit)? = null,
    ): Boolean {
        val app = context.applicationContext
        val wanted = engine?.takeIf { it.isNotEmpty() }
        this.onDone = onDone

        if (tts != null && currentEngine == wanted && initialized) {
            return speakNow(context, text, speed)
        }
        // 引擎变更或首次：释放旧实例后异步重建。
        releaseInternal()
        currentEngine = wanted
        initialized = false
        try {
            tts =
                TextToSpeech(
                    app,
                    { status ->
                        if (status != TextToSpeech.SUCCESS) {
                            main.post {
                                context.toast("系统朗读引擎初始化失败", Toast.LENGTH_SHORT)
                                onDone?.invoke(false)
                            }
                            return@TextToSpeech
                        }
                        val t = tts ?: return@TextToSpeech
                        t.setOnUtteranceProgressListener(
                            object : UtteranceProgressListener() {
                                override fun onStart(utteranceId: String?) {}
                                override fun onDone(utteranceId: String?) {
                                    main.post { onDone?.invoke(true) }
                                }
                                override fun onError(utteranceId: String?) {
                                    main.post { onDone?.invoke(false) }
                                }
                            },
                        )
                        initialized = true
                        val r = t.setLanguage(Locale.CHINESE)
                        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                            main.post {
                                context.toast("所选系统引擎缺少中文语音数据，请在系统设置里下载", Toast.LENGTH_SHORT)
                                onDone?.invoke(false)
                            }
                            initialized = false
                            return@TextToSpeech
                        }
                        speakNow(context, text, speed)
                    },
                    wanted ?: "",
                )
            return true
        } catch (t: Throwable) {
            Log.w(TAG, "system tts init failed", t)
            context.toast("系统朗读引擎不可用：${t.message ?: t.javaClass.simpleName}", Toast.LENGTH_SHORT)
            onDone?.invoke(false)
            return false
        }
    }

    private fun speakNow(context: Context, text: String, speed: Float): Boolean {
        val t = tts ?: return false
        if (!initialized) {
            context.toast("系统朗读引擎仍在初始化，请稍后再试", Toast.LENGTH_SHORT)
            return false
        }
        return try {
            t.setSpeechRate(speed.coerceIn(0.1f, 4.0f))
            val params =
                Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_PARAM_UTTERANCE_ID, UTTERANCE_ID)
                }
            t.speak(text, TextToSpeech.QUEUE_FLUSH, params, UTTERANCE_ID)
            true
        } catch (t: Throwable) {
            Log.w(TAG, "system tts speak failed", t)
            context.toast("系统朗读失败：${t.message ?: t.javaClass.simpleName}", Toast.LENGTH_SHORT)
            onDone?.invoke(false)
            false
        }
    }

    /** 停止当前朗读。 */
    fun stop() {
        tts?.stop()
    }

    /** 释放实例（设置页切换引擎/退出时调用）。 */
    fun release() = releaseInternal()

    private fun releaseInternal() {
        runCatching { tts?.shutdown() }
        tts = null
        initialized = false
    }

    /** 打开系统 TTS 设置页，做多级降级避免定制 ROM 抛 ActivityNotFoundException。 */
    fun openSystemSettings(context: Context) {
        val actions =
            listOf(
                "android.settings.TTS_SETTINGS", // Settings.ACTION_TTS_SETTINGS（部分 SDK 常量不暴露）
                Settings.ACTION_ACCESSIBILITY_SETTINGS,
                Settings.ACTION_SETTINGS,
            )
        for (action in actions) {
            try {
                context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return
            } catch (_: Throwable) {
                // 继续降级到下一个 action
            }
        }
        context.toast("无法打开系统朗读设置，请到 系统设置 → 无障碍/语言 中手动管理", Toast.LENGTH_SHORT)
    }
}
