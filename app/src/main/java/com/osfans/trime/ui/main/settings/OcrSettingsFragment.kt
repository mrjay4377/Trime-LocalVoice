/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import com.osfans.trime.actions.ocr.OcrModelStore
import com.osfans.trime.actions.ocr.OcrRecognizer
import com.osfans.trime.ui.common.PaddingPreferenceFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 拍照识字：识别模型管理。
 * 模型可一键下载、手动下载后复制链接，也可从本地 ZIP / 散装文件导入。
 */
class OcrSettingsFragment : PaddingPreferenceFragment() {
    private var modelPreference: Preference? = null

    /** 选本地 ZIP 识别模型包；SAF Uri 无需存储权限。 */
    private val zipLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
            importModels(ctx, listOf(uri))
        }

    /** 选多个散装模型文件（det / rec / 字典）。 */
    private val multiLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNullOrEmpty()) return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
            importModels(ctx, uris)
        }

    override fun onCreatePreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        val ctx = requireContext()
        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {
            addPreference(
                Preference(ctx).apply {
                    key = "ocr_model"
                    title = "识别模型（PP-OCRv5）"
                    isIconSpaceReserved = false
                    modelPreference = this
                    setOnPreferenceClickListener {
                        showModelMenu(ctx)
                        true
                    }
                },
            )
        }
        refresh(ctx)
    }

    private fun showModelMenu(ctx: Context) {
        val entries =
            mutableListOf(
                "手动下载（复制链接）",
                "从本地导入 ZIP",
                "从本地导入模型文件（多选）",
            )
        if (OcrModelStore.entry(ctx).ready) entries += "删除模型"
        AlertDialog.Builder(ctx)
            .setTitle("识别模型（PP-OCRv5）")
            .setItems(entries.toTypedArray()) { _, which ->
                when (which) {
                    0 -> showManualDownload(ctx)
                    1 -> zipLauncher.launch(arrayOf("*/*"))
                    2 -> multiLauncher.launch(arrayOf("*/*"))
                    else -> confirmDelete(ctx)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showManualDownload(ctx: Context) {
        val rows = OcrModelStore.manualDownloadUrls()
        if (rows.isEmpty()) {
            toast(ctx, "没有可下载的识别模型")
            return
        }
        AlertDialog.Builder(ctx)
            .setTitle("手动下载识别模型")
            .setMessage("点某一项即复制该地址；下载好后用「从本地导入 ZIP」装回。")
            .setItems(rows.map { "${it.first}\n${it.second}" }.toTypedArray()) { _, which ->
                copyUrl(ctx, rows[which].second)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 模型导入：先在后台释放 native 引擎，避免旧模型文件被占用。 */
    private fun importModels(ctx: Context, uris: List<Uri>) {
        lifecycleScope.launch {
            OcrRecognizer.release()
            val ok = withContext(Dispatchers.IO) {
                OcrModelStore.importFromUris(ctx.applicationContext, uris)
            }
            toast(ctx, if (ok) "识别模型导入成功" else "导入失败：ZIP 内需含 3 个模型文件")
            refresh(ctx)
        }
    }

    private fun confirmDelete(ctx: Context) {
        AlertDialog.Builder(ctx)
            .setTitle("删除识别模型")
            .setMessage("将从应用私有目录删除 PP-OCRv5 模型（约 21.5MB），下次拍照会重新下载。")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch {
                    OcrRecognizer.release()
                    withContext(Dispatchers.IO) { OcrModelStore.delete(ctx.applicationContext) }
                    toast(ctx, "识别模型已删除")
                    refresh(ctx)
                }
            }
            .show()
    }

    private fun refresh(ctx: Context) {
        if (!isAdded) return
        modelPreference?.summary =
            if (OcrModelStore.entry(ctx).ready) {
                "已安装 · 点击管理"
            } else {
                "未安装 · 下载或导入后使用（约 21.5MB）"
            }
    }

    private fun copyUrl(ctx: Context, url: String) {
        runCatching {
            val manager = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText("ocr model url", url))
            toast(ctx, "已复制下载地址")
        }.onFailure { toast(ctx, url) }
    }

    private fun toast(ctx: Context, text: String) {
        Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show()
    }
}