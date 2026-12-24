/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.prefs.PreferenceDelegateFragment

class ClipboardSettingsFragment : PreferenceDelegateFragment(AppPrefs.defaultInstance().clipboard) {
    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        // 发现性提示：历史功能已内置，但入口藏在键盘布局里，普通用户找不到。
        screen.addPreference(
            Preference(screen.context).apply {
                key = "clipboard_open_hint"
                title = "如何打开剪贴板历史"
                summary =
                    "键盘「快捷工具」→「剪贴板」即可打开历史记录：每条可粘贴（粘贴后可选回键盘）、" +
                        "置顶、编辑、分享、离线翻译、朗读、收藏、删除。历史默认保留最近 10 条。"
                isSelectable = false
                isIconSpaceReserved = false
            },
        )
    }
}
