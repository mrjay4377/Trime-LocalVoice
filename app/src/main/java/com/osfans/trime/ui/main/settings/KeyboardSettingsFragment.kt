/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.content.Context
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.prefs.PreferenceDelegateFragment
import com.osfans.trime.ime.bar.QuickPhraseStore
import com.osfans.trime.ime.keyboard.KeyboardLayoutState
import com.osfans.trime.ime.keyboard.KeyboardWindow
import com.osfans.trime.ime.voice.LocalVoiceSettings
import kotlinx.coroutines.launch

class KeyboardSettingsFragment : PreferenceDelegateFragment(AppPrefs.defaultInstance().keyboard) {

    private var keySizePreference: Preference? = null

    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        screen.findPreference<Preference>("custom_sound_effect_name")?.apply {
            setOnPreferenceClickListener {
                lifecycleScope.launch {
                    SoundEffectPickerDialog.build(lifecycleScope, requireContext())
                        .show()
                }
                true
            }
        }

        val ctx = requireContext()
        screen.addPreference(
            SwitchPreferenceCompat(ctx).apply {
                key = "quick_tools_on"
                title = "键盘快捷工具条"
                summary = "工具栏显示「快捷工具」按钮：常用语、翻译/朗读/识字"
                isIconSpaceReserved = false
                isChecked = LocalVoiceSettings.isQuickToolsOn(ctx)
                setOnPreferenceChangeListener { _, value ->
                    LocalVoiceSettings.setQuickToolsOn(ctx, value == true)
                    true
                }
            },
        )
        screen.addPreference(
            Preference(ctx).apply {
                key = "quick_phrases_manage"
                title = "常用语管理（快捷工具条）"
                summary = "每行一条，最多 30 条 · 在键盘「快捷工具」里点一下即上屏"
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    // 设置页是 Activity，有主题有 token，直接 show 即可。
                    QuickPhraseStore.buildEditor(ctx).show()
                    true
                }
            },
        )
        screen.addPreference(
            Preference(ctx).apply {
                key = "key_size_percent_manage"
                title = "按键高度"
                summary = keySizeSummary(ctx)
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    showKeySizePicker(ctx)
                    true
                }
            }.also { keySizePreference = it },
        )
    }

    /** 按键高度档位：点击弹单选，选完立即重建当前键盘，行高马上生效。 */
    private fun showKeySizePicker(ctx: Context) {
        val options = listOf(85, 100, 115, 130)
        val labels =
            options.map { percent ->
                when (percent) {
                    85 -> "85%（更小）"
                    100 -> "100%（标准）"
                    115 -> "115%（较大）"
                    else -> "130%（最大）"
                }
            }
        val current = KeyboardLayoutState.keySizePercent(ctx)
        val checked = options.indexOf(current).coerceAtLeast(0)
        AlertDialog.Builder(ctx)
            .setTitle("按键高度")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                KeyboardLayoutState.setKeySizePercent(ctx, options[which])
                KeyboardWindow.requestRebuildForSize()
                keySizePreference?.summary = keySizeSummary(ctx)
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun keySizeSummary(ctx: Context): String {
        val v = KeyboardLayoutState.keySizePercent(ctx)
        val label =
            when (v) {
                85 -> "更小"
                100 -> "标准"
                115 -> "较大"
                else -> "最大"
            }
        return "当前 $v%（$label）· 点击调整"
    }
}
