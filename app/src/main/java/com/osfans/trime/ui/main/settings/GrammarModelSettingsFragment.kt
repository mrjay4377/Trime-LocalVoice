/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.app.ProgressDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import com.osfans.trime.core.data.UserDataManager
import com.osfans.trime.daemon.RimeDaemon
import com.osfans.trime.ime.voice.GrammarModelStore
import com.osfans.trime.ui.common.PaddingPreferenceFragment
import com.osfans.trime.util.addCategory
import com.osfans.trime.util.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 语法模型设置页（候选重排功能）。
 *
 * 功能：
 * - 语法模型开关：启用后自动写入 default.custom.yaml 补丁并触发 rime.deploy()
 * - 下载/安装：从镜像下载 zh-hans-t-essay-bgw-compact.gram（40.9 MiB）
 * - 导入/删除：支持从本地 ZIP 导入或删除已安装模型
 */
class GrammarModelSettingsFragment : PaddingPreferenceFragment() {
    private var enabledPreference: SwitchPreferenceCompat? = null
    private var downloadPreference: Preference? = null
    private var importPreference: Preference? = null
    private var uninstallPreference: Preference? = null

    override fun onCreatePreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        val ctx = requireContext()
        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {
            addCategory("语法模型") {
                isIconSpaceReserved = false
                enabledPreference = SwitchPreferenceCompat(ctx).apply {
                    key = "grammar_model_enabled"
                    title = "启用语法模型（上下文候选重排）"
                    summary = "启用后基于词级语法模型优化候选顺序，需重启输入法生效"
                    isChecked = GrammarModelStore.isReady(ctx)
                    isIconSpaceReserved = false
                    setOnPreferenceChangeListener { _, value ->
                        if (value == true) {
                            // 启用时先检查模型就绪，未就绪则提示下载
                            if (!GrammarModelStore.isReady(ctx)) {
                                ctx.toast("语法模型未安装，请先下载或导入")
                                return@setOnPreferenceChangeListener false
                            }
                            // 确保 grammar.yaml 存在（default.custom.yaml 的
                            // `__include: grammar:/hans` 依赖它，缺失则 include 失败）
                            if (!GrammarModelStore.ensureGrammarYaml(ctx)) {
                                ctx.toast("启用失败：无法写入 grammar.yaml")
                                return@setOnPreferenceChangeListener false
                            }
                            // 写入 default.custom.yaml 补丁
                            if (writeGrammarPatch(ctx, true)) {
                                triggerRedeploy(ctx, "已启用")
                            } else {
                                ctx.toast("启用失败：无法写入补丁文件")
                                return@setOnPreferenceChangeListener false
                            }
                        } else {
                            // 禁用时移除补丁并重新部署
                            if (writeGrammarPatch(ctx, false)) {
                                triggerRedeploy(ctx, "已禁用")
                            } else {
                                ctx.toast("禁用失败：无法移除补丁文件")
                                return@setOnPreferenceChangeListener false
                            }
                        }
                        true
                    }
                }.also(::addPreference)

                downloadPreference = Preference(ctx).apply {
                    key = "grammar_model_download"
                    title = "下载语法模型"
                    summary = "从镜像下载中文词级语法模型（40.9 MiB，LGPL-3.0）"
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        showDownloadDialog(ctx)
                        true
                    }
                }.also(::addPreference)

                importPreference = Preference(ctx).apply {
                    key = "grammar_model_import"
                    title = "导入本地模型"
                    summary = "从本地 ZIP 导入语法模型（需含 zh-hans-t-essay-bgw-compact.gram）"
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        showImportDialog(ctx)
                        true
                    }
                }.also(::addPreference)

