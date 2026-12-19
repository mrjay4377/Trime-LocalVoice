/*
 * 朗读统一入口：各触发点（选中文本 / 候选长按 / 识别结果 / 翻译结果）共用。
 * 负责：就绪检查、引擎可用性判断、用户提示、打断上一次朗读。
 */
package com.osfans.trime.ime.voice

import android.content.Context
import android.widget.Toast
import com.osfans.trime.util.toast
import timber.log.Timber

object TtsController {
    /** 朗读开关总闸（设置页控制）。 */
    @JvmStatic
    fun speak(context: Context, text: String, onDone: ((Boolean) -> Unit)? = null): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        if (!LocalVoiceSettings.isTtsEnabled(context)) {
            context.toast("朗读已在设置里关闭（设置 → 本地语音识别 → 朗读）", Toast.LENGTH_SHORT)
            return false
        }
        return try {
            val speed = LocalVoiceSettings.ttsSpeed(context)
            // 系统 TTS 引擎：调用设备已装引擎，无本地合成等待。
            if (LocalVoiceSettings.ttsEngine(context) == "system") {
                if (SystemTtsEngine.engines(context).isEmpty()) {
                    context.toast("设备未安装系统朗读引擎，请到设置 → 朗读 → 安装引导", Toast.LENGTH_SHORT)
                    return false
                }
                return SystemTtsEngine.speak(
                    context,
                    clean,
                    speed = speed,
                    engine = LocalVoiceSettings.systemTtsEngine(context),
                    onDone = onDone,
                )
            }
            // 内置 Kokoro 离线模型。
            if (!OfflineTtsEngine.isAvailable()) {
                context.toast("当前设备不支持离线朗读（需 Android 9+ / arm64）", Toast.LENGTH_SHORT)
                return false
            }
            if (!OfflineTtsEngine.isAnyReady(context)) {
                context.toast("朗读模型未就绪，请到设置 → 本地语音识别 → 朗读模型下载", Toast.LENGTH_SHORT)
                return false
            }
            val speaker = LocalVoiceSettings.ttsSpeaker(context)
            OfflineTtsEngine.speak(context, clean, speed = speed, speakerId = speaker, onDone = onDone)
            true
        } catch (t: Throwable) {
            Timber.w(t, "tts speak controller failed")
            context.toast("朗读失败：${t.message ?: t.javaClass.simpleName}", Toast.LENGTH_SHORT)
            false
        }
    }

    /** 设置页测试用：忽略总闸（临时允许），仅检查引擎与对应语言模型。 */
    @JvmOverloads
    fun speakForTest(context: Context, text: String, lang: TtsModelStore.Lang = TtsModelStore.Lang.ZH): Boolean {
        val clean = text.trim().ifEmpty { "你好，这是离线朗读测试。" }
        return try {
            if (LocalVoiceSettings.ttsEngine(context) == "system") {
                if (SystemTtsEngine.engines(context).isEmpty()) {
                    context.toast("设备未安装系统朗读引擎，请到设置 → 朗读 → 安装引导", Toast.LENGTH_SHORT)
                    return false
                }
                return SystemTtsEngine.speak(
                    context,
                    clean,
                    speed = LocalVoiceSettings.ttsSpeed(context),
                    engine = LocalVoiceSettings.systemTtsEngine(context),
                )
            }
            if (!OfflineTtsEngine.isAvailable() || !OfflineTtsEngine.isReady(context, lang)) {
                context.toast("${lang.label}朗读模型未就绪或未下载", Toast.LENGTH_SHORT)
                return false
            }
            OfflineTtsEngine.speak(
                context,
                clean,
                speed = LocalVoiceSettings.ttsSpeed(context),
                speakerId = LocalVoiceSettings.ttsSpeaker(context),
            )
            true
        } catch (t: Throwable) {
            Timber.w(t, "tts test failed")
            context.toast("朗读测试失败：${t.message ?: t.javaClass.simpleName}", Toast.LENGTH_SHORT)
            false
        }
    }

    /** 停止当前朗读（两套引擎都停），供生命周期/打断调用。 */
    @JvmStatic
    fun stop() {
        runCatching { OfflineTtsEngine.stop() }
        runCatching { SystemTtsEngine.stop() }
    }
}
