/*
 * SPDX-FileCopyrightText: 2026 Rime community
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import com.osfans.trime.actions.ocr.OcrModelStore
import com.osfans.trime.actions.ocr.OcrPrefs
import com.osfans.trime.actions.ocr.OcrRecognizer
import com.osfans.trime.ime.voice.LocalVoiceSettings
import com.osfans.trime.ime.voice.ModelStorageRoots
import com.osfans.trime.ime.voice.StrictOfflineGuard
import com.osfans.trime.ui.common.PaddingPreferenceFragment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 拍照识字设置：识别调优、取景框、界面、模型驻留内存、识别模型管理。
 *
 * 所有识别参数都来自 [OcrPrefs]（独立 bamboo_ocr 文件），改完立即生效或下次进面板生效；
 * 阈值类改动会立刻下发 native，不用重开面板。
 */
class OcrSettingsFragment : PaddingPreferenceFragment() {
    private var modelPreference: Preference? = null
    private var keepAlivePreference: ListPreference? = null
    private var dirPreference: Preference? = null
    private var deletePreference: Preference? = null
    private var downloadJob: Job? = null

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
            // ---- 识别调优 ----
            addPreference(category(ctx, KEY_CAT_RECOGNITION, "识别调优"))
            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_LIVE
                    title = "实时识别（边拍边认）"
                    summary = "取景时连续识别，结果稳定后才显示；关闭后只在你点拍照时识别"
                    isIconSpaceReserved = false
                    isChecked = OcrPrefs.liveEnabled
                    setOnPreferenceChangeListener { _, value ->
                        OcrPrefs.liveEnabled = value as Boolean
                        true
                    }
                },
            )
            addPreference(
                seek(
                    ctx,
                    KEY_LIVE_INTERVAL,
                    "实时识别间隔",
                    250,
                    2000,
                    50,
                    OcrPrefs.liveIntervalMs,
                ) { v -> "每 ${v} 毫秒识别一次 · 越小越跟手，越费电" }.apply {
                    setOnPreferenceChangeListener { _, value ->
                        val v = (value as Int).coerceIn(250, 2000)
                        OcrPrefs.liveIntervalMs = v
                        summary = "每 ${v} 毫秒识别一次 · 越小越跟手，越费电"
                        true
                    }
                },
            )
            addPreference(
                seek(
                    ctx,
                    KEY_CONFIDENCE,
                    "整行置信度下限",
                    30,
                    90,
                    5,
                    (OcrPrefs.confidence * 100).toInt(),
                ) { v -> "$v% · 越低越容易出字，误识也越多" }.apply {
                    setOnPreferenceChangeListener { _, value ->
                        val v = (value as Int).coerceIn(30, 90)
                        OcrPrefs.confidence = v / 100f
                        OcrRecognizer.applyThresholds()
                        summary = "$v% · 越低越容易出字，误识也越多"
                        true
                    }
                },
            )
            addPreference(
                seek(
                    ctx,
                    KEY_DET,
                    "文字检测阈值",
                    10,
                    70,
                    5,
                    (OcrPrefs.detThreshold * 100).toInt(),
                ) { v -> "$v% · 暗字多就调低，噪点多就调高" }.apply {
                    setOnPreferenceChangeListener { _, value ->
                        val v = (value as Int).coerceIn(10, 70)
                        OcrPrefs.detThreshold = v / 100f
                        OcrRecognizer.applyThresholds()
                        summary = "$v% · 暗字多就调低，噪点多就调高"
                        true
                    }
                },
            )
            addPreference(
                seek(
                    ctx,
                    KEY_BOX,
                    "文字框评分下限",
                    10,
                    90,
                    5,
                    (OcrPrefs.boxScore * 100).toInt(),
                ) { v -> "$v% · 框太碎就调高" }.apply {
                    setOnPreferenceChangeListener { _, value ->
                        val v = (value as Int).coerceIn(10, 90)
                        OcrPrefs.boxScore = v / 100f
                        OcrRecognizer.applyThresholds()
                        summary = "$v% · 框太碎就调高"
                        true
                    }
                },
            )

            // ---- 识别率增强（第二、三档）----
            addPreference(category(ctx, KEY_CAT_ENHANCE, "识别率增强"))
            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_DET_QUALITY
                    title = "检测分辨率"
                    entries = arrayOf("省电（快）", "均衡（推荐）", "高精度（小字清楚）")
                    entryValues = arrayOf("0", "1", "2")
                    summary = detQualitySummary(OcrPrefs.detQuality)
                    isIconSpaceReserved = false
                    setOnPreferenceChangeListener { _, value ->
                        val v = (value as String).toIntOrNull()?.coerceIn(0, 2) ?: 1
                        OcrPrefs.detQuality = v
                        summary = detQualitySummary(v)
                        true
                    }
                },
            )
            // v157 起这三项增强在 OcrRecognizer.applyOptions 里被强制关闭（走 v146 稳定贪心路径），
            // 实测这些增强会让部分图识别结果为空。这里如实呈现为「已固定」，不再给可切换的开关误导用户。
            addPreference(
                Preference(ctx).apply {
                    key = KEY_USE_BEAM
                    title = "CTC 智能纠错"
                    summary = "当前固定为稳定识别模式（贪心解码）"
                    isIconSpaceReserved = false
                },
            )
            addPreference(
                Preference(ctx).apply {
                    key = KEY_USE_CLS
                    title = "方向自动摆正"
                    summary = "当前固定为稳定识别模式·暂不启用"
                    isIconSpaceReserved = false
                },
            )
            addPreference(
                Preference(ctx).apply {
                    key = KEY_USE_DESKEW
                    title = "倾斜文字矫正"
                    summary = "当前固定为稳定识别模式·暂不启用"
                    isIconSpaceReserved = false
                },
            )
            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_AUTO_SPACE
                    title = "中英文自动空格"
                    summary = "中文与英文/数字之间自动补一个空格"
                    isIconSpaceReserved = false
                    isChecked = OcrPrefs.autoSpace
                    setOnPreferenceChangeListener { _, value ->
                        OcrPrefs.autoSpace = value as Boolean
                        true
                    }
                },
            )
            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_TRADITIONAL
                    title = "输出繁体"
                    summary = "把识别结果从简体转成繁体"
                    isIconSpaceReserved = false
                    isChecked = OcrPrefs.traditionalOutput
                    setOnPreferenceChangeListener { _, value ->
                        OcrPrefs.traditionalOutput = value as Boolean
                        true
                    }
                },
            )

            // ---- 取景框 ----
            addPreference(category(ctx, KEY_CAT_FRAME, "取景框"))
            addPreference(
                seek(
                    ctx,
                    KEY_SINGLE_RATIO,
                    "单字框大小",
                    20,
                    50,
                    1,
                    (OcrPrefs.singleFrameRatio * 100).toInt(),
                ) { v -> "边长为画面短边的 $v%" }.apply {
                    setOnPreferenceChangeListener { _, value ->
                        val v = (value as Int).coerceIn(20, 50)
                        OcrPrefs.singleFrameRatio = v / 100f
                        summary = "边长为画面短边的 $v%"
                        true
                    }
                },
            )
            addPreference(
                seek(ctx, KEY_FRAME_WIDTH, "整段框宽度", 20, 100, 5, OcrPrefs.frameWidth) { v ->
                    "占预览宽度 $v% · 下次进入面板生效"
                }.apply {
                    setOnPreferenceChangeListener { _, value ->
                        val v = (value as Int).coerceIn(20, 100)
                        OcrPrefs.frameWidth = v
                        summary = "占预览宽度 $v% · 下次进入面板生效"
                        true
                    }
                },
            )
            addPreference(
                seek(ctx, KEY_FRAME_HEIGHT, "整段框高度", 5, 60, 5, OcrPrefs.frameHeight) { v ->
                    "占预览高度 $v% · 下次进入面板生效"
                }.apply {
                    setOnPreferenceChangeListener { _, value ->
                        val v = (value as Int).coerceIn(5, 60)
                        OcrPrefs.frameHeight = v
                        summary = "占预览高度 $v% · 下次进入面板生效"
                        true
                    }
                },
            )
            addPreference(
                seek(ctx, KEY_FRAME_OFFSET, "整段框上下偏移", -25, 25, 5, OcrPrefs.frameOffset) { v ->
                    "$v% · 负数上移，按文字实际位置调"
                }.apply {
                    setOnPreferenceChangeListener { _, value ->
                        val v = (value as Int).coerceIn(-25, 25)
                        OcrPrefs.frameOffset = v
                        summary = "$v% · 负数上移，按文字实际位置调"
                        true
                    }
                },
            )

            // ---- 界面 ----
            addPreference(category(ctx, KEY_CAT_UI, "界面"))
            addPreference(
                seek(ctx, KEY_HINT_ALPHA, "提示文字底色", 0, 100, 5, OcrPrefs.hintAlpha) { v ->
                    if (v == 0) "完全透明 · 下次进入面板生效" else "$v% 不透明 · 下次进入面板生效"
                }.apply {
                    setOnPreferenceChangeListener { _, value ->
                        val v = (value as Int).coerceIn(0, 100)
                        OcrPrefs.hintAlpha = v
                        summary = if (v == 0) "完全透明 · 下次进入面板生效" else "$v% 不透明 · 下次进入面板生效"
                        true
                    }
                },
            )
            addPreference(
                seek(ctx, KEY_CARD_OPACITY, "识别卡片不透明度", 30, 100, 5, OcrPrefs.cardOpacity) { v ->
                    "$v% · 调低可透出底下的输入框"
                }.apply {
                    setOnPreferenceChangeListener { _, value ->
                        val v = (value as Int).coerceIn(30, 100)
                        OcrPrefs.cardOpacity = v
                        summary = "$v% · 调低可透出底下的输入框"
                        true
                    }
                },
            )

            // ---- 运行 ----
            addPreference(category(ctx, KEY_CAT_RUNTIME, "运行"))
            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_KEEP_ALIVE
                    title = "模型驻留内存"
                    entries = KEEP_ALIVE_LABELS
                    entryValues = KEEP_ALIVE_VALUES
                    isIconSpaceReserved = false
                    keepAlivePreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        val picked = newValue as String
                        if (picked == KEEP_ALIVE_CUSTOM) {
                            view?.post { if (isAdded) showCustomKeepAliveDialog(ctx) }
                            false
                        } else {
                            OcrPrefs.keepAliveMinutes = picked.toInt()
                            refresh(ctx)
                            true
                        }
                    }
                },
            )

            // ---- 模型（与朗读 / 语音一致：下载安装、导入、存放位置、删除各自独立入口）----
            addPreference(category(ctx, KEY_CAT_MODEL, "识别模型"))
            addPreference(
                Preference(ctx).apply {
                    key = KEY_MODEL
                    title = "下载并安装模型"
                    summary = "PP-OCRv6 small（约 31MB），含主模型 / 方向模型 / 手动下载 / 本地导入"
                    isIconSpaceReserved = false
                    modelPreference = this
                    setOnPreferenceClickListener {
                        showModelMenu(ctx)
                        true
                    }
                },
            )
            // 与语音页一致：独立的「手动下载（复制地址）」入口，点开直接列出全部下载地址。
            addPreference(
                Preference(ctx).apply {
                    key = KEY_MANUAL_URL
                    title = "手动下载（复制地址）"
                    summary = "列出主模型 / 字典 / 方向模型的下载地址，点一项复制链接"
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        showManualDownload(ctx)
                        true
                    }
                },
            )
            addPreference(
                Preference(ctx).apply {
                    key = KEY_IMPORT_ZIP
                    title = "从本地导入模型（ZIP）"
                    summary = "选择已下载的模型包，自动校验并安装"
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        zipLauncher.launch(arrayOf("*/*"))
                        true
                    }
                },
            )
            addPreference(
                Preference(ctx).apply {
                    key = KEY_MODEL_DIR
                    title = "模型存放位置"
                    isIconSpaceReserved = false
                    dirPreference = this
                    setOnPreferenceClickListener {
                        showModelDirDialog(ctx)
                        true
                    }
                },
            )
            addPreference(
                Preference(ctx).apply {
                    key = KEY_DELETE_MODEL
                    title = "删除模型"
                    isIconSpaceReserved = false
                    deletePreference = this
                    setOnPreferenceClickListener {
                        confirmDelete(ctx)
                        true
                    }
                },
            )
        }
        refresh(ctx)
    }

    override fun onResume() {
        super.onResume()
        context?.let(::refresh)
    }

    private fun seek(
        ctx: Context,
        key: String,
        title: String,
        min: Int,
        max: Int,
        step: Int,
        value: Int,
        summarize: (Int) -> String,
    ) = SeekBarPreference(ctx).apply {
        this.key = key
        this.title = title
        this.summary = summarize(value)
        isIconSpaceReserved = false
        setMin(min)
        this.max = max
        seekBarIncrement = step
        this.value = value
    }

    private fun category(
        ctx: Context,
        key: String,
        title: String,
    ) = PreferenceCategory(ctx).apply {
        this.key = key
        this.title = title
        isIconSpaceReserved = false
    }

    private fun showModelMenu(ctx: Context) {
        val entry = OcrModelStore.entry(ctx)
        val installed = entry.ready
        val actions = mutableListOf<() -> Unit>()
        val labels = mutableListOf<String>()
        fun add(label: String, action: () -> Unit) {
            labels += label
            actions += action
        }
        // 「下载并安装」始终置顶：一键从镜像下载 3 个文件 + SHA 校验，无需手动复制地址。
        add(if (installed) "重新下载并安装主模型（约 31MB）" else "下载并安装主模型（约 31MB）") {
            confirmDownload(ctx)
        }
        add(
            if (entry.clsReady) "重装方向模型（约 0.6MB）" else "安装方向模型（约 0.6MB）",
        ) { confirmDownloadCls(ctx) }
        add("手动下载（复制链接）") { showManualDownload(ctx) }
        add("从本地导入模型文件（多选）") { multiLauncher.launch(arrayOf("*/*")) }
        AlertDialog.Builder(ctx)
            .setTitle("识别模型（PP-OCRv6 small）")
            .setItems(labels.toTypedArray()) { _, which -> actions.getOrNull(which)?.invoke() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 单独安装/重装方向分类模型（可选，失败不影响主识别）。 */
    private fun confirmDownloadCls(ctx: Context) {
        AlertDialog.Builder(ctx)
            .setTitle("安装方向模型")
            .setMessage(
                "下载约 0.6MB 的方向分类模型，用于把倒置的文字自动转正（180°）。" +
                    "\n\n模型很小，失败也不影响正常识别。",
            )
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("开始下载") { _, _ ->
                if (!StrictOfflineGuard.ensureAllowed(ctx)) {
                    toast(ctx, "严格离线模式已开启，无法下载模型（可在「离线模型与自检」关闭）")
                    return@setPositiveButton
                }
                if (downloadJob?.isActive == true) {
                    toast(ctx, "正在下载，请稍候")
                    return@setPositiveButton
                }
                val bar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
                val detail = TextView(ctx).apply { text = "准备下载…" }
                val pad = (20 * ctx.resources.displayMetrics.density).toInt()
                val container = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(pad, pad, pad, 0)
                    addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                    addView(detail)
                }
                val dialog = AlertDialog.Builder(ctx)
                    .setTitle("正在下载方向模型")
                    .setView(container)
                    .setCancelable(false)
                    .setNegativeButton(android.R.string.cancel) { _, _ -> downloadJob?.cancel() }
                    .show()
                OcrModelStore.downloadProgress = { current, total, _ ->
                    detail.post {
                        if (!isAdded) return@post
                        bar.progress = if (total > 0) (current * 100 / total).toInt().coerceIn(0, 100) else 0
                    }
                }
                downloadJob =
                    lifecycleScope.launch {
                        var ok = false
                        try {
                            withContext(Dispatchers.IO) { ok = OcrModelStore.ensureCls(ctx.applicationContext) }
                        } catch (_: kotlinx.coroutines.CancellationException) {
                            Timber.i("ocr: cls download cancelled")
                        } catch (t: Throwable) {
                            Timber.w(t, "ocr: cls download failed")
                        } finally {
                            OcrModelStore.downloadProgress = null
                            if (dialog.isShowing) dialog.dismiss()
                            downloadJob = null
                        }
                        if (isAdded) {
                            toast(ctx, if (ok) "方向模型安装完成" else "方向模型下载失败，请检查网络")
                            refresh(ctx)
                        }
                    }
            }
            .show()
    }

    /** 一键下载安装前先确认：会覆盖现有模型；下载全程可取消，逐文件显示进度。 */
    private fun confirmDownload(ctx: Context) {
        AlertDialog.Builder(ctx)
            .setTitle("下载并安装识别模型")
            .setMessage(
                "从国内镜像下载 PP-OCRv6 small 的 3 个文件（约 31MB），自动校验并安装。" +
                    "\n\n首次安装或模型损坏时使用；下载全程可取消。",
            )
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("开始下载") { _, _ -> downloadModel(ctx) }
            .show()
    }

    /** 一键下载并安装：复用 OcrModelStore.ensureInstalled 的双源 + SHA 校验，实时显示进度。 */
    private fun downloadModel(ctx: Context) {
        if (!StrictOfflineGuard.ensureAllowed(ctx)) {
            toast(ctx, "严格离线模式已开启，无法下载模型（可在「离线模型与自检」关闭）")
            return
        }
        if (downloadJob?.isActive == true) {
            toast(ctx, "正在下载，请稍候")
            return
        }
        val density = ctx.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val bar = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = false
            layoutParams =
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
        }
        val detail =
            TextView(ctx).apply {
                setPadding(0, pad / 2, 0, 0)
                text = "准备下载…"
            }
        val container =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, 0)
                addView(bar)
                addView(detail)
            }
        val dialog =
            AlertDialog.Builder(ctx)
                .setTitle("正在下载识别模型")
                .setView(container)
                .setCancelable(false)
                .setNegativeButton(android.R.string.cancel) { _, _ -> downloadJob?.cancel() }
                .show()

        // 逐文件回调：下载在 IO 线程，切回主线程更新 UI；Fragment 可能已 detach，先判 isAdded。
        OcrModelStore.downloadProgress = { current, total, name ->
            detail.post {
                if (!isAdded) return@post
                val pct = if (total > 0) (current * 100 / total).toInt().coerceIn(0, 100) else 0
                bar.progress = pct
                val mb = 1024 * 1024
                detail.text = "$name · ${current / mb}/${total / mb} MB"
            }
        }

        downloadJob =
            lifecycleScope.launch {
                var ok = false
                try {
                    // 释放 native 会话，避免旧模型文件被占用时无法覆盖。
                    OcrRecognizer.release()
                    // 已安装时先清掉旧文件再下，确保「重新下载」真的更新到最新校验版本。
                    if (OcrModelStore.entry(ctx.applicationContext).ready) {
                        withContext(Dispatchers.IO) { OcrModelStore.delete(ctx.applicationContext) }
                    }
                    withContext(Dispatchers.IO) {
                        val entry = OcrModelStore.ensureInstalled(ctx.applicationContext)
                        ok = entry.ready
                    }
                } catch (_: kotlinx.coroutines.CancellationException) {
                    Timber.i("ocr: model download cancelled")
                } catch (t: Throwable) {
                    Timber.w(t, "ocr: model download failed")
                } finally {
                    OcrModelStore.downloadProgress = null
                    if (dialog.isShowing) dialog.dismiss()
                    downloadJob = null
                }
                if (isAdded) {
                    toast(ctx, if (ok) "识别模型安装完成" else "下载未完成，请检查网络后重试")
                    refresh(ctx)
                }
            }
    }

    private fun showManualDownload(ctx: Context) {
        val rows = OcrModelStore.manualDownloadUrls()
        if (rows.isEmpty()) {
            toast(ctx, "没有可下载的识别模型")
            return
        }
        // 说明文字放进列表第一项（不可点），避免 setMessage + setItems 混用时列表不渲染。
        val labels = mutableListOf("点某一项即复制该地址；下载好后用「从本地导入 ZIP」装回。")
        rows.forEach { labels += "${it.first}\n${it.second}" }
        AlertDialog.Builder(ctx)
            .setTitle("手动下载识别模型")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) return@setItems
                copyUrl(ctx, rows[which - 1].second)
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
            .setMessage("将从模型目录删除 PP-OCRv6 模型（约 31MB），下次拍照会重新下载。")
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

    /** 「模型驻留内存 → 自定义空闲时间」：输入分钟数写入 bamboo_ocr。 */
    private fun showCustomKeepAliveDialog(ctx: Context) {
        val current = OcrPrefs.keepAliveMinutes
        val initial = if (current > 0) current.toString() else "10"
        val max = LocalVoiceSettings.MAX_CUSTOM_KEEP_ALIVE_MINUTES
        val density = ctx.resources.displayMetrics.density
        val input =
            EditText(ctx).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setText(initial)
                setSelection(text.length)
                hint = "空闲分钟数（1–$max）"
            }
        val container =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((24 * density).toInt(), (12 * density).toInt(), (24 * density).toInt(), 0)
                addView(input)
            }
        AlertDialog.Builder(ctx)
            .setTitle("自定义模型驻留")
            .setMessage("识别完成后空闲多少分钟释放模型？")
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val minutes = input.text?.toString()?.toIntOrNull()
                if (minutes == null || minutes !in 1..max) {
                    toast(ctx, "请输入 1 – $max 之间的分钟数")
                } else {
                    OcrPrefs.keepAliveMinutes = minutes
                    refresh(ctx)
                    toast(ctx, "已设为空闲 $minutes 分钟后卸载")
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refresh(ctx: Context) {
        if (!isAdded) return
        val entry = OcrModelStore.entry(ctx)
        modelPreference?.summary =
            if (entry.ready) {
                "已安装 · 点击管理"
            } else {
                "未安装 · 下载或导入后使用（约 31MB）"
            }
        dirPreference?.summary = displayPath(ctx, OcrModelStore.root(ctx).absolutePath)
        deletePreference?.summary = if (entry.ready) "已安装 · 点击删除（约 31MB）" else "未安装，无需删除"
        keepAlivePreference?.apply {
            val raw = OcrPrefs.keepAliveMinutes.toString()
            value = if (raw in KEEP_ALIVE_VALUES) raw else KEEP_ALIVE_CUSTOM
            summary = keepAliveSummary(ctx)
        }
    }

    /** 与朗读 / 语音一致：显示模型目录（缩成 models/…），点一下复制完整路径。 */
    private fun showModelDirDialog(ctx: Context) {
        val dir = OcrModelStore.root(ctx)
        val display = displayPath(ctx, dir.absolutePath)
        AlertDialog.Builder(ctx)
            .setTitle("识别模型存放位置")
            .setMessage("目录：$display\n\n完整路径：${dir.absolutePath}")
            .setPositiveButton("复制路径") { _, _ -> copyUrl(ctx, dir.absolutePath) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 把用户目录前缀缩成 models/…，与朗读设置页显示一致。 */
    private fun displayPath(ctx: Context, path: String): String {
        val root = ModelStorageRoots.root().absolutePath
        return if (path.startsWith(root)) {
            "models/" + path.removePrefix(root).trimStart('/')
        } else {
            path
        }
    }

    private fun detQualitySummary(quality: Int): String =
        when (quality.coerceIn(0, 2)) {
            0 -> "省电 · 检测分辨率约 0.5M 像素，最快"
            2 -> "高精度 · 检测分辨率约 4M 像素，密排小字更清楚"
            else -> "均衡 · 检测分辨率约 1M 像素"
        }

    private fun keepAliveSummary(ctx: Context): String =
        when (val minutes = OcrPrefs.keepAliveMinutes) {
            -1 -> "识别后一直保留，直到输入法服务销毁"
            LocalVoiceSettings.MODE_FOLLOW_KEYBOARD ->
                "打开识字面板时预加载，离开面板 ${LocalVoiceSettings.unloadDelayMinutes(ctx)} 分钟后释放"
            0 -> "每次识别完成后立即释放（下次识别会重新加载）"
            else -> "识别完成后空闲 $minutes 分钟释放"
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

    private companion object {
        const val KEY_CAT_RECOGNITION = "ocr_cat_recognition"
        const val KEY_CAT_ENHANCE = "ocr_cat_enhance"
        const val KEY_CAT_FRAME = "ocr_cat_frame"
        const val KEY_CAT_UI = "ocr_cat_ui"
        const val KEY_CAT_RUNTIME = "ocr_cat_runtime"
        const val KEY_CAT_MODEL = "ocr_cat_model"

        const val KEY_LIVE = "ocr_live"
        const val KEY_LIVE_INTERVAL = "ocr_live_interval"
        const val KEY_CONFIDENCE = "ocr_confidence"
        const val KEY_DET = "ocr_det_threshold"
        const val KEY_BOX = "ocr_box_score"
        const val KEY_DET_QUALITY = "ocr_det_quality"
        const val KEY_USE_BEAM = "ocr_use_beam"
        const val KEY_USE_CLS = "ocr_use_cls"
        const val KEY_USE_DESKEW = "ocr_use_deskew"
        const val KEY_AUTO_SPACE = "ocr_auto_space"
        const val KEY_TRADITIONAL = "ocr_traditional"
        const val KEY_SINGLE_RATIO = "ocr_single_ratio"
        const val KEY_FRAME_WIDTH = "ocr_frame_width"
        const val KEY_FRAME_HEIGHT = "ocr_frame_height"
        const val KEY_FRAME_OFFSET = "ocr_frame_offset"
        const val KEY_HINT_ALPHA = "ocr_hint_alpha"
        const val KEY_CARD_OPACITY = "ocr_card_opacity"
        const val KEY_KEEP_ALIVE = "ocr_keep_alive"
        const val KEY_MODEL = "ocr_model"
        const val KEY_MANUAL_URL = "ocr_manual_url"
        const val KEY_IMPORT_ZIP = "ocr_import_zip"
        const val KEY_MODEL_DIR = "ocr_model_dir"
        const val KEY_DELETE_MODEL = "ocr_delete_model"

        const val KEEP_ALIVE_CUSTOM = "custom"
        val KEEP_ALIVE_VALUES = arrayOf("-1", "-2", "0", "5", "15", "30", KEEP_ALIVE_CUSTOM)
        val KEEP_ALIVE_LABELS = arrayOf(
            "常驻内存",
            "跟随键盘",
            "用完即卸",
            "空闲 5 分钟",
            "空闲 15 分钟",
            "空闲 30 分钟",
            "自定义…",
        )
    }
}
