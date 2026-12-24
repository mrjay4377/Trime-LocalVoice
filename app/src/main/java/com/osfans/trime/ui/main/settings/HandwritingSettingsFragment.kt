/*
 * 手写输入独立设置页：与「本地语音识别」完全分开。
 * 模型下载、目录、开关都走 :handwriting 模块自己的 API，不再触碰语音设置。
 *
 * 「候选提示码」列出 Rime 部署目录里已启用方案（default.custom.yaml 的 schema_list）
 * 引用的字典；用户选哪一份，手写候选旁就显示哪一份的编码。未启用任何方案时，
 * 弹窗只保留「关闭提示码」。切换只在设置页进行；手写单字上屏后还会用这些字典的词组行
 * 给出联想词（已过滤掉与已上屏字重复拼接的词组）。
 */
package com.osfans.trime.ui.main.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.SeekBarPreference
import androidx.preference.SwitchPreferenceCompat
import com.osfans.trime.handwriting.HandwritingModels
import com.osfans.trime.handwriting.HandwritingSettings
import com.osfans.trime.ime.voice.StrictOfflineGuard
import com.osfans.trime.ime.handwriting.HandwritingCodeLookup
import com.osfans.trime.ime.handwriting.HandwritingStorageBridge
import com.osfans.trime.ui.common.PaddingPreferenceFragment
import com.osfans.trime.ui.main.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class HandwritingSettingsFragment : PaddingPreferenceFragment() {
    private val mainViewModel: MainViewModel by activityViewModels()
    private var modelPreference: Preference? = null
    private var codePreference: Preference? = null
    private var downloading = false

    /** 与语音设置一致：开启「用户目录」后引导授予「所有文件访问权限」，返回后刷新落点。 */
    private val allFilesLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            context?.let(::refresh)
        }

    /** 与语音/翻译一致：本地 ZIP 导入，无需存储权限。 */
    private val zipLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) {
                    HandwritingStorageBridge.sync(ctx.applicationContext)
                    HandwritingModels.importFromZip(ctx.applicationContext, uri)
                }
                toast(
                    if (ok) "手写模型已从 ZIP 导入" else "导入失败：ZIP 内需含 ochwpro.onnx 与 char_index.json",
                )
                refresh(ctx)
            }
        }

    private fun hasAllFilesAccess(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val ctx = requireContext()
        val screen = preferenceManager.createPreferenceScreen(ctx)
        preferenceScreen = screen

        screen.addPreference(
            SwitchPreferenceCompat(ctx).apply {
                key = "hw_enabled"
                title = "启用手写输入"
                summary = "在「更多」菜单里显示「手写输入」；主题工具栏也可用 command: handwriting"
                isIconSpaceReserved = false
                isChecked = HandwritingSettings.isEnabled(ctx)
                setOnPreferenceChangeListener { _, value ->
                    HandwritingSettings.setEnabled(ctx, value as Boolean)
                    true
                }
            },
        )

        screen.addPreference(
            Preference(ctx).apply {
                key = "hw_code_source"
                title = "候选提示码"
                summary = "关闭 · 候选旁不显示编码"
                isIconSpaceReserved = false
                codePreference = this
                setOnPreferenceClickListener {
                    showCodeSourcePicker(ctx)
                    true
                }
            },
        )

        screen.addPreference(
            SeekBarPreference(ctx).apply {
                key = "hw_pause_ms"
                title = "停顿时长"
                summary = pauseSummary(HandwritingSettings.pauseMs(ctx))
                isIconSpaceReserved = false
                setMin(HandwritingSettings.MIN_PAUSE_MS)
                max = HandwritingSettings.MAX_PAUSE_MS
                seekBarIncrement = 50
                value = HandwritingSettings.pauseMs(ctx)
                setOnPreferenceChangeListener { _, newValue ->
                    val v = newValue as Int
                    HandwritingSettings.setPauseMs(ctx, v)
                    summary = pauseSummary(v)
                    true
                }
            },
        )

        screen.addPreference(
            SeekBarPreference(ctx).apply {
                key = "hw_pen_width"
                title = "笔宽"
                summary = penSummary(HandwritingSettings.penWidthDp(ctx))
                isIconSpaceReserved = false
                setMin(HandwritingSettings.MIN_PEN_WIDTH_DP)
                max = HandwritingSettings.MAX_PEN_WIDTH_DP
                seekBarIncrement = 1
                value = HandwritingSettings.penWidthDp(ctx)
                setOnPreferenceChangeListener { _, newValue ->
                    val v = newValue as Int
                    HandwritingSettings.setPenWidthDp(ctx, v)
                    summary = penSummary(v)
                    true
                }
            },
        )

        screen.addPreference(
            Preference(ctx).apply {
                key = "hw_reset_defaults"
                title = "恢复默认设置"
                summary = "把停顿时长与笔宽恢复为默认值（500 毫秒 / 3 dp）"
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    AlertDialog
                        .Builder(ctx)
                        .setTitle("恢复默认设置")
                        .setMessage("将「停顿时长」恢复为 500 毫秒、「笔宽」恢复为 3 dp？")
                        .setPositiveButton(android.R.string.ok) { _, _ ->
                            HandwritingSettings.setPauseMs(ctx, HandwritingSettings.DEFAULT_PAUSE_MS)
                            HandwritingSettings.setPenWidthDp(ctx, HandwritingSettings.DEFAULT_PEN_WIDTH_DP)
                            findPreference<androidx.preference.SeekBarPreference>("hw_pause_ms")?.value =
                                HandwritingSettings.DEFAULT_PAUSE_MS
                            findPreference<androidx.preference.SeekBarPreference>("hw_pen_width")?.value =
                                HandwritingSettings.DEFAULT_PEN_WIDTH_DP
                            refresh(ctx)
                            toast("已恢复默认：500 毫秒 / 3 dp（重进手写面板生效）")
                        }
                        .setNegativeButton(android.R.string.cancel, null)
                        .show()
                    true
                }
            },
        )

        screen.addPreference(
            Preference(ctx).apply {
                key = "hw_model"
                title = "手写模型"
                isIconSpaceReserved = false
                modelPreference = this
                setOnPreferenceClickListener {
                    if (downloading) return@setOnPreferenceClickListener true
                    if (HandwritingModels.isReady(ctx)) {
                        toast("手写模型已就绪")
                    } else {
                        // 说明放进列表第一项（不可点），避免 setMessage + setItems 混用时列表不渲染。
                        AlertDialog.Builder(ctx)
                            .setTitle("安装手写模型")
                            .setItems(
                                arrayOf(
                                    "约 2.2 MB · 与语音一样支持 CNB 国内直连 + GitHub 双源下载，也可导入本地整包 ZIP。（本行不可点）",
                                    "下载并安装模型包（ZIP）",
                                    "从本地导入 ZIP",
                                    "从内置资产安装（离线）",
                                ),
                            ) { _, which ->
                                when (which) {
                                    1 -> downloadModel(usePack = true)
                                    2 -> zipLauncher.launch(arrayOf("*/*"))
                                    3 -> downloadModel(usePack = false)
                                }
                            }
                            .setNeutralButton("复制下载链接") { _, _ -> showPackLinks(ctx) }
                            .setNegativeButton(android.R.string.cancel, null)
                            .show()
                    }
                    true
                }
            },
        )

        screen.addPreference(
            Preference(ctx).apply {
                key = "hw_manual_url"
                title = "手动下载（复制地址）"
                summary = "列出手写整包 ZIP 的 CNB 国内直连与 GitHub 地址，点一项复制"
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    showPackLinks(ctx)
                    true
                }
            },
        )

        screen.addPreference(
            Preference(ctx).apply {
                key = "hw_import_zip"
                title = "从本地导入模型（ZIP）"
                summary = "选择已下载的手写模型整包 ZIP，自动校验并安装"
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    zipLauncher.launch(arrayOf("*/*"))
                    true
                }
            },
        )

        screen.addPreference(
            SwitchPreferenceCompat(ctx).apply {
                key = "hw_use_user_dir"
                title = "模型存放位置：用户目录"
                summary = "跟随使用者资料夹；关闭则固定应用私有目录"
                isIconSpaceReserved = false
                isChecked = HandwritingSettings.useUserDataDir(ctx)
                setOnPreferenceChangeListener { _, value ->
                    val on = value as Boolean
                    HandwritingSettings.setUseUserDataDir(ctx, on)
                    // 与语音一致：开启但还没「所有文件访问权限」时，引导去系统设置授权（Android 11+ 必需）。
                    if (on && !hasAllFilesAccess()) {
                        runCatching {
                            allFilesLauncher.launch(
                                Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                    .setData(Uri.fromParts("package", ctx.packageName, null)),
                            )
                        }
                    }
                    // 立即按新开关重算落点并迁移已有模型，避免重新下载。
                    HandwritingStorageBridge.sync(ctx.applicationContext)
                    HandwritingModels.migrateLegacy(ctx.applicationContext)
                    refresh(ctx)
                    true
                }
            },
        )

        screen.addPreference(
            Preference(ctx).apply {
                key = "hw_help"
                title = "如何使用"
                summary = "模型就绪后，键盘「更多」→「手写输入」打开面板；逐字书写或叠写，点候选上屏。点击看完整说明与致谢开源"
                isIconSpaceReserved = false
                setOnPreferenceClickListener {
                    AlertDialog
                        .Builder(ctx)
                        .setTitle("手写输入 · 使用说明")
                        .setMessage(HW_USAGE)
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                    true
                }
            },
        )

        refresh(ctx)
    }

    /**
     * 首选 Rime 引擎的权威启用方案列表（enabledSchemata，含 id+中文名）；引擎拿不到时退回文件解析
     * （default.custom.yaml）。放 IO 线程扫部署目录；每次打开都刷新，重新部署后立即生效。
     */
    private fun showCodeSourcePicker(ctx: Context) {
        lifecycleScope.launch {
            // rime 未 ready 时 whenReady 会一直挂起；限时 1.5s，超时直接走内置方案，绝不卡住弹窗。
            val enabled =
                runCatching {
                    withTimeout(1500) {
                        mainViewModel.rime.runOnReady {
                            enabledSchemata().map { it.id to it.name }
                        }
                    }
                }.getOrNull()
            timber.log.Timber.tag("HwCode").w("enabledSchemata=%s", enabled)
            val list =
                withContext(Dispatchers.IO) {
                    HandwritingCodeLookup.invalidate()
                    if (enabled.isNullOrEmpty()) {
                        HandwritingCodeLookup.sources(ctx.applicationContext)
                    } else {
                        HandwritingCodeLookup.sources(ctx.applicationContext, enabled)
                    }
                }
            if (!isAdded) return@launch
            val current = HandwritingSettings.codeSource(ctx)
            // setSingleChoiceItems 要的是 Array<CharSequence>，Kotlin 数组不变，显式声明避免类型不匹配。
            val labels: Array<CharSequence> =
                buildList<CharSequence> {
                    add("关闭提示码")
                    list.forEach { add(it.name) }
                }.toTypedArray()
            // 兼容旧配置：current 可能是方案 id（新）或 dict 名（旧），两者都参与匹配。
            val checked =
                list.indexOfFirst { it.id == current || it.dictName == current }
                    .let { if (it < 0) 0 else it + 1 }
            AlertDialog
                .Builder(ctx)
                .setTitle("候选提示码")
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    val id =
                        if (which == 0) {
                            HandwritingCodeLookup.OFF
                        } else {
                            list.getOrNull(which - 1)?.id ?: HandwritingCodeLookup.OFF
                        }
                    HandwritingSettings.setCodeSource(ctx, id)
                    refresh(ctx)
                    dialog.dismiss()
                }.setNegativeButton("取消", null)
                .show()
        }
    }

    private fun downloadModel(usePack: Boolean) {
        val app = requireContext().applicationContext
        if (usePack && !StrictOfflineGuard.ensureAllowed(app)) {
            toast("严格离线模式已开启，无法下载模型（可在「离线模型与自检」关闭）")
            return
        }
        downloading = true
        toast(if (usePack) "正在下载手写模型整包（约 2.2 MB）…" else "正在从内置资产安装手写模型…")
        lifecycleScope.launch {
            val ok =
                withContext(Dispatchers.IO) {
                    HandwritingStorageBridge.sync(app)
                    if (usePack) HandwritingModels.downloadPack(app) else HandwritingModels.download(app)
                }
            downloading = false
            if (isAdded) {
                toast(
                    if (ok) {
                        "手写模型安装完成"
                    } else {
                        "安装失败：请检查网络，或把 ochwpro.onnx 与 char_index.json 手动放到下面的目录"
                    },
                )
                refresh(requireContext())
            }
        }
    }

    /** 复制整包 ZIP 的两个下载地址，方便手动下载后走本地导入。 */
    private fun showPackLinks(ctx: Context) {
        val urls = HandwritingModels.packUrls()
        AlertDialog.Builder(ctx)
            .setTitle("手写模型整包下载")
            .setItems(
                arrayOf("CNB 国内直连（推荐）", "GitHub 兜底"),
            ) { _, which ->
                runCatching {
                    val manager = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    manager.setPrimaryClip(ClipData.newPlainText("handwriting model url", urls[which]))
                    toast("链接已复制")
                }.onFailure { toast(urls[which]) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun refresh(ctx: Context) {
        // 滑块与说明行跟随当前值（恢复默认等外部改值后也能同步）。
        val pause = HandwritingSettings.pauseMs(ctx)
        val pen = HandwritingSettings.penWidthDp(ctx)
        findPreference<SeekBarPreference>("hw_pause_ms")?.apply {
            if (value != pause) value = pause
            summary = pauseSummary(pause)
        }
        findPreference<SeekBarPreference>("hw_pen_width")?.apply {
            if (value != pen) value = pen
            summary = penSummary(pen)
        }
        // 按当前存储模式/权限刷新落点（使用者资料夹 ↔ 私有目录）。
        val appliedPath = HandwritingStorageBridge.sync(ctx.applicationContext)
        modelPreference?.summary =
            if (HandwritingModels.isReady(ctx)) {
                "已就绪 · ochwpro.onnx + char_index.json（MIT，可离线手写）"
            } else {
                "未安装 · 点击下载/导入整包 ZIP（约 2.2 MB），或按下面路径手动放置"
            }
        // 显示「模型存放位置」开关的真实状态，权限/资料夹未就绪时给出可操作提示。
        findPreference<SwitchPreferenceCompat>("hw_use_user_dir")?.summary =
            when {
                !HandwritingSettings.useUserDataDir(ctx) -> "关闭 · 固定使用应用私有目录"
                appliedPath.isEmpty() -> "需在「设置 → 数据位置」选择使用者资料夹并授予「所有文件访问权限」，才会放到用户目录"
                else -> "当前：使用者资料夹（$appliedPath）"
            }
        val id = HandwritingSettings.codeSource(ctx)
        codePreference?.summary =
            if (id.isEmpty()) {
                "关闭 · 候选旁不显示编码"
            } else {
                "当前：$id（已启用方案的字典，候选旁显示其编码）"
            }
    }

    private fun toast(text: String) {
        context?.let { Toast.makeText(it, text, Toast.LENGTH_SHORT).show() }
    }

    /** 停顿时长说明行：写出当前值 + 两侧的后果，让用户知道往哪边调。 */
    private fun pauseSummary(v: Int) = "抬笔后等 ${v} 毫秒再识别 · 太小切断连笔，太大显得卡"

    private fun penSummary(v: Int) = "笔迹粗细 ${v} dp"

    companion object {
        /** 「如何使用」弹窗全文：用法 + 致谢与开源（与语音设置页风格一致）。 */
        private const val HW_USAGE =
            "模型就绪后，点键盘「更多」→「手写输入」打开面板；逐字书写，或在同一区域连续叠写多字，再点候选上屏。候选旁会按你选的 Rime 方案字典显示提示码，并据此给出词组联想。全程离线识别，不联网。\n\n" +
                "── 致谢与开源 ──\n" +
                "手写识别引擎采用 ochwpro（StrokeTransformer 模型，MIT 协议），叠写切分算法参考上游 stroke_segmenter.py；模型与字表由 XIME / CyIME 共用：\n" +
                "https://github.com/ximeiorg/ochwpro\n" +
                "https://github.com/Cyletix/CyIME\n\n" +
                "推理运行时使用 ONNX Runtime（Microsoft，MIT 协议）；模型为官方 INT8 动态量化版，经 ModelScope 分发：\n" +
                "https://github.com/microsoft/onnxruntime\n" +
                "https://www.modelscope.cn/models/bikeand/ochwpro\n\n" +
                "输入法内核基于同文输入法 osfans/trime（GPL-3.0）。本分支同样开源：\n" +
                "https://github.com/osfans/trime\n" +
                "https://github.com/mrjay4377/Trime-LocalVoice"
    }
}
