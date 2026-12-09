/*
 * SPDX-FileCopyrightText: 2015 - 2024 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

interface KeyboardActionListener {
    /**
     * Called when the user presses a key. This is sent before the [.onKey] is called. For
     * keys that repeat, this is only called once.
     *
     * @param keyEventCode the unicode of the key being pressed. If the touch is not on a valid key,
     * the value will be zero.
     */
    fun onPress(keyEventCode: Int)

    /**
     * Called when the finger leaves a key. This fires for every release, including
     * the release that ends a long press or a swipe, so press-and-hold actions can
     * be finished here instead of waiting for a second tap.
     */
    fun onRelease(keyEventCode: Int) {}

    /** Called when the touch sequence is cancelled (finger slid away, system interrupt). */
    fun onCancel() {}

    /** 长按空格触发语音（设置项「长按空格语音」开启时由 KeyView 调用）。 */
    fun onSpaceVoice() {}

    /** 长按空格进入「锁定语音」（松手不结束，说完自动停止）。默认回退到普通按住说话。 */
    fun onSpaceVoiceLock() = onSpaceVoice()

    /** 锁定语音是否正在进行；KeyView 据此把用于「结束录音」的那次空格短按吞掉。 */
    fun isVoiceLockActive(): Boolean = false

    fun onAction(action: KeyAction)

    /**
     * Send a key press to the listener.
     *
     * @param keyEventCode this is the key that was pressed
     * @param metaState the codes for all the possible alternative keys with the primary code being the
     * first. If the primary key code is a single character such as an alphabet or number or
     * symbol, the alternatives will include other characters that may be on the same key or
     * adjacent keys. These codes are useful to correct for accidental presses of a key adjacent
     * to the intended key.
     */
    fun onKey(
        keyEventCode: Int,
        metaState: Int,
    )

    /**
     * Sends a sequence of characters to the listener.
     *
     * @param input the sequence of characters to be displayed.
     */
    fun onText(input: String)
}
