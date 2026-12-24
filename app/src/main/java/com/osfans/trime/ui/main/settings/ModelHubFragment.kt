/*
 * SPDX-FileCopyrightText: 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.main.settings

import android.content.ClipData
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.StatFs
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import com.osfans.trime.BuildConfig
import com.osfans.trime.actions.ocr.OcrModelStore
import com.osfans.trime.handwriting.HandwritingModels
import com.osfans.trime.ime.voice.LocalVoiceSettings
import com.osfans.trime.ime.voice.ModelDownloadQueue
import com.osfans.trime.ime.voice.ModelStorageRoots
import com.osfans.trime.ime.voice.StrictOfflineGuard
import com.osfans.trime.ime.voice.OfflineTranslator
import com.osfans.trime.ime.voice.PunctuationModels
import com.osfans.trime.ime.voice.TtsModelStore
import com.osfans.trime.ime.voice.VoiceModels
import com.osfans.trime.ui.common.PaddingPreferenceFragment
import com.osfans.trime.ui.main.NavigationRoute
import com.osfans.trime.util.Const
import com.osfans.trime.util.DeviceInfo
import com.osfans.trime.util.addCategory
import com.osfans.trime.util.addPreference
import com.osfans.trime.util.navigateWithAnim
import com.osfans.trime.util.toast
import io.github.yinvoker.foxlet.LanguagePair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import splitties.systemservices.clipboardManager
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Locale

/**
 * 离线模型总览 / 自检 / 诊断报告（设置主页「离线模型与自检」）。
 *
 * 把原先分散在五个设置页的模型状态收敛到一处：
 * - 离线可用性自检：各模块本地就绪状态、来源与许可、联网边界说明；
 * - 模型管理：按目录统计占用，逐项跳转到对应设置页；
 * - 一键诊断报告：复制版本/签名/目录明细/语向状态/近期日志，减少来回截图排障。
 */
class ModelHubFragment : PaddingPreferenceFragment() {
    private var selfCheckPreference: Preference? = null
    private var strictOfflinePreference: SwitchPreferenceCompat? = null
    private var queuePreference: Preference? = null
    private var usagePreference: Preference? = null
    private var rootPreference: Preference? = null
    private var diagnosticPreference: Preference? = null
    private var lastModuleLines: List<String> = emptyList()

