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
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.text.InputType
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import com.osfans.trime.ime.voice.LocalVoiceSettings
import com.osfans.trime.ime.voice.StrictOfflineGuard
import com.osfans.trime.ime.voice.ModelCatalog
import com.osfans.trime.ime.voice.ModelStorageRoots
import com.osfans.trime.ime.voice.OfflineTranslator
import com.osfans.trime.ui.common.PaddingPreferenceFragment
import io.github.yinvoker.foxlet.LanguagePair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 离线翻译设置页（与「本地语音识别」「离线朗读」平级）。
 * 语言包按方向一键「下载并安装」，也可手动下载 / 本地 ZIP 导入 / 删除。
 * preference key 与旧版语音页保持一致，用户已保存的开关不会丢失。
 */
class TranslationSettingsFragment : PaddingPreferenceFragment() {
    /** 语言包弹窗的一行：分组标题不可点，选项带主/副两行文字。 */
    private sealed interface Row {
        data class Header(val title: String) : Row

        data class Option(val index: Int, val title: String, val subtitle: String) : Row
    }

    private var translatePreference: SwitchPreferenceCompat? = null
    private var reviewPreference: SwitchPreferenceCompat? = null
    private var translateDirectionPreference: ListPreference? = null
    private var packsPreference: Preference? = null
    private var allPacksPreference: Preference? = null
    private var textTranslatePreference: SwitchPreferenceCompat? = null
    private var textTranslateDirectionPreference: ListPreference? = null
    private var autoTranslatePreference: SwitchPreferenceCompat? = null
    private var dirPreference: Preference? = null
    private var deletePreference: Preference? = null
    private var keepAlivePreference: ListPreference? = null
    private var sourcePreference: ListPreference? = null

    /** 翻译语言包 ZIP 导入前暂存的目标语向（多语向时先选再挑文件）。 */
    private var importPair: LanguagePair? = null

