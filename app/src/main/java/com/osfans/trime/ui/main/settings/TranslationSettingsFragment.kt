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
    private var translateDirectionPreference: ListPreference? = null
    private var packsPreference: Preference? = null
    private var textTranslatePreference: SwitchPreferenceCompat? = null
    private var textTranslateDirectionPreference: ListPreference? = null
    private var dirPreference: Preference? = null
    private var deletePreference: Preference? = null
    private var keepAlivePreference: ListPreference? = null

    /** 翻译语言包 ZIP 导入前暂存的目标语向（多语向时先选再挑文件）。 */
    private var importPair: LanguagePair? = null
    private val zipLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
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

            addPreference(category(ctx, KEY_CATEGORY_RUNTIME, "运行"))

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
                            startImportPick(ctx, OfflineTranslator.pairsFor(activeDirection(ctx)))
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

    /** 当前活动的翻译方向：文本翻译开关开启时按文本方向，否则按语音方向。 */
    private fun activeDirection(ctx: Context): String =
        if (LocalVoiceSettings.isTextTranslateEnabled(ctx)) {
            LocalVoiceSettings.textTranslateDirection(ctx)
        } else {
            LocalVoiceSettings.translateDirection(ctx)
        }

    /** 语言包管理：与语音一致的列表式「下载并安装」入口。 */
    private fun showPacks(ctx: Context) {
        if (!OfflineTranslator.isAvailable()) {
            AlertDialog.Builder(ctx)
                .setTitle("下载并安装语言包")
                .setMessage("当前设备不支持离线翻译：需要 Android 9 及以上、64 位 arm64 设备。")
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val direction = activeDirection(ctx)
        val pairs = OfflineTranslator.pairsFor(direction)
        val label = OfflineTranslator.chain(direction, true).label
        lifecycleScope.launch(Dispatchers.IO) {
            val auto = pairs.associateWith { OfflineTranslator.installed(ctx, it) != null }
            val imported = pairs.associateWith { OfflineTranslator.importedReady(ctx, it) }
            withContext(Dispatchers.Main) {
                if (!isAdded) return@withContext
                val rows =
                    buildList {
                        add(Row.Header("当前方向：$label · 点击下载并安装"))
                        pairs.forEachIndexed { idx, pair ->
                            val state =
                                when {
                                    auto[pair] == true -> "已就绪 · 点击检查/管理"
                                    imported[pair] == true -> "已导入（本地 ZIP）· 点击管理"
                                    else -> "未就绪（约 50 MiB）· 点击下载并安装"
                                }
                            add(Row.Option(idx, "${pair.source} → ${pair.target}", state))
                        }
                    }
                AlertDialog.Builder(ctx)
                    .setTitle("下载并安装翻译语言包")
                    .setAdapter(packAdapter(ctx, rows)) { dialog, which ->
                        val row = rows.getOrNull(which) as? Row.Option ?: return@setAdapter
                        dialog.dismiss()
                        val pair = pairs[row.index]
                        val ready = auto[pair] == true || imported[pair] == true
                        if (ready) showPackActions(ctx, pairs, pair) else downloadPair(ctx, pair, pairs)
                    }
                    .setPositiveButton(android.R.string.ok, null)
                    .setNeutralButton("从本地导入 ZIP") { _, _ -> startImportPick(ctx, pairs) }
                    .setNegativeButton("手动下载（复制链接）") { _, _ -> showManualDownload(ctx, pairs) }
                    .show()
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

    /** 手动下载：列出当前方向各语向的下载链接，点某项复制到剪贴板。 */
    private fun showManualDownload(ctx: Context, pairs: List<LanguagePair>) {
        val urls = OfflineTranslator.manualDownloadUrls(pairs)
        if (urls.isEmpty()) {
            toast(ctx, "暂无可复制的下载链接")
            return
        }
        AlertDialog.Builder(ctx)
            .setTitle("手动下载 · 点一项复制链接")
            .setMessage("下载后请把文件按语向整理成 ZIP，再用「从本地导入 ZIP」装进来。")
            .setItems(urls.map { it.first }.toTypedArray()) { _, which ->
                copyUrl(ctx, urls[which].second)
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
        AlertDialog.Builder(ctx)
            .setTitle("导入到哪个语向？")
            .setMessage("一个 ZIP 对应一个语向，请选择要导入的方向。")
            .setItems(pairs.map { "${it.source} → ${it.target}" }.toTypedArray()) { _, which ->
                importPair = pairs[which]
                zipLauncher.launch(arrayOf("*/*"))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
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

    /** 下载并安装单个语向包（复用统一进度对话框）。 */
    private fun downloadPair(ctx: Context, pair: LanguagePair, pairs: List<LanguagePair>) {
        lifecycleScope.launch(Dispatchers.IO) {
            val dialog =
                withContext(Dispatchers.Main) {
                    AlertDialog.Builder(ctx)
                        .setTitle("正在下载语言包")
                        .setMessage("${pair.source} → ${pair.target}\n每套约 50 MiB，请保持网络连接…")
                        .setCancelable(false)
                        .show()
                }
            val ok = OfflineTranslator.prepare(ctx, pair) != null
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

    /** 显示两条模型目录，点某行复制完整路径。 */
    private fun showDirDialog(ctx: Context) {
        val (auto, imported) = modelDirs(ctx)
        val autoSize = dirSize(auto)
        val importedSize = dirSize(imported)
        val items =
            arrayOf(
                "自动下载目录（${formatSize(autoSize)}）",
                "本地导入目录（${formatSize(importedSize)}）",
            )
        val paths = arrayOf(auto.absolutePath, imported.absolutePath)
        AlertDialog.Builder(ctx)
            .setTitle("模型存放位置 · 点一项复制路径")
            .setMessage("翻译语言包默认存到应用私有目录，跟随「数据位置」可放到使用者资料夹。")
            .setItems(items) { _, which -> copyText(ctx, paths[which]) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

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
        translatePreference?.isChecked = translateOn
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
            isVisible = textOn && OfflineTranslator.isAvailable()
            val d = LocalVoiceSettings.textTranslateDirection(ctx)
            value = d
            summary = "当前：${OfflineTranslator.DIRECTION_LABELS[OfflineTranslator.DIRECTION_VALUES.indexOf(d).coerceAtLeast(0)]}"
        }
        packsPreference?.apply {
            isVisible = translateOn || textOn
            summary =
                if (!OfflineTranslator.isAvailable()) {
                    "当前设备不支持（需 Android 9+ / arm64）"
                } else {
                    val n = OfflineTranslator.pairsFor(activeDirection(ctx)).size
                    "当前方向需要 $n 套语言包 · 点此下载并安装"
                }
        }
        dirPreference?.apply {
            isVisible = (translateOn || textOn) && OfflineTranslator.isAvailable()
            val (auto, imported) = modelDirs(ctx)
            summary = "自动下载 ${displayPath(ctx, auto.absolutePath)} · 导入 ${displayPath(ctx, imported.absolutePath)}"
        }
        deletePreference?.apply {
            isVisible = (translateOn || textOn) && OfflineTranslator.isAvailable()
            val (auto, imported) = modelDirs(ctx)
            val size = dirSize(auto) + dirSize(imported)
            summary =
                if (size == 0L) "当前方向暂无已安装语言包"
                else "清理当前方向全部语言包 · 已占用 ${formatSize(size)}"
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
        const val KEY_TRANSLATE_DIRECTION = "lv_translate_direction"
        const val KEY_TRANSLATE_PACKS = "lv_translate_packs"
        const val KEY_TRANSLATE_IMPORT_ZIP = "lv_translate_import_zip"
        const val KEY_TRANSLATE_DIR = "lv_translate_dir"
        const val KEY_TRANSLATE_DELETE = "lv_translate_delete"
        const val KEY_TEXT_TRANSLATE = "lv_text_translate"
        const val KEY_TEXT_TRANSLATE_DIRECTION = "lv_text_translate_direction"
        const val KEY_TRANSLATE_KEEP_ALIVE = "tr_keep_alive"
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
