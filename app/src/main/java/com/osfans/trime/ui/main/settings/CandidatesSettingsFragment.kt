/*
 * SPDX-FileCopyrightText: 2015 - 2024 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import androidx.navigation.fragment.findNavController
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.prefs.PreferenceDelegateFragment
import com.osfans.trime.ime.candidates.rerank.ContextCandidateReranker
import com.osfans.trime.ime.voice.GrammarModelStore
import com.osfans.trime.ime.voice.LocalVoiceSettings
import com.osfans.trime.ui.main.NavigationRoute
import com.osfans.trime.util.navigateWithAnim

class CandidatesSettingsFragment : PreferenceDelegateFragment(AppPrefs.defaultInstance().candidates) {
    override fun onPreferenceUiCreated(screen: PreferenceScreen) {
        val ctx = screen.context
        screen.addPreference(
            PreferenceCategory(ctx).apply {
                key = "cand_category_context_rerank"
                title = "上下文候选优化（拼音方案专用）"
                isIconSpaceReserved = false
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(ctx).apply {
                key = "context_candidate_rerank"
                title = "上下文候选重排（本机学习）"
                summary = "按已上屏词对与近期惯性微调候选顺序，支持长按降权；仅在本机学习，不联网。默认关闭以保持原有排序"
                isIconSpaceReserved = false
                isChecked = LocalVoiceSettings.isContextCandidateRerankEnabled(ctx)
                setOnPreferenceChangeListener { _, newValue ->
                    val on = newValue as Boolean
                    LocalVoiceSettings.setContextCandidateRerankEnabled(ctx, on)
                    ContextCandidateReranker.setEnabled(ctx, on)
                    true
                }
            },
        )
        screen.addPreference(
            PreferenceCategory(ctx).apply {
                key = "cand_category_grammar"
                title = "语法模型"
                isIconSpaceReserved = false
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(ctx).apply {
                key = "grammar_model_enabled"
                title = "启用语法模型"
                summary = "基于词级语法模型优化候选顺序；点击进入下载 / 启用"
                isIconSpaceReserved = false
                isChecked = GrammarModelStore.isReady(ctx) && LocalVoiceSettings.isGrammarModelEnabled(ctx)
                setOnPreferenceChangeListener { _, _ ->
                    // 跳转到语法模型设置页下载 / 启用
                    findNavController().navigateWithAnim(NavigationRoute.GrammarModel)
                    false
                }
            },
        )
    }
}