    /** 独立入口「从本地导入模型（ZIP）」直接从 ZIP 文件名自动识别语向，无需先选方向。 */
    private var autoDetectImport = false
    private val zipLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
            if (autoDetectImport) {
                autoDetectImport = false
                startImportAuto(ctx, uri)
                return@registerForActivityResult
            }
            val pair = importPair ?: return@registerForActivityResult
            importPair = null
            startImport(ctx, uri, pair)
        }

    override fun onCreatePreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        val ctx = requireContext()
        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {
            addPreference(category(ctx, KEY_CATEGORY_TRANSLATE, "翻译设置"))

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_TRANSLATE
                    title = "语音输入后翻译（离线）"
                    summary = "识别结果先本地翻译再上屏 · 首次需下载语言包"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isTranslateEnabled(ctx)
                    translatePreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setTranslateEnabled(ctx, newValue as Boolean)
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_TRANSLATE_REVIEW
                    title = "译文复核（原文 / 译文对照）"
                    summary = "语音翻译后先显示对照卡：可选上屏译文、改上屏原文、朗读或复制 · 中转两跳推荐开启"
                    isIconSpaceReserved = false
                    reviewPreference = this
                    isChecked = LocalVoiceSettings.isTranslationReviewEnabled(ctx)
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setTranslationReviewEnabled(ctx, newValue as Boolean)
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_TRANSLATE_DIRECTION
                    title = "翻译方向"
                    entries = OfflineTranslator.DIRECTION_LABELS
                    entryValues = OfflineTranslator.DIRECTION_VALUES
                    isIconSpaceReserved = false
                    translateDirectionPreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setTranslateDirection(ctx, newValue as String)
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_TEXT_TRANSLATE
                    title = "选中文本翻译（离线）"
                    summary = "编辑器选中文本 → 点「更多」菜单里的「翻译选中文本」替换原文 · 不需语音"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isTextTranslateEnabled(ctx)
                    textTranslatePreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setTextTranslateEnabled(ctx, newValue as Boolean)
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_TEXT_TRANSLATE_DIRECTION
                    title = "文本翻译方向"
                    entries = OfflineTranslator.DIRECTION_LABELS
                    entryValues = OfflineTranslator.DIRECTION_VALUES
                    isIconSpaceReserved = false
                    textTranslateDirectionPreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setTextTranslateDirection(ctx, newValue as String)
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_AUTO_TRANSLATE
                    title = "输入后自动翻译（仿搜狗）"
                    summary = "打开后在键盘上方的翻译栏里输入原文，译文实时直接上屏到目标输入框 · 方向用上面的「文本翻译方向」"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isAutoTranslateEnabled(ctx)
                    autoTranslatePreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setAutoTranslateEnabled(ctx, newValue as Boolean)
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(category(ctx, KEY_CATEGORY_RUNTIME, "运行"))

            // 与语音页同款下载源档位：自动测速（CNB + GitHub 双源）/ 官方 / 三个镜像。
            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_TRANSLATE_SOURCE
                    title = "下载源"
                    entries = ModelCatalog.SOURCES.toTypedArray()
                    entryValues = ModelCatalog.SOURCES.indices.map { it.toString() }.toTypedArray()
                    isIconSpaceReserved = false
                    sourcePreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setTranslationDownloadSource(ctx, (newValue as String).toInt())
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_TRANSLATE_KEEP_ALIVE
                    title = "模型驻留内存"
                    entries = KEEP_ALIVE_LABELS
                    entryValues = KEEP_ALIVE_VALUES
                    isIconSpaceReserved = false
                    keepAlivePreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        val picked = newValue as String
                        if (picked == KEEP_ALIVE_CUSTOM) {
                            // 「自定义」只是入口，确认输入后由 refresh() 重新定位选中项。
                            view?.post { if (isAdded) showCustomKeepAliveDialog(ctx) }
                            false
                        } else {
                            LocalVoiceSettings.setTranslateKeepAliveMinutes(ctx, picked.toInt())
                            refresh(ctx)
                            true
                        }
                    }
                },
            )

            addPreference(category(ctx, KEY_CATEGORY_PACKS, "语言包"))

            addPreference(
                Preference(ctx).apply {
                    key = KEY_TRANSLATE_PACKS
                    title = "下载并安装语言包"
                    isIconSpaceReserved = false
                    packsPreference = this
                    setOnPreferenceClickListener {
                        showPacks(ctx)
                        true
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_TRANSLATE_ALL_PACKS
                    title = "全部语言包（按需下载 / 管理）"
                    summary = "列出全部 ${OfflineTranslator.allPairs().size} 个语向包，按状态下载、导入或删除"
                    isIconSpaceReserved = false
                    allPacksPreference = this
                    setOnPreferenceClickListener {
                        showAllPacks(ctx)
                        true
                    }
                },
            )

            // 与语音页一致：独立的「手动下载（复制地址）」入口，点开直接列出全部下载地址。
            addPreference(
                Preference(ctx).apply {
                    key = KEY_TRANSLATE_MANUAL_URL
                    title = "手动下载（复制地址）"
                    summary = "列出当前方向各语向的整包 ZIP 与官方下载地址，点一项复制链接"
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        showManualDownload(ctx, OfflineTranslator.pairsFor(activeDirection(ctx)))
                        true
                    }
                },
            )

            // 与语音一致的独立「从本地导入 ZIP」项：先选导入到的语向，再挑文件。
            addPreference(
                Preference(ctx).apply {
                    key = KEY_TRANSLATE_IMPORT_ZIP
                    title = "从本地导入模型（ZIP）"
                    summary = "选择已下载的语言包 ZIP，自动安装到指定语向"
                    isIconSpaceReserved = false
                    isSelectable = true
                    setOnPreferenceClickListener {
                        if (!OfflineTranslator.isAvailable()) {
                            toast(ctx, "当前设备不支持离线翻译")
                        } else {
                            autoDetectImport = true
                            zipLauncher.launch(arrayOf("*/*"))
                        }
                        true
                    }
                },
            )

            // 模型存放位置：展示自动下载与本地导入两条目录，点开可复制完整路径。
            addPreference(
                Preference(ctx).apply {
                    key = KEY_TRANSLATE_DIR
                    title = "模型存放位置"
                    isIconSpaceReserved = false
                    dirPreference = this
                    setOnPreferenceClickListener {
                        showDirDialog(ctx)
                        true
                    }
                },
            )

            // 删除模型：清理当前方向全部语言包（自动下载 + 本地导入）。
            addPreference(
                Preference(ctx).apply {
                    key = KEY_TRANSLATE_DELETE
                    title = "删除模型"
                    isIconSpaceReserved = false
                    deletePreference = this
                    setOnPreferenceClickListener {
                        confirmDeleteAll(ctx)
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

    /** 当前活动的翻译方向：文本翻译 / 输入后自动翻译开启时按文本方向，否则按语音方向。 */
    private fun activeDirection(ctx: Context): String =
        if (LocalVoiceSettings.isTextTranslateEnabled(ctx) ||
            LocalVoiceSettings.isAutoTranslateEnabled(ctx)
        ) {
            LocalVoiceSettings.textTranslateDirection(ctx)
        } else {
            LocalVoiceSettings.translateDirection(ctx)
        }

    /** 语言包管理：与语音一致的列表式「下载并安装」入口（当前方向）。 */
    private fun showPacks(ctx: Context) {
        val direction = activeDirection(ctx)
        val pairs = OfflineTranslator.pairsFor(direction)
        val label =
            if (direction == "auto") "自动（中文 ⇄ 英文）" else OfflineTranslator.chain(direction, true).label
        val chainNote =
            when {
                direction == "auto" -> "按输入语言准备中→英或英→中，二选一即可"
                pairs.size > 1 -> "两跳中转：必须把 ${pairs.size} 个包全部装齐才能翻译"
                else -> "单包直连 · 点击下载并安装"
            }
        showPackList(
            ctx,
            pairs,
            "下载并安装翻译语言包",
            "当前方向：$label\n$chainNote",
            stepped = direction != "auto" && pairs.size > 1,
        )
    }

    /** 全部语言包：一次列出所有语向，避免切换方向逐个找。 */
    private fun showAllPacks(ctx: Context) {
        showPackList(
            ctx,
            OfflineTranslator.allPairs(),
            "全部语言包 · 共 ${OfflineTranslator.allPairs().size} 个语向",
            "点击任意语向下载 / 管理 · 英文是其它语种互译的中转枢纽",
        )
    }

    private fun showPackList(
        ctx: Context,
        pairs: List<LanguagePair>,
        title: String,
        header: String,
        stepped: Boolean = false,
    ) {
        if (!OfflineTranslator.isAvailable()) {
            AlertDialog.Builder(ctx)
                .setTitle(title)
                .setMessage("当前设备不支持离线翻译：需要 Android 9 及以上、64 位 arm64 设备。")
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val app = ctx.applicationContext
            val states = pairs.map { OfflineTranslator.pairState(app, it) }
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                val stepMarks = listOf("① ", "② ")
                val rows =
                    buildList {
                        add(Row.Header(header))
                        pairs.forEachIndexed { idx, pair ->
                            val state =
                                when (states[idx]) {
                                    OfflineTranslator.PairState.AUTO_READY -> "已就绪 · 点击检查/管理"
                                    OfflineTranslator.PairState.IMPORTED_READY -> "已导入（本地 ZIP）· 点击管理"
                                    OfflineTranslator.PairState.MISPLACED -> "磁盘已找到模型（位置不对）· 点此修复"
                                    OfflineTranslator.PairState.MISSING -> "未就绪（约 30–50 MiB）· 点击下载并安装"
                                }
                            val prefix = if (stepped) stepMarks.getOrElse(idx) { "${idx + 1}. " } else ""
                            add(Row.Option(idx, "$prefix${OfflineTranslator.pairLabel(pair)}", state))
                        }
                    }
                AlertDialog.Builder(ctx)
                    .setTitle(title)
                    .setAdapter(packAdapter(ctx, rows)) { dialog, which ->
                        val row = rows.getOrNull(which) as? Row.Option ?: return@setAdapter
                        dialog.dismiss()
                        val pair = pairs[row.index]
                        when (states[row.index]) {
                            OfflineTranslator.PairState.AUTO_READY,
                            OfflineTranslator.PairState.IMPORTED_READY,
                            -> showPackActions(ctx, pairs, pair)
                            OfflineTranslator.PairState.MISPLACED -> repairPair(ctx, pair)
                            OfflineTranslator.PairState.MISSING -> downloadPair(ctx, pair, pairs)
                        }
                    }
                    .setPositiveButton(android.R.string.ok, null)
                    .setNeutralButton("从本地导入 ZIP") { _, _ -> startImportPick(ctx, pairs) }
                    .setNegativeButton("手动下载（复制链接）") { _, _ -> showManualDownload(ctx, pairs) }
                    .show()
            }
        }
    }

    /** 磁盘上找到该语向模型但位置不对：搬进规范子目录后刷新状态。 */
    private fun repairPair(ctx: Context, pair: LanguagePair) {
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = OfflineTranslator.adoptImported(ctx.applicationContext, pair)
            withContext(Dispatchers.Main) {
                toast(
                    ctx,
                    if (ok) "已修复 ${pair.source} → ${pair.target} 语言包位置"
                    else "修复失败，请改用「从本地导入 ZIP」重新导入",
                )
                refresh(ctx)
            }
        }
    }

    /** 单个就绪语言包的操作：重新下载 / 导入 / 删除。 */
    private fun showPackActions(ctx: Context, pairs: List<LanguagePair>, pair: LanguagePair) {
        val actions = arrayOf("重新下载 / 检查", "从本地导入 ZIP", "删除语言包")
        AlertDialog.Builder(ctx)
            .setTitle("${pair.source} → ${pair.target}")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> downloadPair(ctx, pair, pairs)
                    1 -> {
                        importPair = pair
                        zipLauncher.launch(arrayOf("*/*"))
                    }
                    else -> deletePack(ctx, pair)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 手动下载：优先整包 ZIP（CNB/GitHub），再列出 Mozilla 拆件链接。 */
    private fun showManualDownload(ctx: Context, pairs: List<LanguagePair>) {
        val urls = OfflineTranslator.manualPackUrls(pairs) + OfflineTranslator.manualDownloadUrls(pairs)
        if (urls.isEmpty()) {
            toast(ctx, "暂无可复制的下载链接")
            return
        }
        // 说明文字放进列表第一项（不可点），避免 setMessage + setItems 混用时列表不渲染。
        val labels = mutableListOf("前两项是整包 ZIP，下载后直接用「从本地导入 ZIP」；下面的是官方单文件，需自行打包。")
        urls.forEach { labels += it.first }
        AlertDialog.Builder(ctx)
            .setTitle("手动下载 · 点一项复制链接")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) return@setItems
                copyUrl(ctx, urls[which - 1].second)
                toast(ctx, "链接已复制")
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 多语向时先让用户选导入到哪个语向，再打开文件选择器。 */
    private fun startImportPick(ctx: Context, pairs: List<LanguagePair>) {
        if (pairs.size == 1) {
            importPair = pairs[0]
            zipLauncher.launch(arrayOf("*/*"))
            return
        }
        // 说明文字放进列表第一项（不可点），避免 setMessage + setItems 混用时列表不渲染。
        val labels = listOf("一个 ZIP 对应一个语向，请选择要导入的方向。") +
            pairs.map { "${it.source} → ${it.target}" }
        AlertDialog.Builder(ctx)
            .setTitle("导入到哪个语向？")
            .setItems(labels.toTypedArray()) { _, which ->
                if (which == 0) return@setItems
                importPair = pairs[which - 1]
                zipLauncher.launch(arrayOf("*/*"))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 独立入口：先从 ZIP 文件名识别语向，识别不出再让用户手选。 */
    private fun startImportAuto(ctx: Context, uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            val pair = OfflineTranslator.detectPairFromZip(ctx.applicationContext, uri)
            if (pair == null) {
                withContext(Dispatchers.Main) {
                    toast(ctx, "无法从 ZIP 识别语向，请手动选择")
                    startImportPick(ctx, OfflineTranslator.pairsFor(activeDirection(ctx)))
                }
                return@launch
            }
            val ok = OfflineTranslator.importFromZip(ctx.applicationContext, uri, pair)
            withContext(Dispatchers.Main) {
                toast(
                    ctx,
                    if (ok) "已识别并导入 ${pair.source} → ${pair.target}"
                    else "导入失败：ZIP 内需含该语向的模型文件（lex/model/vocab）",
                )
                refresh(ctx)
            }
        }
    }

    /** 导入本地 ZIP 为指定语向的翻译模型。 */
    private fun startImport(ctx: Context, uri: Uri, pair: LanguagePair) {
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = OfflineTranslator.importFromZip(ctx.applicationContext, uri, pair)
            withContext(Dispatchers.Main) {
                toast(
                    ctx,
                    if (ok) "已导入 ${pair.source} → ${pair.target}"
                    else "导入失败：ZIP 内需含该语向的模型文件（lex/model/vocab）",
                )
                refresh(ctx)
            }
        }
    }

    /** 下载并安装单个语向包：与语音同款双源策略，进度实时回显。 */
    private fun downloadPair(ctx: Context, pair: LanguagePair, pairs: List<LanguagePair>) {
        if (!StrictOfflineGuard.ensureAllowed(ctx)) {
            toast(ctx, "严格离线模式已开启，无法下载语言包（可在「离线模型与自检」关闭）")
            return
        }
        val source = LocalVoiceSettings.translationDownloadSource(ctx)
        lifecycleScope.launch(Dispatchers.IO) {
            val dialog =
                withContext(Dispatchers.Main) {
                    AlertDialog.Builder(ctx)
                        .setTitle("正在下载语言包")
                        .setMessage("${pair.source} → ${pair.target}\n正在连接下载源…")
                        .setCancelable(false)
                        .show()
                }
            val ok =
                OfflineTranslator.ensurePack(ctx.applicationContext, pair, source) { _, _, note ->
                    withContext(Dispatchers.Main) {
                        if (dialog.isShowing) dialog.setMessage("${pair.source} → ${pair.target}\n$note")
                    }
                }
            withContext(Dispatchers.Main) {
                runCatching { dialog.dismiss() }
                toast(ctx, if (ok) "已安装 ${pair.source} → ${pair.target}" else "下载失败，请检查网络后重试")
                refresh(ctx)
            }
        }
    }

    private fun deletePack(ctx: Context, pair: LanguagePair) {
        lifecycleScope.launch(Dispatchers.IO) {
            OfflineTranslator.delete(ctx, pair)
            OfflineTranslator.deleteImported(ctx, pair)
            withContext(Dispatchers.Main) {
                toast(ctx, "已删除 ${pair.source} → ${pair.target} 语言包")
                refresh(ctx)
            }
        }
    }

    /** 翻译模型的两条存放目录：自动下载（Foxlet 内部）+ 本地导入（跟随数据目录）。 */
    private fun modelDirs(ctx: Context): Pair<File, File> =
        Pair(OfflineTranslator.autoDownloadRoot(ctx), OfflineTranslator.importRoot(ctx))

    /** 显示两条模型目录及其内容（子目录/文件 + 大小），点某行复制完整路径。 */
    private fun showDirDialog(ctx: Context) {
        val (auto, imported) = modelDirs(ctx)
        val items = mutableListOf<String>()
        val paths = mutableListOf<String>()
        items += "自动下载目录（${formatSize(dirSize(auto))}）· ${displayPath(ctx, auto.absolutePath)}"
        paths += auto.absolutePath
        items += "本地导入目录（${formatSize(dirSize(imported))}）· ${displayPath(ctx, imported.absolutePath)}"
        paths += imported.absolutePath
        // 逐条目（子目录 + 散落的文件）列出，让「150MB 但显示未就绪」这类错位情况一目了然。
        listEntries(auto).forEach { items += "　${it.label}（${formatSize(it.size)}）"; paths += it.dir.absolutePath }
        listEntries(imported).forEach { items += "　${it.label}（${formatSize(it.size)}）"; paths += it.dir.absolutePath }
        items.add(0, "翻译语言包默认存到应用私有目录，跟随「数据位置」可放到使用者资料夹。（本行不可点）")
        paths.add(0, "")
        AlertDialog.Builder(ctx)
            .setTitle("模型存放位置 · 点一项复制路径")
            .setItems(items.toTypedArray()) { _, which ->
                if (which == 0) return@setItems
                copyText(ctx, paths[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private data class Entry(val dir: File, val size: Long, val label: String)

    /**
     * 目录的直属条目（子目录 + 散落文件）及各自大小。
     * 散落文件必须单列：模型文件直接放在导入根目录（没有 <from>-<to> 子目录）时，
     * 只有这里能看出来。
     */
    private fun listEntries(dir: File): List<Entry> =
        (dir.listFiles() ?: emptyArray())
            .map { f -> Entry(f, dirSize(f), if (f.isDirectory) "${f.name}/" else f.name) }
            .sortedByDescending { it.size }

    /** 确认后删除当前方向全部语言包（自动下载 + 本地导入）。 */
    private fun confirmDeleteAll(ctx: Context) {
        val direction = activeDirection(ctx)
        val pairs = OfflineTranslator.pairsFor(direction)
        val label = OfflineTranslator.chain(direction, true).label
        AlertDialog.Builder(ctx)
            .setTitle("删除翻译模型")
            .setMessage("将删除「$label」方向的全部语言包（共 ${pairs.size} 套），删除后需重新下载，不可恢复。")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    var ok = true
                    for (pair in pairs) {
                        ok = OfflineTranslator.delete(ctx, pair) && ok
                        ok = OfflineTranslator.deleteImported(ctx, pair) && ok
                    }
                    withContext(Dispatchers.Main) {
                        toast(ctx, if (ok) "已删除「$label」翻译模型" else "删除未完全完成，请重试")
                        refresh(ctx)
                    }
                }
            }
            .show()
    }

    /** 「模型驻留内存 → 自定义空闲时间」：输入分钟数写入 translate_keep_alive。 */
    private fun showCustomKeepAliveDialog(ctx: Context) {
        val current = LocalVoiceSettings.translateKeepAliveMinutes(ctx)
        val initial = if (current > 0) current.toString() else "10"
        val max = LocalVoiceSettings.MAX_CUSTOM_KEEP_ALIVE_MINUTES
        val density = ctx.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val input =
            EditText(ctx).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(initial)
                setSelection(initial.length)
                hint = "1 – $max"
            }
        val container =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad / 2, pad, 0)
                addView(
                    input,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
            }
        AlertDialog.Builder(ctx)
            .setTitle("自定义空闲时间")
            .setMessage("最后一次翻译完成后，模型空闲指定分钟数再卸载。可填 1 – $max 分钟。")
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val minutes = input.text.toString().trim().toIntOrNull()
                if (minutes == null || minutes !in 1..max) {
                    toast(ctx, "请输入 1 – $max 之间的分钟数")
                } else {
                    LocalVoiceSettings.setTranslateKeepAliveMinutes(ctx, minutes)
                    refresh(ctx)
                    toast(ctx, "已设为空闲 $minutes 分钟后卸载")
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 目录递归占用字节数；不存在返回 0。 */
    private fun dirSize(dir: File): Long {
        if (!dir.isDirectory) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    private fun formatSize(bytes: Long): String =
        when {
            bytes >= 1 shl 20 -> "%.1f MiB".format(bytes / 1048576.0)
            bytes >= 1 shl 10 -> "%.1f KiB".format(bytes / 1024.0)
            else -> "$bytes B"
        }

    /** 展示用路径：把统一模型根目录压成「models/」，直观体现模型已收敛到同一文件夹。 */
    private fun displayPath(ctx: Context, path: String): String {
        val root = ModelStorageRoots.root().absolutePath
        return if (path.startsWith(root)) "models/" + path.removePrefix(root).trimStart('/') else path
    }

    private fun packAdapter(ctx: Context, rows: List<Row>): BaseAdapter =
        object : BaseAdapter() {
            override fun getCount(): Int = rows.size
            override fun getItem(position: Int): Row = rows[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getViewTypeCount(): Int = 2
            override fun getItemViewType(position: Int): Int =
                if (rows[position] is Row.Header) 0 else 1
            override fun isEnabled(position: Int): Boolean = rows[position] is Row.Option
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
                when (val row = rows[position]) {
                    is Row.Header -> headerView(ctx, row.title)
                    is Row.Option -> optionView(ctx, row.title, row.subtitle)
                }
        }

    private fun headerView(ctx: Context, title: String): View {
        val d = ctx.resources.displayMetrics.density
        return TextView(ctx).apply {
            text = title
            textSize = 12f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            alpha = 0.7f
            setPadding((24 * d).toInt(), (12 * d).toInt(), (24 * d).toInt(), (6 * d).toInt())
        }
    }

    private fun optionView(ctx: Context, title: String, subtitle: String): View {
        val d = ctx.resources.displayMetrics.density
        val row =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                minimumHeight = (56 * d).toInt()
                setPadding((24 * d).toInt(), (10 * d).toInt(), (24 * d).toInt(), (10 * d).toInt())
            }
        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(
            TextView(ctx).apply {
                text = title
                textSize = 16f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
        )
        texts.addView(
            TextView(ctx).apply {
                text = subtitle
                textSize = 13f
                alpha = 0.65f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            },
        )
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun copyUrl(ctx: Context, url: String) {
        runCatching {
            val manager = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText("model download url", url))
            toast(ctx, "已复制下载地址：$url")
        }.onFailure { toast(ctx, url) }
    }

    /** 复制模型路径：与下载链接分开，提示语更贴合「位置」。 */
    private fun copyText(ctx: Context, text: String) {
        runCatching {
            val manager = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText("model path", text))
            toast(ctx, "已复制路径")
        }.onFailure { toast(ctx, text) }
    }

    private fun toast(ctx: Context, message: String) {
        runCatching { Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show() }
    }

    private fun refresh(ctx: Context) {
        if (!isAdded) return
        val translateOn = LocalVoiceSettings.isTranslateEnabled(ctx)
        val textOn = LocalVoiceSettings.isTextTranslateEnabled(ctx)
        val autoOn = LocalVoiceSettings.isAutoTranslateEnabled(ctx)
        translatePreference?.isChecked = translateOn
        reviewPreference?.apply {
            isVisible = translateOn && OfflineTranslator.isAvailable()
            isChecked = LocalVoiceSettings.isTranslationReviewEnabled(ctx)
        }
        translateDirectionPreference?.apply {
            isVisible = translateOn
            val d = LocalVoiceSettings.translateDirection(ctx)
            value = d
            summary = "当前：${OfflineTranslator.DIRECTION_LABELS[OfflineTranslator.DIRECTION_VALUES.indexOf(d).coerceAtLeast(0)]}"
        }
        textTranslatePreference?.apply {
            isVisible = OfflineTranslator.isAvailable()
            isChecked = textOn
        }
        textTranslateDirectionPreference?.apply {
            isVisible = (textOn || autoOn) && OfflineTranslator.isAvailable()
            val d = LocalVoiceSettings.textTranslateDirection(ctx)
            value = d
            summary = "当前：${OfflineTranslator.DIRECTION_LABELS[OfflineTranslator.DIRECTION_VALUES.indexOf(d).coerceAtLeast(0)]}"
        }
        autoTranslatePreference?.apply {
            isVisible = OfflineTranslator.isAvailable()
            isChecked = autoOn
        }
        packsPreference?.apply {
            isVisible = translateOn || textOn || autoOn
            summary =
                if (!OfflineTranslator.isAvailable()) {
                    "当前设备不支持（需 Android 9+ / arm64）"
                } else {
                    val d = activeDirection(ctx)
                    val n = OfflineTranslator.pairsFor(d).size
                    val note =
                        when {
                            d == "auto" -> "按输入语言二选一"
                            n > 1 -> "经英文中转，需装齐 $n 套"
                            else -> "单包直连"
                        }
                    "$note · 点此查看各包状态"
                }
        }
        allPacksPreference?.isVisible = (translateOn || textOn || autoOn) && OfflineTranslator.isAvailable()
        dirPreference?.apply {
            isVisible = (translateOn || textOn || autoOn) && OfflineTranslator.isAvailable()
            val (auto, imported) = modelDirs(ctx)
            summary = "自动下载 ${displayPath(ctx, auto.absolutePath)} · 导入 ${displayPath(ctx, imported.absolutePath)}"
        }
        deletePreference?.apply {
            isVisible = (translateOn || textOn || autoOn) && OfflineTranslator.isAvailable()
            val (auto, imported) = modelDirs(ctx)
            val size = dirSize(auto) + dirSize(imported)
            summary =
                if (size == 0L) "当前方向暂无已安装语言包"
                else "清理当前方向全部语言包 · 已占用 ${formatSize(size)}"
        }
        sourcePreference?.apply {
            val index = LocalVoiceSettings.translationDownloadSource(ctx)
            value = index.toString()
            summary = "当前：${ModelCatalog.SOURCES[index]}"
        }
        keepAlivePreference?.apply {
            val minutes = LocalVoiceSettings.translateKeepAliveMinutes(ctx)
            val raw = minutes.toString()
            val v = if (raw in KEEP_ALIVE_VALUES) raw else KEEP_ALIVE_CUSTOM
            value = v
            summary =
                if (v == KEEP_ALIVE_CUSTOM) {
                    "当前：自定义 · 空闲 $minutes 分钟后卸载"
                } else {
                    val idx = KEEP_ALIVE_VALUES.indexOf(v)
                    "当前：${KEEP_ALIVE_LABELS[idx.coerceAtLeast(0)]}"
                }
        }
        refreshDirectionSummaries(ctx)
    }

    /** 异步补齐方向摘要：写清该方向需要几套包、具体缺哪几套（两跳中转必须装齐两包）。 */
    private fun refreshDirectionSummaries(ctx: Context) {
        if (!OfflineTranslator.isAvailable()) return
        val app = ctx.applicationContext
        val targets =
            listOfNotNull(
                translateDirectionPreference?.let { it to LocalVoiceSettings.translateDirection(ctx) },
                textTranslateDirectionPreference?.let { it to LocalVoiceSettings.textTranslateDirection(ctx) },
            )
        if (targets.isEmpty()) return
        lifecycleScope.launch(Dispatchers.IO) {
            val details =
                targets.map { (pref, d) ->
                    val pairs = OfflineTranslator.pairsFor(d)
                    val states = pairs.map { OfflineTranslator.pairState(app, it) }
                    val ready = states.count {
                        it == OfflineTranslator.PairState.AUTO_READY ||
                            it == OfflineTranslator.PairState.IMPORTED_READY
                    }
                    val missing =
                        pairs
                            .filterIndexed { i, _ ->
                                states[i] == OfflineTranslator.PairState.MISSING ||
                                    states[i] == OfflineTranslator.PairState.MISPLACED
                            }
                            .map(OfflineTranslator::pairLabel)
                    val label =
                        if (d == "auto") "自动（中文 ⇄ 英文）" else OfflineTranslator.chain(d, true).label
                    val need = if (d == "auto") "按需二选一" else "需 ${pairs.size} 包"
                    val state =
                        if (missing.isEmpty()) "已就绪 $ready/${pairs.size}"
                        else "缺 ${missing.joinToString("、")}"
                    pref to "当前：$label · $need · $state"
                }
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                details.forEach { (pref, text) -> pref.summary = text }
            }
        }
    }

    private fun category(ctx: Context, key: String, title: String) =
        PreferenceCategory(ctx).apply {
            this.key = key
            this.title = title
            isIconSpaceReserved = false
        }

    private companion object {
        const val KEY_CATEGORY_TRANSLATE = "tr_category_translate"
        const val KEY_CATEGORY_RUNTIME = "tr_category_runtime"
        const val KEY_CATEGORY_PACKS = "tr_category_packs"
        const val KEY_TRANSLATE = "lv_translate"
        const val KEY_TRANSLATE_REVIEW = "lv_translate_review"
        const val KEY_TRANSLATE_DIRECTION = "lv_translate_direction"
        const val KEY_TRANSLATE_PACKS = "lv_translate_packs"
        const val KEY_TRANSLATE_ALL_PACKS = "tr_all_packs"
        const val KEY_TRANSLATE_MANUAL_URL = "tr_manual_url"
        const val KEY_TRANSLATE_IMPORT_ZIP = "lv_translate_import_zip"
        const val KEY_TRANSLATE_DIR = "lv_translate_dir"
        const val KEY_TRANSLATE_DELETE = "lv_translate_delete"
        const val KEY_TEXT_TRANSLATE = "lv_text_translate"
        const val KEY_TEXT_TRANSLATE_DIRECTION = "lv_text_translate_direction"
        const val KEY_AUTO_TRANSLATE = "lv_auto_translate"
        const val KEY_TRANSLATE_KEEP_ALIVE = "tr_keep_alive"
        const val KEY_TRANSLATE_SOURCE = "tr_download_source"
        const val KEEP_ALIVE_CUSTOM = "custom"
        val KEEP_ALIVE_VALUES = arrayOf("-1", "-2", "0", "5", "15", "30", KEEP_ALIVE_CUSTOM)
        val KEEP_ALIVE_LABELS = arrayOf(
            "常驻内存（最快）",
            "跟随键盘：打开时预加载 / 关闭后延迟卸载",
            "用完即卸载（最省内存）",
            "空闲 5 分钟后卸载",
            "空闲 15 分钟后卸载",
            "空闲 30 分钟后卸载",
            "自定义空闲时间…（自己填分钟数）",
        )
    }
}
