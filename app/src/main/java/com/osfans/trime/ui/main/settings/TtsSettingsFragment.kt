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
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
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
import androidx.preference.SwitchPreferenceCompat
import com.osfans.trime.R
import com.osfans.trime.ime.voice.LocalVoiceSettings
import com.osfans.trime.ime.voice.ModelStorageRoots
import com.osfans.trime.ime.voice.OfflineTtsEngine
import com.osfans.trime.ime.voice.StrictOfflineGuard
import com.osfans.trime.ime.voice.SystemTtsEngine
import com.osfans.trime.ime.voice.TtsController
import com.osfans.trime.ime.voice.TtsModelStore
import com.osfans.trime.ui.common.PaddingPreferenceFragment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * 离线朗读设置页（与「本地语音识别」「离线翻译」平级）。
 * Kokoro 中英双语单模型：一个模型通吃中英混排、音色统一。
 * 模型可按「下载并安装」列表入口一键下载自动安装，也可手动下载 / 本地 ZIP 导入 / 删除。
 * preference key 与旧版语音页保持一致，用户已保存的开关不会丢失。
 */
class TtsSettingsFragment : PaddingPreferenceFragment() {
    /** 模型选择弹窗的一行：分组标题不可点，选项带主/副两行文字。 */
    private sealed interface Row {
        data class Header(val title: String) : Row

        data class Option(val action: Int, val title: String, val subtitle: String) : Row
    }

    private val main = Handler(Looper.getMainLooper())
    private var enabledPreference: SwitchPreferenceCompat? = null
    private var systemEnginePreference: Preference? = null
    private var speakerPreference: ListPreference? = null
    private var modelCategoryPreference: PreferenceCategory? = null
    private var modelPreference: Preference? = null
    private var dirPreference: Preference? = null
    private var deletePreference: Preference? = null
    private var installJob: Job? = null
    private var progressDialog: AlertDialog? = null