    override fun onCreatePreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        val ctx = requireContext()
        StrictOfflineGuard.attach(ctx)
        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {
            addCategory("离线可用性自检") {
                isIconSpaceReserved = false
                strictOfflinePreference = SwitchPreferenceCompat(ctx).apply {
                    key = KEY_STRICT_OFFLINE
                    title = "严格离线模式"
                    summary = "开启后所有模型下载请求在代码层被拒绝，飞行模式可用；本地 ZIP 导入不受影响"
                    isChecked = LocalVoiceSettings.isStrictOffline(ctx)
                    isIconSpaceReserved = false
                    setOnPreferenceChangeListener { _, value ->
                        LocalVoiceSettings.setStrictOffline(ctx, value == true)
                        if (value == true) ModelDownloadQueue.clearPending()
                        ctx.toast(if (value == true) "已开启严格离线，全部下载入口已锁定" else "已关闭严格离线")
                        refresh(ctx)
                        true
                    }
                }.also(::addPreference)
                selfCheckPreference = addHubPreference(KEY_SELF_CHECK, "各模块本地就绪状态", "正在检查…") {
                    showSelfCheck(ctx, selfCheckPreference?.summary?.toString() ?: "", lastModuleLines)
                }
                addPreference("模型来源与许可 · 联网边界", "仅主动下载模型时联网，使用全程离线") {
                    showSourcesAndLicense(ctx)
                }
            }
            addCategory("模型管理") {
                isIconSpaceReserved = false
                queuePreference = addHubPreference(KEY_QUEUE, "下载队列", "当前无下载") {
                    showQueueActions(ctx)
                }
                usagePreference = addHubPreference(KEY_USAGE, "全部模型占用", "正在统计…") {
                    showModelDirectories(ctx, ModelStorageRoots.root())
                }
                rootPreference = addHubPreference(KEY_ROOT, "模型存放总目录", "点一项复制路径") {
                    copyPlain(ctx, "model root", ModelStorageRoots.root().absolutePath)
                    ctx.toast("已复制模型总目录路径")
                }
                addPreference("语音识别模型", "本地语音识别 / 引擎 / 热词") {
                    findNavController().navigateWithAnim(NavigationRoute.LocalAsr)
                }
                addPreference("离线翻译语言包", "22 个语向包 / 30 个翻译方向") {
                    findNavController().navigateWithAnim(NavigationRoute.Translation)
                }
                addPreference("离线朗读模型", "Kokoro 中英双语") {
                    findNavController().navigateWithAnim(NavigationRoute.Tts)
                }
                addPreference("手写识别模型", "ochwpro 手写模型与字表") {
                    findNavController().navigateWithAnim(NavigationRoute.Handwriting)
                }
                addPreference("拍照识字模型", "PP-OCRv6 det / rec / 字典") {
                    findNavController().navigateWithAnim(NavigationRoute.Ocr)
                }
            }
            addCategory("故障排查") {
                isIconSpaceReserved = false
                diagnosticPreference = addHubPreference(
                    KEY_DIAGNOSTIC,
                    "一键诊断报告（复制）",
                    "版本、签名、模型目录、语向状态与近期日志",
                ) { copyDiagnosticReport(ctx) }
            }
        }
        refresh(ctx)
    }

    /** 带 key 的偏好项：便于后台刷新 summary。 */
    private fun androidx.preference.PreferenceGroup.addHubPreference(
        key: String,
        title: String,
        summary: String,
        onClick: () -> Unit,
    ): Preference =
        Preference(context).apply {
            this.key = key
            this.title = title
            this.summary = summary
            isIconSpaceReserved = false
            setOnPreferenceClickListener {
                onClick()
                true
            }
        }.also(::addPreference)

    override fun onResume() {
        super.onResume()
        context?.let(::refresh)
    }

    /** 后台统计一次，同时更新自检、占用与诊断入口摘要。 */
    private fun refresh(ctx: Context) {
        val app = ctx.applicationContext
        lifecycleScope.launch(Dispatchers.IO) {
            val report = buildReport(app)
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                lastModuleLines = report.moduleLines
                selfCheckPreference?.summary = report.selfCheckSummary
                strictOfflinePreference?.summary =
                    if (LocalVoiceSettings.isStrictOffline(ctx)) {
                        "已开启 · 飞行模式可用 · 本次会话联网 ${StrictOfflineGuard.sessionRequests()} 次，拦截 ${StrictOfflineGuard.blockedRequests()} 次"
                    } else {
                        "关闭 · 仅主动下载模型时联网 · 本次会话联网 ${StrictOfflineGuard.sessionRequests()} 次"
                    }
                queuePreference?.summary = ModelDownloadQueue.summary(ctx)
                usagePreference?.summary = report.usageSummary
                rootPreference?.summary = displayPath(ctx, report.root.absolutePath)
                diagnosticPreference?.summary =
                    "已就绪 ${report.readyModuleCount}/${report.moduleCount} · 点此复制完整报告"
            }
        }
    }

    private data class Report(
        val root: File,
        val selfCheckSummary: String,
        val usageSummary: String,
        val moduleLines: List<String>,
        val readyModuleCount: Int,
        val moduleCount: Int,
        val fullText: String,
    )

    /** 全部统计与报告生成都在 IO 线程执行，不阻塞设置页。 */
    private suspend fun buildReport(ctx: Context): Report {
        val root = ModelStorageRoots.root()
        val entries = modelEntries(root)
        val totalBytes = entries.sumOf { it.size }
        val stat = runCatching { StatFs((root.takeIf { it.isDirectory } ?: ctx.filesDir).absolutePath) }.getOrNull()
        val freeBytes = stat?.let { it.availableBlocksLong * it.blockSizeLong } ?: 0L
        val totalSpace = stat?.let { it.blockCountLong * it.blockSizeLong } ?: 0L

        val voiceFamily = LocalVoiceSettings.vendor(ctx)
        val voiceReady = VoiceModels.status(ctx, voiceFamily).ready
        val ttsReady = TtsModelStore.isReady(ctx)
        val handReady = HandwritingModels.isReady(ctx)
        val ocrReady = OcrModelStore.entry(ctx).ready

        val direction = activeDirection(ctx)
        val pairs = OfflineTranslator.pairsFor(direction)
        val pairStates = pairs.map { pair ->
            val state = runCatching { OfflineTranslator.pairState(ctx, pair) }.getOrDefault(OfflineTranslator.PairState.MISSING)
            pair to state
        }
        val readyPairs = pairStates.count { (_, s) ->
            s == OfflineTranslator.PairState.AUTO_READY || s == OfflineTranslator.PairState.IMPORTED_READY
        }
        val missingPairs = pairStates
            .filter { (_, s) ->
                s == OfflineTranslator.PairState.MISSING || s == OfflineTranslator.PairState.MISPLACED
            }
            .map { (p, s) ->
                val tag = if (s == OfflineTranslator.PairState.MISPLACED) "（位置不对）" else ""
                OfflineTranslator.pairLabel(p) + tag
            }
        val translationReady = missingPairs.isEmpty() && OfflineTranslator.isAvailable()
        val punctDir = PunctuationModels.dir(ctx)
        val punctSize = dirSize(punctDir)

        val modules = listOf(
            "语音识别 ($voiceFamily)" to voiceReady,
            "离线翻译 ($direction)" to translationReady,
            "离线朗读 (Kokoro)" to ttsReady,
            "手写识别 (ochwpro)" to handReady,
            "拍照识字 (PP-OCRv6)" to ocrReady,
        )
        val readyModuleCount = modules.count { it.second }
        val moduleLines = modules.map { (name, ok) ->
            "${if (ok) "✓ 就绪" else "✗ 未就绪"}  $name"
        } + if (StrictOfflineGuard.isEnabled(ctx)) {
            "严格离线：已开启 · 飞行模式可用 · 本次会话联网 ${StrictOfflineGuard.sessionRequests()} 次（拦截 ${StrictOfflineGuard.blockedRequests()} 次）"
        } else {
            "联网边界：仅主动下载模型时联网 · 本次会话联网 ${StrictOfflineGuard.sessionRequests()} 次"
        }
        val selfCheckSummary =
            buildString {
                append("本地就绪 ${readyModuleCount}/${modules.size} · ")
                val pending = modules.filterNot { it.second }.map { it.first }
                if (pending.isEmpty()) append("全部模块可离线使用")
                else append("待下载：${pending.joinToString("、")}")
                append(if (StrictOfflineGuard.isEnabled(ctx)) " · 严格离线已锁定" else " · 飞行模式可用")
            }
        val usageSummary =
            "模型共 ${formatSize(totalBytes)} · 剩余空间 ${formatSize(freeBytes)} / ${formatSize(totalSpace)}"

        val detailLines = buildList {
            add("===== Trime 本地语音 诊断报告 =====")
            add(DeviceInfo.get(ctx))
            add("签名证书 SHA-256: ${certSha256(ctx)}")
            add("严格离线: ${if (StrictOfflineGuard.isEnabled(ctx)) "已开启" else "关闭"} · 会话联网 ${StrictOfflineGuard.sessionRequests()} 次 · 拦截 ${StrictOfflineGuard.blockedRequests()} 次")
            add("下载队列: ${ModelDownloadQueue.summary(ctx)}")
            add("模型总目录: ${root.absolutePath}")
            add("模型占用: ${formatSize(totalBytes)}；剩余空间: ${formatSize(freeBytes)} / ${formatSize(totalSpace)}")
            add("")
            add("--------- 离线可用性自检")
            modules.forEach { (name, ok) -> add("  ${if (ok) "[就绪]" else "[未就绪]"} $name") }
            add("标点模型目录: ${punctDir.absolutePath} (${formatSize(punctSize)})")
            add("")
            add("--------- 翻译语向 (${directionLabel(direction)})")
            add("  需 ${pairs.size} 套包，已就绪 $readyPairs/${pairs.size}")
            pairStates.forEach { (p, s) ->
                add("  ${stateLabel(s)} ${OfflineTranslator.pairLabel(p)} · 导入目录 ${OfflineTranslator.importDir(ctx, p).absolutePath}")
            }
            if (missingPairs.isNotEmpty()) add("  缺少：${missingPairs.joinToString("、")}")
            add("")
            add("--------- 模型目录明细 (${root.absolutePath})")
            if (entries.isEmpty()) {
                add("  (空)")
            } else {
                entries.take(60).forEach { add("  ${formatSize(it.size).padStart(10)}  ${it.path}") }
                if (entries.size > 60) add("  … 其余 ${entries.size - 60} 项已省略")
            }
            add("")
            add("--------- 近期日志 (关键词过滤，最后 150 行)")
            val logs = recentLogs()
            if (logs.isEmpty()) add("  (无匹配日志或无权读取)")
            else logs.forEach { add("  $it") }
        }
        return Report(
            root = root,
            selfCheckSummary = selfCheckSummary,
            usageSummary = usageSummary,
            moduleLines = moduleLines,
            readyModuleCount = readyModuleCount,
            moduleCount = modules.size,
            fullText = detailLines.joinToString("\n"),
        )
    }

    /** 当前活动的翻译方向：文本翻译开关开启时按文本方向，否则按语音方向。 */
    private fun activeDirection(ctx: Context): String =
        if (LocalVoiceSettings.isTextTranslateEnabled(ctx)) {
            LocalVoiceSettings.textTranslateDirection(ctx)
        } else {
            LocalVoiceSettings.translateDirection(ctx)
        }

    private fun directionLabel(direction: String): String =
        if (direction == "auto") "自动（中文 ⇄ 英文）" else OfflineTranslator.chain(direction, true).label

    private fun stateLabel(state: OfflineTranslator.PairState): String =
        when (state) {
            OfflineTranslator.PairState.AUTO_READY -> "[自动包]"
            OfflineTranslator.PairState.IMPORTED_READY -> "[已导入]"
            OfflineTranslator.PairState.MISPLACED -> "[位置不对]"
            OfflineTranslator.PairState.MISSING -> "[未安装]"
        }

    /** 自检详情弹窗：只列模块状态，不混用 setMessage + setItems。 */
    private fun showSelfCheck(ctx: Context, summary: String, lines: List<String>) {
        val items = (listOf(summary) + lines).toTypedArray()
        AlertDialog.Builder(ctx)
            .setTitle("离线可用性自检")
            .setItems(items, null)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** 来源、许可与联网边界（纯离线声明）。 */
    private fun showSourcesAndLicense(ctx: Context) {
        val lines = listOf(
            "联网边界：识别、翻译、朗读、OCR、手写全部在设备本地完成；只有你主动下载或更新模型时才联网，可飞行模式使用。",
            "Rime / 同文输入引擎 — GPL-3.0-or-later",
            "Sherpa-ONNX 语音识别引擎 — MIT；SenseVoice / Paraformer / Whisper 等模型按各自上游许可",
            "Foxlet Translate 0.5.0（Bergamot / Marian）— MIT / MPL-2.0",
            "Mozilla Firefox Translations 语言模型 — Mozilla 官方发布（MPL-2.0 等）",
            "Kokoro ONNX 中英双语语音合成 — Apache-2.0",
            "PP-OCRv6 det / rec 与字典（PaddleOCR）— Apache-2.0",
            "ochwpro 手写模型与字表（XIME / CyIME）— MIT",
            "模型托管：CNB 国内直连（cnb.cool）+ GitHub 双源，可手动下载 ZIP 导入。",
        )
        AlertDialog.Builder(ctx)
            .setTitle("模型来源与许可 · 纯离线说明")
            .setItems(lines.toTypedArray(), null)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** 下载队列管理：暂停/继续、重置会话联网计数。 */
    private fun showQueueActions(ctx: Context) {
        val items = arrayOf(
            ModelDownloadQueue.summary(ctx),
            if (ModelDownloadQueue.isPaused()) "继续下载（保留已下载分片）" else "暂停下载（已下载分片保留）",
            "重置本次会话联网计数",
        )
        AlertDialog.Builder(ctx)
            .setTitle("模型下载队列")
            .setItems(items) { _, which ->
                when (which) {
                    1 -> {
                        if (ModelDownloadQueue.isPaused()) ModelDownloadQueue.resume() else ModelDownloadQueue.pause()
                        ctx.toast(if (ModelDownloadQueue.isPaused()) "已暂停，已下载分片将在下次续传" else "已继续下载")
                    }
                    2 -> {
                        StrictOfflineGuard.resetSession()
                        ctx.toast("已重置本次会话联网计数")
                    }
                    else -> return@setItems
                }
                refresh(ctx)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 模型目录明细：点击任意条目复制完整路径。 */
    private fun showModelDirectories(ctx: Context, root: File) {
        val entries = modelEntries(root)
        val labels = buildList {
            add("模型根目录：${root.absolutePath}")
            add("总计 ${formatSize(entries.sumOf { it.size })} · 点任意条目复制路径")
            entries.take(80).forEach { add("${formatSize(it.size).padStart(10)}  ${it.path}") }
            if (entries.size > 80) add("… 其余 ${entries.size - 80} 项已省略（完整清单见诊断报告）")
        }
        val paths = listOf(root.absolutePath, root.absolutePath) +
            entries.take(80).map { it.path } +
            listOf(root.absolutePath)
        AlertDialog.Builder(ctx)
            .setTitle("全部模型占用")
            .setItems(labels.toTypedArray()) { _, which ->
                copyPlain(ctx, "model path", paths.getOrElse(which) { root.absolutePath })
                ctx.toast("已复制路径")
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 后台生成并复制诊断报告；复制失败时弹窗展示内容供手动长按复制。 */
    private fun copyDiagnosticReport(ctx: Context) {
        val app = ctx.applicationContext
        ctx.toast("正在生成诊断报告…")
        lifecycleScope.launch(Dispatchers.IO) {
            val text = buildReport(app).fullText
            val copied = runCatching {
                clipboardManager.setPrimaryClip(ClipData.newPlainText("trime diagnostic report", text))
            }.isSuccess
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                if (copied) {
                    ctx.toast("诊断报告已复制（含近期日志，请确认不含敏感内容后再发送）")
                } else {
                    AlertDialog.Builder(ctx)
                        .setTitle("诊断报告（长按复制）")
                        .setMessage(text.take(12_000))
                        .setPositiveButton(android.R.string.ok, null)
                        .show()
                }
            }
        }
    }

    private data class ModelEntry(val path: String, val size: Long)

    /** 根目录的直属文件 + 二级子目录/文件，按占用降序；诊断时能直接看出错位散落文件。 */
    private fun modelEntries(root: File): List<ModelEntry> {
        if (!root.isDirectory) return emptyList()
        val out = mutableListOf<ModelEntry>()
        val children = root.listFiles()?.sortedBy { it.name.lowercase(Locale.ROOT) } ?: return emptyList()
        for (child in children) {
            if (child.isDirectory) {
                out += ModelEntry("${child.name}/", dirSize(child))
                child.listFiles()?.sortedBy { it.name.lowercase(Locale.ROOT) }?.forEach { sub ->
                    out += ModelEntry(
                        "${child.name}/${sub.name}${if (sub.isDirectory) "/" else ""}",
                        if (sub.isDirectory) dirSize(sub) else sub.length(),
                    )
                }
            } else {
                out += ModelEntry(child.name, child.length())
            }
        }
        return out.sortedByDescending { it.size }
    }

    private fun dirSize(dir: File): Long {
        if (!dir.isDirectory) return 0L
        return runCatching {
            dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        }.getOrDefault(0L)
    }

    private fun formatSize(bytes: Long): String =
        when {
            bytes >= 1024L * 1024 * 1024 -> String.format(Locale.ROOT, "%.2f GiB", bytes / (1024.0 * 1024 * 1024))
            bytes >= 1024L * 1024 -> String.format(Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024))
            bytes >= 1024L -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
            else -> "$bytes B"
        }

    private fun displayPath(ctx: Context, path: String): String =
        path.replace(ctx.filesDir.absolutePath, "<app>")

    /** 签名证书 SHA-256，用于确认覆盖安装前后证书未变。 */
    @Suppress("DEPRECATION")
    private fun certSha256(ctx: Context): String =
        runCatching {
            val info =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
                } else {
                    ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNATURES)
                }
            val sig =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    info.signingInfo?.apkContentsSigners?.firstOrNull()
                } else {
                    info.signatures?.firstOrNull()
                } ?: return@runCatching "unknown"
            MessageDigest.getInstance("SHA-256").digest(sig.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.getOrDefault("unknown")

    /** 取 logcat 末尾 3000 行，按离线模块关键字过滤最后 150 行（覆盖 IME 进程与设置进程）。 */
    private fun recentLogs(): List<String> {
        val keywords = listOf(
            "trime", "foxlet", "sherpa", "ocr", "bamboo", "kokoro",
            "handwriting", "AndroidRuntime", "LocalVoice", "ModelInstaller",
            "OcrModelStore", "TtsModel", "VoiceModels",
        )
        val proc = runCatching { ProcessBuilder("logcat", "-d", "-v", "time").start() }.getOrNull() ?: return emptyList()
        return runCatching {
            val tail = ArrayDeque<String>(3000)
            BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                lines.forEach { line ->
                    if (tail.size >= 3000) tail.removeFirst()
                    tail.addLast(line)
                }
            }
            tail.filter { line -> keywords.any { line.contains(it, ignoreCase = true) } }
                .takeLast(150)
                .map { it.take(300) }
        }.getOrDefault(emptyList()).also { runCatching { proc.destroy() } }
    }

    private fun copyPlain(ctx: Context, label: String, text: String) {
        runCatching {
            clipboardManager.setPrimaryClip(ClipData.newPlainText(label, text))
        }
    }

    companion object {
        private const val KEY_SELF_CHECK = "hub_self_check"
        private const val KEY_STRICT_OFFLINE = "hub_strict_offline"
        private const val KEY_QUEUE = "hub_queue"
        private const val KEY_USAGE = "hub_usage"
        private const val KEY_ROOT = "hub_root"
        private const val KEY_DIAGNOSTIC = "hub_diagnostic"
    }
}