                uninstallPreference = Preference(ctx).apply {
                    key = "grammar_model_uninstall"
                    title = "卸载语法模型"
                    summary = "删除已安装的语法模型文件"
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        showUninstallDialog(ctx)
                        true
                    }
                }.also(::addPreference)
            }
        }
        refresh(ctx)
    }

    override fun onResume() {
        super.onResume()
        refresh(requireContext())
    }

    private fun refresh(ctx: Context) {
        val ready = GrammarModelStore.isReady(ctx)
        enabledPreference?.isChecked = ready
        downloadPreference?.isEnabled = !ready
        importPreference?.isEnabled = !ready
        uninstallPreference?.isEnabled = ready
    }

    private fun showDownloadDialog(ctx: Context) {
        val items = GrammarModelStore.manualDownloadUrls()
        AlertDialog.Builder(ctx)
            .setTitle("选择下载源")
            .setItems(items.map { it.first }.toTypedArray()) { _, which ->
                val (label, url) = items[which]
                // ProgressDialog 必须创建并显示在主线程：Dialog 构造函数内部会创建
                // Handler，若在后台线程执行会因未调用 Looper.prepare() 抛
                // "Can't create handler inside thread..."。下载本身放 IO，UI 更新回主线程。
                val progressDialog = ProgressDialog(ctx).apply {
                    setMessage("正在下载 $label…")
                    setCancelable(false)
                    setProgressStyle(ProgressDialog.STYLE_HORIZONTAL)
                }
                progressDialog.show()
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        GrammarModelStore.install(ctx, isActive = { progressDialog.isShowing }) { phase, percent, note ->
                            withContext(Dispatchers.Main) {
                                progressDialog.setMessage(note)
                                progressDialog.max = 100
                                progressDialog.progress = percent
                            }
                        }
                        withContext(Dispatchers.Main) {
                            ctx.toast("语法模型下载完成，请启用开关")
                            refresh(ctx)
                        }
                    } catch (e: Exception) {
                        withContext(Dispatchers.Main) {
                            ctx.toast("下载失败：${e.message}")
                        }
                    } finally {
                        withContext(Dispatchers.Main) {
                            if (progressDialog.isShowing) {
                                progressDialog.dismiss()
                            }
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showImportDialog(ctx: Context) {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "application/zip"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        startActivityForResult(intent, IMPORT_GRAMMAR_REQUEST)
    }

    private fun showUninstallDialog(ctx: Context) {
        AlertDialog.Builder(ctx)
            .setTitle("卸载语法模型")
            .setMessage("确定要删除已安装的语法模型文件吗？")
            .setPositiveButton("确定") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val success = GrammarModelStore.uninstall(ctx)
                    withContext(Dispatchers.Main) {
                        if (success) {
                            ctx.toast("语法模型已卸载")
                            refresh(ctx)
                        } else {
                            ctx.toast("卸载失败")
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == IMPORT_GRAMMAR_REQUEST && resultCode == android.app.Activity.RESULT_OK) {
            data?.data?.let { uri ->
                val app = requireContext()
                lifecycleScope.launch(Dispatchers.IO) {
                    val success = GrammarModelStore.importFromZip(app, uri)
                    withContext(Dispatchers.Main) {
                        if (success) {
                            app.toast("语法模型导入成功，请启用开关")
                            refresh(app)
                        } else {
                            app.toast("导入失败，请检查 ZIP 文件是否包含 zh-hans-t-essay-bgw-compact.gram")
                        }
                    }
                }
            }
        }
    }

    /**
     * 写入或移除 default.custom.yaml 中的语法模型补丁。
     *
     * `default.custom.yaml` 初始结构为：
     * ```yaml
     * patch:
     *   schema_list:
     *     - schema: luna_pinyin
     * ```
     * 这里把 `__include: grammar:/hans` 合并进已有的 `patch:` 块，不重复顶层键。
     *
     * @param ctx 上下文
     * @param enable 是否启用语法模型
     * @return 是否成功
     */
    private fun writeGrammarPatch(ctx: Context, enable: Boolean): Boolean {
        val customFile = File(UserDataManager.userDataDir, UserDataManager.DEFAULT_CUSTOM_FILE_NAME)
        if (!customFile.exists()) {
            ctx.toast("default.custom.yaml 不存在")
            return false
        }

        val line = "__include: grammar:/hans"
        return try {
            val content = customFile.readText()
            // 按行拆分，保留行尾信息用于重建
            val lines = content.split("\n").toMutableList()
            val hasPatch = lines.any { it.trimStart().startsWith("patch:") }
            val hasInclude = lines.any { it.trimStart() == line }

            if (enable) {
                if (hasInclude) return true // 已存在，无需重复写入
                if (hasPatch) {
                    // 找到第一个 patch: 行，在其后（缩进两空格）插入 __include
                    val idx = lines.indexOfFirst { it.trimStart().startsWith("patch:") }
                    lines.add(idx + 1, "  $line")
                } else {
                    // 没有 patch 块，追加新块
                    lines.add("patch:")
                    lines.add("  $line")
                }
                customFile.writeText(lines.joinToString("\n").trimEnd() + "\n")
            } else {
                if (!hasInclude) return true // 无需移除
                val updated = lines.filterNot { it.trimStart() == line }
                // 若 patch 块下已无其他内容，删除空的 patch: 行（可选清理）
                customFile.writeText(updated.joinToString("\n").trimEnd() + "\n")
            }
            true
        } catch (e: Exception) {
            ctx.toast("写入补丁失败：${e.message}")
            false
        }
    }

    /** 重新部署 Rime，让 default.custom.yaml 的语法模型补丁生效。 */
    private fun triggerRedeploy(ctx: Context, state: String) {
        ctx.toast("语法模型$state，正在重新部署 Rime…")
        RimeDaemon.getFirstSessionOrNull()?.runIfReady { deploy() }
    }

    companion object {
        private const val IMPORT_GRAMMAR_REQUEST = 1001
    }
}