    /** 朗读模型 ZIP 导入（SAF Uri 由 TtsModelStore 流式读取）。 */
    private val zipLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
            startImport(ctx, uri)
        }

    override fun onCreatePreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        val ctx = requireContext()
        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {
            addPreference(category(ctx, KEY_CATEGORY_TTS, "朗读开关"))

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_TTS
                    title = "朗读"
                    summary = "选中文本 / 识别 / 翻译结果可朗读。引擎可选内置 Kokoro（离线）或设备系统 TTS"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isTtsEnabled(ctx)
                    enabledPreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setTtsEnabled(ctx, newValue as Boolean)
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_TTS_ENGINE
                    title = "朗读引擎"
                    entries = arrayOf("内置 Kokoro（离线模型）", "系统 TTS（设备引擎）")
                    entryValues = arrayOf("builtin", "system")
                    isIconSpaceReserved = false
                    value = LocalVoiceSettings.ttsEngine(ctx)
                    summary = "当前：${if (LocalVoiceSettings.ttsEngine(ctx) == "system") "系统 TTS" else "内置 Kokoro"}"
                    setOnPreferenceChangeListener { _, newValue ->
                        val v = newValue as String
                        LocalVoiceSettings.setTtsEngine(ctx, v)
                        // 切走时停掉两套引擎的不同实例，避免残留朗读。
                        TtsController.stop()
                        summary = "当前：${if (v == "system") "系统 TTS" else "内置 Kokoro"}"
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_TTS_SYSTEM_ENGINE
                    title = "系统朗读引擎"
                    isIconSpaceReserved = false
                    systemEnginePreference = this
                    setOnPreferenceClickListener {
                        showSystemEngineDialog(ctx)
                        true
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_TTS_ENGINE_HELP
                    title = "安装 / 管理朗读引擎"
                    summary = "点此检测设备引擎，或打开系统设置安装离线引擎"
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        showEngineHelp(ctx)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_TTS_ON_RECOGNIZE
                    title = "朗读识别结果"
                    summary = "语音识别上屏后自动朗读一遍（需开启朗读总开关）"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isTtsOnRecognize(ctx)
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setTtsOnRecognize(ctx, newValue as Boolean)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_TTS_ON_TRANSLATE
                    title = "朗读翻译结果"
                    summary = "译文上屏后自动朗读一遍（需开启朗读总开关）"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isTtsOnTranslate(ctx)
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setTtsOnTranslate(ctx, newValue as Boolean)
                        true
                    }
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_TTS_SPEED
                    title = "朗读语速"
                    entries = arrayOf("较慢 0.8×", "正常 1.0×", "较快 1.2×", "快 1.4×")
                    entryValues = arrayOf("0.8", "1.0", "1.2", "1.4")
                    isIconSpaceReserved = false
                    val saved = LocalVoiceSettings.ttsSpeed(ctx)
                    value = saved.toString()
                    summary = "当前：${saved}×"
                    setOnPreferenceChangeListener { _, newValue ->
                        val v = (newValue as String).toFloatOrNull() ?: 1.0f
                        LocalVoiceSettings.setTtsSpeed(ctx, v)
                        summary = "当前：${v}×"
                        true
                    }
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_TTS_SPEAKER
                    title = "朗读音色"
                    speakerPreference = this
                    entries =
                        arrayOf(
                            "Maple · 英文女声", "Sol · 英文女声", "Vale · 英音女声", "中文女声 001",
                            "中文女声 002", "中文女声 003", "中文女声 004", "中文女声 005",
                            "中文女声 006", "中文女声 007", "中文女声 008", "中文女声 017",
                            "中文女声 018", "中文女声 019", "中文女声 021", "中文女声 022",
                            "中文女声 023", "中文女声 024", "中文女声 026", "中文女声 027",
                            "中文女声 028", "中文女声 032", "中文女声 036", "中文女声 038",
                            "中文女声 039", "中文女声 040", "中文女声 042", "中文女声 043",
                            "中文女声 044", "中文女声 046", "中文女声 047", "中文女声 048",
                            "中文女声 049", "中文女声 051", "中文女声 059", "中文女声 060",
                            "中文女声 067", "中文女声 070", "中文女声 071", "中文女声 072",
                            "中文女声 073", "中文女声 074", "中文女声 075", "中文女声 076",
                            "中文女声 077", "中文女声 078", "中文女声 079", "中文女声 083",
                            "中文女声 084", "中文女声 085", "中文女声 086", "中文女声 087",
                            "中文女声 088", "中文女声 090", "中文女声 092", "中文女声 093",
                            "中文女声 094", "中文女声 099", "中文男声 009", "中文男声 010",
                            "中文男声 011", "中文男声 012", "中文男声 013", "中文男声 014",
                            "中文男声 015", "中文男声 016", "中文男声 020", "中文男声 025",
                            "中文男声 029", "中文男声 030", "中文男声 031", "中文男声 033",
                            "中文男声 034", "中文男声 035", "中文男声 037", "中文男声 041",
                            "中文男声 045", "中文男声 050", "中文男声 052", "中文男声 053",
                            "中文男声 054", "中文男声 055", "中文男声 056", "中文男声 057",
                            "中文男声 058", "中文男声 061", "中文男声 062", "中文男声 063",
                            "中文男声 064", "中文男声 065", "中文男声 066", "中文男声 068",
                            "中文男声 069", "中文男声 080", "中文男声 081", "中文男声 082",
                            "中文男声 089", "中文男声 091", "中文男声 095", "中文男声 096",
                            "中文男声 097", "中文男声 098", "中文男声 100",
                        )
                    entryValues =
                        arrayOf(
                            "0", "1", "2", "3", "4", "5", "6", "7", "8", "9", "10", "11",
                            "12", "13", "14", "15", "16", "17", "18", "19", "20", "21", "22", "23",
                            "24", "25", "26", "27", "28", "29", "30", "31", "32", "33", "34", "35",
                            "36", "37", "38", "39", "40", "41", "42", "43", "44", "45", "46", "47",
                            "48", "49", "50", "51", "52", "53", "54", "55", "56", "57", "58", "59",
                            "60", "61", "62", "63", "64", "65", "66", "67", "68", "69", "70", "71",
                            "72", "73", "74", "75", "76", "77", "78", "79", "80", "81", "82", "83",
                            "84", "85", "86", "87", "88", "89", "90", "91", "92", "93", "94", "95",
                            "96", "97", "98", "99", "100", "101", "102",
                        )
                    isIconSpaceReserved = false
                    val saved = LocalVoiceSettings.ttsSpeaker(ctx)
                    value = saved.toString()
                    summary = "当前：${entryValues.indexOf(saved.toString()).takeIf { it >= 0 }?.let { entries[it] } ?: "中文女声 001"}"
                    setOnPreferenceChangeListener { _, newValue ->
                        val v = (newValue as String).toIntOrNull() ?: 3
                        LocalVoiceSettings.setTtsSpeaker(ctx, v)
                        summary = "当前：${entries[entryValues.indexOf(newValue)]}"
                        true
                    }
                },
            )

            modelCategoryPreference = category(ctx, KEY_CATEGORY_MODEL, "朗读模型")
            addPreference(modelCategoryPreference!!)

            addPreference(
                Preference(ctx).apply {
                    key = KEY_TTS_MODEL
                    title = "下载并安装模型"
                    isIconSpaceReserved = false
                    modelPreference = this
                    setOnPreferenceClickListener {
                        showModelManager(ctx)
                        true
                    }
                },
            )

            // 与语音一致的独立「从本地导入 ZIP」项。
            addPreference(
                Preference(ctx).apply {
                    key = KEY_TTS_IMPORT_ZIP
                    title = "从本地导入模型（ZIP）"
                    summary = "选择已下载的模型包，自动安装并设为当前"
                    isIconSpaceReserved = false
                    isSelectable = true
                    setOnPreferenceClickListener {
                        zipLauncher.launch(arrayOf("*/*"))
                        true
                    }
                },
            )

            // 模型存放位置：点开可复制完整路径。
            addPreference(
                Preference(ctx).apply {
                    key = KEY_TTS_DIR
                    title = "模型存放位置"
                    isIconSpaceReserved = false
                    dirPreference = this
                    setOnPreferenceClickListener {
                        showDirDialog(ctx)
                        true
                    }
                },
            )

            // 删除模型：独立入口，无论是否已安装都可见。
            addPreference(
                Preference(ctx).apply {
                    key = KEY_TTS_DELETE
                    title = "删除模型"
                    isIconSpaceReserved = false
                    deletePreference = this
                    setOnPreferenceClickListener {
                        confirmDelete(ctx, TtsModelStore.Lang.ZH)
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

    /** 朗读模型管理：与语音一致的列表式「下载并安装」入口。 */
    private fun showModelManager(ctx: Context) {
        val lang = TtsModelStore.Lang.ZH
        val ready = TtsModelStore.isReady(ctx, lang)
        val rows =
            buildList {
                add(Row.Header("可下载模型（1 种）· 点击下载并安装"))
                add(
                    Row.Option(
                        ACTION_INSTALL,
                        "Kokoro 中英双语（v1_1 int8 · 103 音色）",
                        if (ready) "已安装 · 点击试听或管理" else "约 138 MiB · 点击下载并安装",
                    ),
                )
            }
        AlertDialog.Builder(ctx)
            .setTitle("下载并安装朗读模型")
            .setAdapter(modelAdapter(ctx, rows)) { dialog, which ->
                val row = rows.getOrNull(which) as? Row.Option ?: return@setAdapter
                dialog.dismiss()
                when (row.action) {
                    ACTION_INSTALL ->
                        if (ready) showInstalledActions(ctx, lang) else startInstall(ctx, lang)
                }
            }
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton("从本地导入 ZIP") { _, _ -> zipLauncher.launch(arrayOf("*/*")) }
            .setNegativeButton("手动下载（复制链接）") { _, _ -> showManualDownload(ctx, lang) }
            .show()
    }

    /** 已就绪后的操作：试听 / 手动下载 / 删除。 */
    private fun showInstalledActions(ctx: Context, lang: TtsModelStore.Lang) {
        // 说明放进列表第一项（不可点），避免 setMessage + setItems 混用时列表不渲染。
        val actions = arrayOf(
            "一个模型直接朗读中英文，音色统一、不切换。\n目录：${displayPath(ctx, TtsModelStore.dir(ctx, lang).absolutePath)}（本行不可点）",
            "试听一句（中英混排）",
            "手动下载（复制链接）",
            "从本地导入 ZIP",
            "删除模型",
        )
        AlertDialog.Builder(ctx)
            .setTitle("Kokoro 中英双语 · 已安装")
            .setItems(actions) { _, which ->
                when (which) {
                    1 ->
                        TtsController.speakForTest(
                            ctx,
                            "你好，这是离线朗读测试。Hello, this is offline text to speech. 中英混排，音色统一。",
                            lang,
                        )
                    2 -> showManualDownload(ctx, lang)
                    3 -> zipLauncher.launch(arrayOf("*/*"))
                    4 -> confirmDelete(ctx, lang)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 手动下载：列出镜像与官方链接，点某项复制。 */
    private fun showManualDownload(ctx: Context, lang: TtsModelStore.Lang) {
        val urls = TtsModelStore.manualDownloadUrls(lang)
        val labels = listOf("下载后是一个 ZIP，不要解压或改动；再用「从本地导入 ZIP」装进来。（本行不可点）") +
            urls.map { it.first }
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

    /** 下载并安装朗读模型（复用统一进度对话框）。 */
    private fun startInstall(ctx: Context, lang: TtsModelStore.Lang) {
        if (!StrictOfflineGuard.ensureAllowed(ctx)) {
            toast(ctx, "严格离线模式已开启，无法下载模型（可在「离线模型与自检」关闭）")
            return
        }
        runInstall(ctx, "下载${lang.label}模型") { _, onStage ->
            withContext(Dispatchers.IO) {
                TtsModelStore.install(
                    ctx.applicationContext,
                    { true },
                    { phase, percent, note -> onStage(phase, percent, note) },
                    lang,
                )
                // 注意：不在此处调 refresh(ctx)——这里在 IO 线程，refresh 会碰 Preference 视图。
                // runInstall 的 finally 已保证安装完成后在主线程刷新一次。
                // 安装完成立即预热，之后首次朗读零延迟。
                OfflineTtsEngine.prewarm(ctx.applicationContext)
                TtsModelStore.modelFile(ctx.applicationContext, lang)
            }
        }
    }

    /** 从本地 ZIP 导入朗读模型。 */
    private fun startImport(ctx: Context, uri: Uri) =
        runInstall(ctx, "导入朗读模型") { _, _ ->
            withContext(Dispatchers.IO) {
                val lang = TtsModelStore.Lang.ZH
                OfflineTtsEngine.unload(lang)
                if (!TtsModelStore.importFromZip(ctx.applicationContext, uri, lang)) {
                    throw IOException("朗读模型导入失败：ZIP 内容不符合 Kokoro 模型规格")
                }
                // 同 startInstall：不在 IO 线程调 refresh，交给 runInstall 的 finally。
                OfflineTtsEngine.prewarm(ctx.applicationContext)
                TtsModelStore.modelFile(ctx.applicationContext, lang)
            }
        }

    /** 删除朗读模型：先释放 native，再删文件。 */
    private fun confirmDelete(ctx: Context, lang: TtsModelStore.Lang) {
        val dir = TtsModelStore.dir(ctx, lang)
        AlertDialog.Builder(ctx)
            .setTitle("删除${lang.label}朗读模型")
            .setMessage("将从 ${displayPath(ctx, dir.absolutePath)} 删除 Kokoro 朗读模型（约 190 MB）。删除后需重新下载，不可恢复。")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    OfflineTtsEngine.unload(lang)
                    val ok = TtsModelStore.uninstall(ctx.applicationContext, lang)
                    withContext(Dispatchers.Main) {
                        toast(ctx, if (ok) "${lang.label}朗读模型已删除" else "删除失败")
                        refresh(ctx)
                    }
                }
            }
            .show()
    }

    /** 显示朗读模型目录，点一下复制完整路径。 */
    private fun showDirDialog(ctx: Context) {
        val dir = TtsModelStore.dir(ctx, TtsModelStore.Lang.ZH)
        AlertDialog.Builder(ctx)
            .setTitle("朗读模型存放位置")
            .setMessage("目录：${dir.absolutePath}\n\n点「复制路径」把完整路径复制到剪贴板。")
            .setPositiveButton("复制路径") { _, _ -> copyText(ctx, dir.absolutePath) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 复制模型路径：与下载链接分开，提示语更贴合「位置」。 */
    private fun copyText(ctx: Context, text: String) {
        runCatching {
            val manager = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText("model path", text))
            toast(ctx, "已复制路径")
        }.onFailure { toast(ctx, text) }
    }

    /** 选择系统 TTS 引擎：列出设备已装引擎，可回到「系统默认」。 */
    private fun showSystemEngineDialog(ctx: Context) {
        val engines = SystemTtsEngine.engines(ctx)
        val labels = mutableListOf("系统默认引擎")
        val packages = mutableListOf("")
        for (e in engines) {
            val hint = if (SystemTtsEngine.likelySupportsChinese(e.packageName)) " · 中文" else ""
            labels += "${e.label}$hint"
            packages += e.packageName
        }
        val saved = LocalVoiceSettings.systemTtsEngine(ctx)
        val checked = packages.indexOf(saved).takeIf { it >= 0 } ?: 0
        AlertDialog.Builder(ctx)
            .setTitle("系统朗读引擎")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { dialog, which ->
                LocalVoiceSettings.setSystemTtsEngine(ctx, packages[which])
                TtsController.stop()
                dialog.dismiss()
                refresh(ctx)
                toast(ctx, "已选择：${labels[which]}")
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 安装/管理引擎引导：先检测，无引擎时给出开源离线引擎的获取方式。 */
    private fun showEngineHelp(ctx: Context) {
        val engines = SystemTtsEngine.engines(ctx)
        if (engines.isNotEmpty()) {
            val msg =
                buildString {
                    append("已检测到 ${engines.size} 个系统朗读引擎：\n\n")
                    for (e in engines.take(8)) {
                        val hint = if (SystemTtsEngine.likelySupportsChinese(e.packageName)) "（支持中文）" else ""
                        append("· ${e.label}$hint\n")
                    }
                    append("\n点「系统朗读引擎」可切换使用哪一个。若中文无声，请到系统设置下载对应中文语音包。")
                }
            AlertDialog.Builder(ctx)
                .setTitle("系统朗读引擎检测")
                .setMessage(msg)
                .setPositiveButton("打开系统设置") { _, _ -> SystemTtsEngine.openSystemSettings(ctx) }
                .setNeutralButton("试听一句") { _, _ ->
                    SystemTtsEngine.speak(
                        ctx,
                        "你好，这是系统朗读引擎测试。Hello, this is a system TTS test. 123",
                        speed = LocalVoiceSettings.ttsSpeed(ctx),
                        engine = LocalVoiceSettings.systemTtsEngine(ctx),
                    )
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        } else {
            AlertDialog.Builder(ctx)
                .setTitle("未检测到朗读引擎")
                .setMessage(
                    "设备尚未安装系统朗读引擎。推荐安装开源离线引擎后回到此处切换「系统 TTS」：\n\n" +
                        "· SherpaTTS（org.woheller69.ttsengine）：F-Droid / GitHub 搜 woheller69/ttsEngine\n" +
                        "· VoxSherpa：GitHub 搜 VoxSherpa-TTS（支持 Kokoro / Piper）\n" +
                        "· MultiTTS / tts-server-android：国内开源朗读圈常用\n\n" +
                        "也可直接在系统设置里启用讯飞/百度等自带引擎（需下载中文语音包）。",
                )
                .setPositiveButton("打开系统设置") { _, _ -> SystemTtsEngine.openSystemSettings(ctx) }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun modelAdapter(ctx: Context, rows: List<Row>): BaseAdapter =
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

    /** 下载安装与本地 ZIP 导入共用的进度对话框、结果提示与错误处理。 */
    private fun runInstall(
        ctx: Context,
        initialPhase: String,
        installBlock: suspend (
            active: () -> Boolean,
            onStage: suspend (String, Int, String) -> Unit,
        ) -> File,
    ) {
        val density = ctx.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val progress =
            ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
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
                text = getString(R.string.local_asr_progress, initialPhase, 0, "")
            }
        val container =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(pad, pad, pad, 0)
                addView(progress)
                addView(detail)
            }
        val dialog =
            AlertDialog.Builder(ctx)
                .setTitle("正在安装朗读模型")
                .setView(container)
                .setCancelable(false)
                .setNegativeButton(android.R.string.cancel) { _, _ -> installJob?.cancel() }
                .show()
        progressDialog = dialog

        installJob =
            viewLifecycleOwner.lifecycleScope.launch {
                try {
                    val dir =
                        installBlock({ isActive }) { phase, percent, note ->
                            withContext(Dispatchers.Main) {
                                if (!isAdded) return@withContext
                                val pct = percent.coerceIn(0, 100)
                                progress.progress = pct
                                detail.text = getString(R.string.local_asr_progress, phase, pct, note)
                            }
                        }
                    withContext(Dispatchers.Main) {
                        AlertDialog.Builder(ctx)
                            .setTitle("朗读模型安装完成")
                            .setMessage("已安装到：${displayPath(ctx, dir.absolutePath)}")
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                } catch (_: CancellationException) {
                    main.post { toast(ctx, "安装已取消") }
                } catch (t: Throwable) {
                    withContext(Dispatchers.Main) {
                        AlertDialog.Builder(ctx)
                            .setTitle("朗读模型安装未完成")
                            .setMessage("原因：${t.message ?: t.javaClass.simpleName}")
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                } finally {
                    main.post {
                        runCatching { dialog.dismiss() }
                        if (progressDialog === dialog) progressDialog = null
                        if (isAdded) refresh(ctx)
                    }
                }
            }
    }

    private fun displayPath(ctx: Context, path: String): String {
        val root = ModelStorageRoots.root().absolutePath
        return if (path.startsWith(root)) "models/" + path.removePrefix(root).trimStart('/') else path
    }

    private fun copyUrl(ctx: Context, url: String) {
        runCatching {
            val manager = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText("model download url", url))
            toast(ctx, "已复制下载地址：$url")
        }.onFailure { toast(ctx, url) }
    }

    private fun toast(ctx: Context, message: String) {
        runCatching { Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show() }
    }

    private fun refresh(ctx: Context) {
        if (!isAdded) return
        enabledPreference?.isChecked = LocalVoiceSettings.isTtsEnabled(ctx)
        val isSystem = LocalVoiceSettings.ttsEngine(ctx) == "system"

        // 系统引擎模式：隐藏 Kokoro 专属的音色与模型分类；内置模式：隐藏系统引擎选择项。
        speakerPreference?.isVisible = !isSystem
        modelCategoryPreference?.isVisible = !isSystem
        systemEnginePreference?.isVisible = isSystem
        if (isSystem) {
            val saved = LocalVoiceSettings.systemTtsEngine(ctx)
            val match = SystemTtsEngine.engines(ctx).firstOrNull { it.packageName == saved }
            systemEnginePreference?.summary =
                when {
                    saved.isEmpty() -> "系统默认 · ${SystemTtsEngine.engines(ctx).size} 个引擎可用"
                    match != null -> match.label
                    else -> "已选引擎未安装（$saved），点此重选"
                }
        }

        modelPreference?.summary =
            when {
                !OfflineTtsEngine.isAvailable() -> "当前设备不支持（需 Android 9+ / arm64）"
                TtsModelStore.isReady(ctx) -> "已就绪 · Kokoro 中英双语单模型（点此管理）"
                else -> "未下载（约 138 MB，点此下载并安装）"
            }
        val ready = TtsModelStore.isReady(ctx)
        dirPreference?.summary = displayPath(ctx, TtsModelStore.dir(ctx).absolutePath)
        deletePreference?.summary = if (ready) "已安装 · 点击删除并重新下载" else "未安装，无需删除"
    }

    private fun category(ctx: Context, key: String, title: String) =
        PreferenceCategory(ctx).apply {
            this.key = key
            this.title = title
            isIconSpaceReserved = false
        }

    private companion object {
        const val ACTION_INSTALL = 0
        const val KEY_CATEGORY_TTS = "tts_category_tts"
        const val KEY_CATEGORY_MODEL = "tts_category_model"
        const val KEY_TTS = "lv_tts"
        const val KEY_TTS_ENGINE = "lv_tts_engine"
        const val KEY_TTS_SYSTEM_ENGINE = "lv_tts_system_engine"
        const val KEY_TTS_ENGINE_HELP = "lv_tts_engine_help"
        const val KEY_TTS_ON_RECOGNIZE = "lv_tts_on_recognize"
        const val KEY_TTS_ON_TRANSLATE = "lv_tts_on_translate"
        const val KEY_TTS_SPEED = "lv_tts_speed"
        const val KEY_TTS_SPEAKER = "lv_tts_speaker"
        const val KEY_TTS_MODEL = "lv_tts_model"
        const val KEY_TTS_IMPORT_ZIP = "lv_tts_import_zip"
        const val KEY_TTS_DIR = "lv_tts_dir"
        const val KEY_TTS_DELETE = "lv_tts_delete"
    }
}
