/*
 * 自适应底噪 / 静音判定门（EnergyPauseGate）。
 *
 * 算法源自 ASRInput（MIT）与 CyIME SpeechSegmentation.SpeechEnergyGate（MIT），
 * 借鉴其「持续学习环境底噪、用动态阈值判断安静」的思路，替换本支锁定语音里
 * 固定电平 0.02f 的粗糙判定。
 *
 * 针对本支做了两处适配：
 * 1. 本支 AudioRecorder 每 200ms 回调一次（CYIME 是 32ms 一帧），故历史窗口
 *    从 125 帧缩到 20 帧（约 4 秒），更新周期从 8 帧改为 4 帧（约 0.8 秒）。
 * 2. 本支没有接入 sherpa VAD，去掉 vadSpeech / speaking 入参，纯用 RMS 历史
 *    的尾段是否持续安静来估计底噪；因此只输出「当前帧是否安静」，
 *    不过滤、不改写 PCM，识别引擎仍拿到完整原始音频。
 */
package com.osfans.trime.ime.voice

import java.util.ArrayDeque
import kotlin.math.max
import kotlin.math.min

internal class SpeechEnergyGate {
    /** 最近若干帧的原始 RMS（0..1）。 */
    private val recent = ArrayDeque<Float>()

    /** 估计的环境底噪，只在确认尾段持续安静时缓慢下调。 */
    private var floor = 0.0001f

    /** 语音与底噪的对比阈值，平滑更新，避免突发噪声抬高门限。 */
    private var contrast = 0f

    private var frames = 0

    /**
     * 传入当前块的原始 RMS，返回这一帧是否算「安静」。
     * 阈值 = max(底噪 × 1.6, 动态对比)，并夹在 [0.0001, 0.5]。
     */
    fun quiet(rms: Float): Boolean {
        recent.addLast(rms)
        // 20 帧 × 200ms ≈ 4 秒历史，足够覆盖一句话的长度。
        if (recent.size > 20) recent.removeFirst()
        frames++

        if (recent.size >= 8 && frames % 4 == 0) {
            val sorted = recent.sorted()
            val low = sorted[((sorted.size - 1) * 0.15).toInt()]
            val high = sorted[((sorted.size - 1) * 0.85).toInt()]
            // 只有高能量明显高于低能量（存在语音动态范围）时才计算对比阈值；
            // 全程安静时 high≈low，target 归零，避免把底噪当成语音。
            val target =
                if (high > max(low * 2.5f, 0.0004f)) {
                    min(high * 0.24f, low + (high - low) * 0.15f)
                } else {
                    0f
                }
            contrast = contrast * 0.65f + target * 0.35f

            // 最近 8 帧（约 1.6 秒）都接近底噪时，用其中位偏低的帧刷新 floor。
            val tail: List<Float> = recent.toList().takeLast(8).sorted()
            if (tail[6] <= max(0.0002f, tail[1] * 1.5f)) {
                floor = floor * 0.75f + tail[3] * 0.25f
            }
        }

        return rms < max(floor * 1.6f, contrast).coerceIn(0.0001f, 0.5f)
    }
}
