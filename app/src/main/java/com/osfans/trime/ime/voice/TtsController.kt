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
        if (!OfflineTtsEngine.isAvailable()) {
            context.toast("当前设备不支持离线朗读（需 Android 9+ / arm64）", Toast.LENGTH_SHORT)
            return false
        }
        if (!OfflineTtsEngine.isReady(context)) {
            context.toast("朗读模型未就绪，请到设置 → 本地语音识别 → 朗读模型下载", Toast.LENGTH_SHORT)
            return false
        }
        return try {
            val speed = LocalVoiceSettings.ttsSpeed(context)
            OfflineTtsEngine.speak(context, clean, speed = speed, onDone = onDone)
            true
        } catch (t: Throwable) {
            Timber.w(t, "tts speak controller failed")
            context.toast("朗读失败：${t.message ?: t.javaClass.simpleName}", Toast.LENGTH_SHORT)
            false
        }
    }

    /** 设置页测试用：忽略总闸（临时允许），仅检查引擎与模型。 */
    fun speakForTest(context: Context, text: String): Boolean {
        val clean = text.trim().ifEmpty { "你好，这是离线朗读测试。" }
        if (!OfflineTtsEngine.isAvailable() || !OfflineTtsEngine.isReady(context)) {
            context.toast("朗读模型未就绪或未下载", Toast.LENGTH_SHORT)
            return false
        }
        return try {
            OfflineTtsEngine.speak(context, clean, speed = LocalVoiceSettings.ttsSpeed(context))
            true
        } catch (t: Throwable) {
            Timber.w(t, "tts test failed")
            context.toast("朗读测试失败：${t.message ?: t.javaClass.simpleName}", Toast.LENGTH_SHORT)
            false
        }
    }
}
