// SPDX-FileCopyrightText: 2026 BambooIME contributors
//
// SPDX-License-Identifier: GPL-3.0-or-later

package com.osfans.trime.actions.ocr

/**
 * 拍照识别的 native 入口。
 *
 * 推理在 [bamboo_ocr] 里用 onnxruntime 的 C API 做（模型 PP-OCRv6 small，Apache-2.0），
 * 运行时复用 APK 里已有的 `libonnxruntime.so`，所以没有额外的 AAR。
 */
internal object OcrNative {
    init {
        System.loadLibrary("onnxruntime")
        System.loadLibrary("bamboo_ocr")
    }

    /** 加载 det/rec 两个模型；clsPath 可为空串（未装方向模型）；返回是否成功。 */
    external fun nativeInit(detPath: String, recPath: String, clsPath: String): Boolean

    /** 传字典（第 0 项留空给 CTC blank）。 */
    external fun nativeSetAlphabet(chars: Array<String>): Boolean

    /**
     * 下发运行选项：det 最大面积（档位）+ 方向分类 / CTC beam search / 倾斜矫正三个开关。
     */
    external fun nativeSetOptions(
        maxArea: Float,
        useCls: Boolean,
        useBeam: Boolean,
        useDeskew: Boolean,
    )

    /**
     * 识别一张 RGB 图（[pixels] 是三字节一像素的 RGB 数据，长度 = width*height*3）。
     * 返回按行拼接的文本；没认出来时返回 null。
     */
    external fun nativeRecognize(pixels: ByteArray, width: Int, height: Int, single: Boolean): String?

    /** 调整识别阈值：置信度下限、det 概率阈值、框均分下限（0..1，非法值会被忽略）。 */
    external fun nativeSetThresholds(confidence: Float, det: Float, boxScore: Float): Boolean

    external fun nativeRelease()
}
