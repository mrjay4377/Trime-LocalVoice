/*
 * 本地语音识别设置：只保留本地语音。
 * 模型可一键下载自动安装、手动下载后用本地 ZIP 导入，也兼容直接放到 voice 目录。
 * 识别全程在设备本地完成。
 *
 * 注意：AndroidX Preference 弹出列表对话框时按 key 查找目标 Preference，
 * 所有 Preference 必须设置唯一 key，否则会拿到错误的 Preference 强转崩溃。
 */
package com.osfans.trime.ui.main.settings

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import androidx.recyclerview.widget.RecyclerView
import com.osfans.trime.R
import com.osfans.trime.ime.voice.AudioRecorder
import com.osfans.trime.ime.voice.InstalledModel
import com.osfans.trime.ime.voice.LocalVoicePackage
import com.osfans.trime.ime.voice.LocalVoiceSettings
import com.osfans.trime.ime.voice.ModelCatalog
import com.osfans.trime.ime.voice.ModelInstaller
import com.osfans.trime.ime.voice.ModelVariant
import com.osfans.trime.ime.voice.NeuralPunctuator
import com.osfans.trime.ime.voice.OfflineTranslator
import com.osfans.trime.ime.voice.OfflineTtsEngine
import com.osfans.trime.ime.voice.PunctuationModels
import com.osfans.trime.ime.voice.TtsController
import com.osfans.trime.ime.voice.TtsModelStore
import com.osfans.trime.ime.voice.VoiceLifecycle
import com.osfans.trime.core.data.UserDataManager
import com.osfans.trime.ime.voice.VoiceCorrections
import com.osfans.trime.ime.voice.VoiceHotwordBook
import com.osfans.trime.ime.voice.VoiceModels
import com.osfans.trime.ui.common.PaddingPreferenceFragment
import io.github.yinvoker.foxlet.LanguagePair
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class LocalAsrSettingsFragment : PaddingPreferenceFragment() {

    /** 模型选择弹窗的一行：分组标题不可点，选项带主/副两行文字。 */
    private sealed interface EngineRow {
        data class Header(val title: String) : EngineRow

        data class Option(val value: String, val title: String, val subtitle: String) : EngineRow
    }

    private val main = Handler(Looper.getMainLooper())
    private var permissionPreference: Preference? = null
    private var vendorPreference: Preference? = null
    private var threadsPreference: ListPreference? = null
    private var languagePreference: ListPreference? = null
    private var keepAlivePreference: ListPreference? = null
    private var powerSavePreference: SwitchPreferenceCompat? = null
    private var neuralPunctuationPreference: SwitchPreferenceCompat? = null
    private var punctModelPreference: Preference? = null
    private var streamBackupPreference: SwitchPreferenceCompat? = null
    private var streamBackupFamilyPreference: ListPreference? = null
    private var sourcePreference: Preference? = null
    private var itnPreference: SwitchPreferenceCompat? = null
    private var conversionPreference: ListPreference? = null
    private var translatePreference: SwitchPreferenceCompat? = null
    private var translateDirectionPreference: ListPreference? = null
    private var translatePacksPreference: Preference? = null
    private var textTranslatePreference: SwitchPreferenceCompat? = null
    private var textTranslateDirectionPreference: ListPreference? = null
    private var ttsModelPreference: Preference? = null
    private var unloadDelayPreference: ListPreference? = null
    private var hotwordsCustomPreference: Preference? = null
    private var correctionsPreference: Preference? = null
    private var modelsPreference: Preference? = null
    private var deletePreference: Preference? = null
    private var userDirPreference: SwitchPreferenceCompat? = null
    private var lockSilencePreference: ListPreference? = null
    private var installJob: Job? = null
    private var progressDialog: AlertDialog? = null

    /** 选择本地 ZIP 模型包；SAF Uri 由 ModelInstaller 流式读取，不需要存储权限。 */
    private val openZipLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
            startImport(ctx, uri, queryDisplayName(ctx, uri))
        }

    /** 选择本地标点模型 ZIP；SAF Uri 由 PunctuationModels 流式读取。 */
    private val punctZipLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
            startPunctImport(ctx, uri)
        }

    /** 朗读模型 ZIP 导入（SAF Uri 由 TtsModelStore 流式读取）。 */
    private val ttsZipLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
            startTtsImport(ctx, uri)
        }

    /** 翻译语言包 ZIP 导入前暂存的目标语向（多语向时先选再挑文件）。 */
    private var translationImportPair: LanguagePair? = null
    private val translationZipLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@registerForActivityResult
            val ctx = context ?: return@registerForActivityResult
            val pair = translationImportPair ?: return@registerForActivityResult
            translationImportPair = null
            startTranslationZipImport(ctx, uri, pair)
        }

    /** 引导去系统设置授予「所有文件访问权限」，之后模型可直接放在使用者资料夹并被 native 读取。 */
    private val allFilesLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            // 返回后刷新：若已授权且选了资料夹，用户目录即生效
            context?.let(::refresh)
        }

    override fun onCreatePreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        val ctx = requireContext()
        // 每次打开设置页都刷新 voice/installed.txt，方便在文件管理器里核对模型到底装在哪。
        ModelInstaller.writeInstalledIndex(ctx)

        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {
            // 参照咩版「识别服务与模型」页：先「语音输入」开关组，再「识别服务与模型」，最后识别选项。
            addPreference(category(ctx, KEY_CATEGORY_BASIC, "语音输入"))

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_ENABLED
                    title = getString(R.string.local_asr_enabled)
                    summary = getString(R.string.local_asr_enabled_summary)
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isEnabled(ctx)
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setEnabled(ctx, newValue as Boolean)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_SPACE_VOICE
                    title = "长按空格语音"
                    summary = "开启后长按空格键即可按住说话、松手识别；短按空格照常输入，不依赖主题设置"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isSpaceVoiceOn(ctx)
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setSpaceVoiceOn(ctx, newValue as Boolean)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_SPACE_VOICE_LOCK
                    title = "长按空格锁定语音（松手不停）"
                    summary = "开启后长按空格开始录音、松手不结束；检测到连续静音自动判定说完并上屏，也可再按一次空格主动结束。需先开启「长按空格语音」"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isSpaceVoiceLockOn(ctx)
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setSpaceVoiceLockOn(ctx, newValue as Boolean)
                        true
                    }
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_SPACE_VOICE_LOCK_SILENCE
                    title = "锁定语音 · 说完判定（静音时长）"
                    summary = "停说多久后自动结束并识别"
                    entries = arrayOf("1 秒", "1.5 秒（推荐）", "2 秒", "3 秒", "自定义…")
                    entryValues = arrayOf("1000", "1500", "2000", "3000", "custom")
                    value = LocalVoiceSettings.spaceVoiceLockSilenceMs(ctx).toString()
                    isIconSpaceReserved = false
                    lockSilencePreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        val raw = (newValue as String)
                        if (raw == CUSTOM_LOCK_SILENCE) {
                            // 选中「自定义」不立即写值：弹输入框，确认后写、取消则回到原选中项。
                            promptCustomLockSilence(ctx)
                            false
                        } else {
                            LocalVoiceSettings.setSpaceVoiceLockSilenceMs(ctx, raw.toIntOrNull() ?: 1500)
                            refresh(ctx)
                            true
                        }
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_PERMISSION
                    title = getString(R.string.local_asr_permission)
                    isIconSpaceReserved = false
                    isSelectable = true
                    permissionPreference = this
                    setOnPreferenceClickListener {
                        if (!AudioRecorder.hasPermission(ctx)) {
                            @Suppress("DEPRECATION")
                            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_MIC)
                        }
                        true
                    }
                },
            )

            addPreference(category(ctx, KEY_CATEGORY_MODELS, "模型与引擎"))

            addPreference(
                Preference(ctx).apply {
                    key = KEY_VENDOR
                    title = getString(R.string.local_asr_vendor)
                    isIconSpaceReserved = false
                    vendorPreference = this
                    setOnPreferenceClickListener {
                        showEnginePicker(ctx)
                        true
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_MODELS
                    isIconSpaceReserved = false
                    modelsPreference = this
                    setOnPreferenceClickListener {
                        // 无论装没装模型都先给「本地语音包 + 可下载模型」选择列表，
                        // 不再在空目录时直接替用户下载某一个规格。
                        showModelManager(ctx)
                        true
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_IMPORT_ZIP
                    title = "从本地导入模型（ZIP）"
                    summary = "选择已下载的模型包，自动安装并设为当前"
                    isIconSpaceReserved = false
                    isSelectable = true
                    setOnPreferenceClickListener {
                        // 部分文件管理器给 zip 的 MIME 是 octet-stream，用 */* 保证能选到。
                        openZipLauncher.launch(arrayOf("*/*"))
                        true
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_DELETE_MODELS
                    title = "删除已安装模型"
                    isIconSpaceReserved = false
                    isSelectable = true
                    deletePreference = this
                    setOnPreferenceClickListener {
                        showDeleteModels(ctx)
                        true
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_SOURCE
                    title = getString(R.string.local_asr_source)
                    isIconSpaceReserved = false
                    isSelectable = true
                    sourcePreference = this
                    setOnPreferenceClickListener {
                        showSourceDialog(ctx)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_USER_DIR
                    title = "模型存放位置：用户目录"
                    summary = "默认跟随使用者资料夹，native 可直接读取；关闭则固定应用私有目录"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.useUserDataDir(ctx)
                    userDirPreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        val on = newValue as Boolean
                        LocalVoiceSettings.setUseUserDataDir(ctx, on)
                        // 开启但还没「所有文件访问权限」时，引导去系统设置授权（Android 11+ 必需）。
                        if (on && !VoiceModels.hasAllFilesAccess()) {
                            runCatching {
                                allFilesLauncher.launch(
                                    Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
                                        .setData(Uri.fromParts("package", ctx.packageName, null)),
                                )
                            }
                        }
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(category(ctx, KEY_CATEGORY_RECOG, "识别选项"))

            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_THREADS
                    title = getString(R.string.local_asr_threads)
                    entries = THREAD_VALUES
                    entryValues = THREAD_VALUES
                    isIconSpaceReserved = false
                    threadsPreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setThreads(
                            ctx,
                            LocalVoiceSettings.vendor(ctx),
                            (newValue as String).toInt(),
                        )
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_LANGUAGE
                    title = "识别语言"
                    entries = LANGUAGE_LABELS
                    entryValues = LANGUAGE_VALUES
                    isIconSpaceReserved = false
                    languagePreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setLanguage(
                            ctx,
                            LocalVoiceSettings.vendor(ctx),
                            newValue as String,
                        )
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_ITN
                    title = getString(R.string.local_asr_itn)
                    summary = getString(R.string.local_asr_itn_summary)
                    isIconSpaceReserved = false
                    itnPreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setItn(ctx, LocalVoiceSettings.vendor(ctx), newValue as Boolean)
                        true
                    }
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_OUTPUT_CONVERSION
                    title = "简繁转换"
                    entries = CONVERSION_LABELS
                    entryValues = CONVERSION_VALUES
                    isIconSpaceReserved = false
                    conversionPreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setOutputConversion(ctx, newValue as String)
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_END_PUNCTUATION
                    title = "句末自动补标点"
                    summary = "流式模型无标点时按语义补 ？／。／，· 已有标点不重复"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isEndPunctuationEnabled(ctx)
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setEndPunctuationEnabled(ctx, newValue as Boolean)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_NEURAL_PUNCTUATION
                    title = "神经自动标点"
                    summary = "CT-Transformer 模型补全句中/句末标点 · 需先下载标点模型"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isNeuralPunctuationEnabled(ctx)
                    neuralPunctuationPreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        val enable = newValue as Boolean
                        // 未就绪时拒绝开启：开了也没效果，反而让用户困惑。先提示去下载。
                        if (enable && !PunctuationModels.isReady(ctx)) {
                            toast(ctx, "请先下载标点模型（神经自动标点）")
                            refresh(ctx)
                            false
                        } else {
                            LocalVoiceSettings.setNeuralPunctuationEnabled(ctx, enable)
                            if (enable) NeuralPunctuator.ensureLoaded(ctx)
                            refresh(ctx)
                            true
                        }
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_PUNCT_MODEL
                    title = "标点模型（神经自动标点）"
                    summary = "未安装（72 MB）· 点击下载"
                    isIconSpaceReserved = false
                    punctModelPreference = this
                    setOnPreferenceClickListener {
                        showPunctModelMenu(ctx)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_STREAM_BACKUP
                    title = "流式 + 后备复核"
                    summary = "流式实时出字 · 松手再用离线模型整段复核补标点"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isStreamBackupEnabled(ctx)
                    streamBackupPreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setStreamBackupEnabled(ctx, newValue as Boolean)
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_STREAM_BACKUP_FAMILY
                    title = "后备引擎"
                    entries = BACKUP_LABELS
                    entryValues = BACKUP_VALUES
                    isIconSpaceReserved = false
                    streamBackupFamilyPreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setStreamBackupFamily(ctx, newValue as String)
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_POWER_SAVE
                    title = "省电模式"
                    summary = "流式单核推理 · 静音 10 秒自动结束录音 · 不缓存整段 PCM"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isPowerSave(ctx)
                    powerSavePreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setPowerSave(ctx, newValue as Boolean)
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(category(ctx, KEY_CATEGORY_TRANSLATE, "离线翻译"))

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
                Preference(ctx).apply {
                    key = KEY_TRANSLATE_PACKS
                    title = "离线翻译语言包"
                    isIconSpaceReserved = false
                    translatePacksPreference = this
                    setOnPreferenceClickListener {
                        showTranslationPacks(ctx)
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
                    textTranslatePreference = this
                    isChecked = LocalVoiceSettings.isTextTranslateEnabled(ctx)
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

            addPreference(category(ctx, KEY_CATEGORY_TTS, "离线朗读"))

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_TTS
                    title = "朗读（离线）"
                    summary = "用本地中文女声朗读文字，全程离线 · 首次需下载朗读模型（约 14 MB）"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isTtsEnabled(ctx)
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setTtsEnabled(ctx, newValue as Boolean)
                        refresh(ctx)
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
                Preference(ctx).apply {
                    key = KEY_TTS_MODEL
                    title = "朗读模型"
                    isIconSpaceReserved = false
                    ttsModelPreference = this
                    setOnPreferenceClickListener {
                        showTtsModelMenu(ctx)
                        true
                    }
                },
            )

            addPreference(category(ctx, KEY_CATEGORY_HOTWORDS, "热词与纠错"))

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_HOTWORDS
                    title = "热词与上下文提示"
                    summary = "把统一词库文件（voice/hotwords.txt）、Rime 用户词库与光标前文字交给本地识别引擎，全程离线。Qwen3-ASR / FunASR Nano 完整支持；Parakeet 走离线 Transducer 通道；流式 X-ASR / Paraformer 用 greedy_search，原生不支持热词；SenseVoice / CTC 架构同样不支持"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isHotwordsEnabled(ctx)
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setHotwordsEnabled(ctx, newValue as Boolean)
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_HOTWORDS_CUSTOM
                    title = "编辑热词 / 上下文词库"
                    summary = hotwordsSummary(ctx)
                    isIconSpaceReserved = false
                    hotwordsCustomPreference = this
                    setOnPreferenceClickListener {
                        showHotwordsBookDialog(ctx)
                        true
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_HOTWORDS_BOOK_RELOAD
                    title = "重新载入词库文件"
                    summary = "在文件管理器里改完 hotwords.txt 后点这里，立即读进内存"
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        VoiceHotwordBook.reload(ctx, force = true)
                        hotwordsCustomPreference?.summary = hotwordsSummary(ctx)
                        toast(ctx, "已载入 ${VoiceHotwordBook.wordCount()} 条词条")
                        true
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_HOTWORDS_BOOK_IMPORT
                    title = "从 Rime 用户词库导入"
                    summary = "把当前用户词典快照里还没有的词追加写入 hotwords.txt，一次性固化"
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        lifecycleScope.launch {
                            val added = withContext(Dispatchers.IO) { VoiceHotwordBook.importFromRime(ctx) }
                            hotwordsCustomPreference?.summary = hotwordsSummary(ctx)
                            toast(ctx, if (added > 0) "已导入 $added 条词条" else "没有新词可导入")
                        }
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_CORRECTIONS_ENABLED
                    title = "启用文本层纠错"
                    summary = "识别原文上屏前按「错词=正词」表替换一次。不依赖 ASR 架构，默认 SenseVoice / Paraformer / CTC 也能生效；只改本次识别结果，不动已上屏的文字"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isVoiceCorrectionsEnabled(ctx)
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setVoiceCorrectionsEnabled(ctx, newValue as Boolean)
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_CORRECTIONS_EDIT
                    title = "编辑纠错词库"
                    summary = correctionsSummary(ctx)
                    isIconSpaceReserved = false
                    correctionsPreference = this
                    setOnPreferenceClickListener {
                        showCorrectionsDialog(ctx)
                        true
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_CORRECTIONS_RELOAD
                    title = "重新载入纠错词库"
                    summary = "在文件管理器里改完 corrections.txt 后点这里，立即读进内存"
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        VoiceCorrections.reload(ctx, force = true)
                        correctionsPreference?.summary = correctionsSummary(ctx)
                        toast(ctx, "已载入 ${VoiceCorrections.ruleCount()} 条规则")
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_HOTWORDS_CONTEXT
                    title = "使用输入框上下文"
                    summary = "开始识别时读取光标前 120 字作为上下文提示，不上传、不保存"
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isHotwordsContextEnabled(ctx)
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setHotwordsContextEnabled(ctx, newValue as Boolean)
                        true
                    }
                },
            )

            addPreference(category(ctx, KEY_CATEGORY_RUNTIME, "运行与录音"))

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
                            // 「自定义」只是入口，不能作为真实值写进 ListPreference；
                            // 返回 false 保持原选中项，输入确认后由 refresh() 重新定位到这一项。
                            // 延到下一消息循环，等选项弹窗先关掉再开输入框，避免两层对话框叠在一起。
                            main.post { if (isAdded) showCustomKeepAliveDialog(ctx) }
                            false
                        } else {
                            LocalVoiceSettings.setKeepAliveMinutes(
                                ctx,
                                LocalVoiceSettings.vendor(ctx),
                                picked.toInt(),
                            )
                            refresh(ctx)
                            true
                        }
                    }
                },
            )

            addPreference(
                ListPreference(ctx).apply {
                    key = KEY_UNLOAD_DELAY
                    title = "关闭键盘后延迟卸载"
                    entries = UNLOAD_DELAY_LABELS
                    entryValues = UNLOAD_DELAY_VALUES
                    isIconSpaceReserved = false
                    unloadDelayPreference = this
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setUnloadDelayMinutes(ctx, (newValue as String).toInt())
                        refresh(ctx)
                        true
                    }
                },
            )

            addPreference(
                SwitchPreferenceCompat(ctx).apply {
                    key = KEY_SAVE_RECORDING
                    title = getString(R.string.local_asr_save_recording)
                    summary = getString(R.string.local_asr_save_recording_summary)
                    isIconSpaceReserved = false
                    isChecked = LocalVoiceSettings.isSaveRecording(ctx)
                    setOnPreferenceChangeListener { _, newValue ->
                        LocalVoiceSettings.setSaveRecording(ctx, newValue as Boolean)
                        true
                    }
                },
            )

            addPreference(
                Preference(ctx).apply {
                    key = KEY_USAGE
                    title = getString(R.string.local_asr_usage)
                    summary = "长按空格说话，松手自动上屏 · 点击看完整说明"
                    isIconSpaceReserved = false
                    setOnPreferenceClickListener {
                        AlertDialog.Builder(ctx)
                            .setTitle(R.string.local_asr_usage)
                            .setMessage(R.string.local_asr_usage_summary)
                            .setPositiveButton(android.R.string.ok, null)
                            .setNeutralButton("开源项目") { _, _ ->
                                // 直接打开「说点啥」仓库，方便查看原项目与许可。
                                runCatching {
                                    ctx.startActivity(
                                        Intent(
                                            Intent.ACTION_VIEW,
                                            Uri.parse(BIBI_REPO_URL),
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }
                            }
                            .show()
                        true
                    }
                },
            )
        }
        refresh(ctx)
    }

    /**
     * 默认 Preference 布局上下留白偏大，整页看起来每项隔得很开。绑定后统一收紧普通
     * 设置项的垂直内边距并去掉最小高度；分组标题没有 summary，保持原样不与上一组贴住。
     */
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val vertical = (2 * resources.displayMetrics.density).toInt()
        listView.addOnChildAttachStateChangeListener(
            object : RecyclerView.OnChildAttachStateChangeListener {
                override fun onChildViewAttachedToWindow(child: View) {
                    if (child.findViewById<View>(android.R.id.summary) == null) return
                    child.minimumHeight = 0
                    child.setPadding(child.paddingLeft, vertical, child.paddingRight, vertical)
                }

                override fun onChildViewDetachedFromWindow(child: View) = Unit
            },
        )
    }

    override fun onResume() {
        super.onResume()
        context?.let(::refresh)
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_MIC) context?.let(::refresh)
    }

    /** 离线翻译语言包：显示当前方向各语向就绪状态，可自动下载 / 手动下载 / ZIP 导入 / 删除。 */
    private fun showTranslationPacks(ctx: Context) {
        if (!OfflineTranslator.isAvailable()) {
            AlertDialog.Builder(ctx)
                .setTitle("离线翻译语言包")
                .setMessage("当前设备不支持离线翻译：需要 Android 9 及以上、64 位 arm64 设备。")
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val direction =
            if (LocalVoiceSettings.isTextTranslateEnabled(ctx)) {
                LocalVoiceSettings.textTranslateDirection(ctx)
            } else {
                LocalVoiceSettings.translateDirection(ctx)
            }
        val pairs = OfflineTranslator.pairsFor(direction)
        val label = OfflineTranslator.chain(direction, true).label
        lifecycleScope.launch(Dispatchers.IO) {
            val auto = pairs.associateWith { OfflineTranslator.installed(ctx, it) != null }
            val imported = pairs.associateWith { OfflineTranslator.importedReady(ctx, it) }
            withContext(Dispatchers.Main) {
                val body =
                    buildString {
                        append("当前方向：").append(label).appendLine()
                        pairs.forEach { pair ->
                            append(
                                when {
                                    auto[pair] == true -> "✓ "
                                    imported[pair] == true -> "✓ "
                                    else -> "○ "
                                },
                            )
                            append(pair.source).append(" → ").append(pair.target)
                            append(
                                when {
                                    auto[pair] == true -> "  已就绪"
                                    imported[pair] == true -> "  已导入（本地 ZIP）"
                                    else -> "  未就绪（约 50 MiB）"
                                },
                            )
                            appendLine()
                        }
                        appendLine()
                        append("模型来自 Mozilla Firefox Translations（MPL-2.0）。联网时可直接下载；无网络时可用「手动下载」取链接或「从本地导入 ZIP」。翻译未就绪时自动按原文上屏。")
                    }
                val items =
                    buildList {
                        add("下载 / 检查")
                        add("手动下载（复制链接）")
                        add("从本地导入 ZIP")
                        add("删除语言包")
                    }
                AlertDialog.Builder(ctx)
                    .setTitle("离线翻译语言包")
                    .setMessage(body)
                    .setItems(items.toTypedArray()) { _, which ->
                        when (which) {
                            0 -> downloadTranslationPacks(ctx, pairs)
                            1 -> showTranslationManualDownload(ctx, pairs)
                            2 -> startTranslationImport(ctx, pairs)
                            3 -> deleteTranslationPacks(ctx, pairs)
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        }
    }

    /** 「手动下载」：列出当前方向各语向的下载链接，点某项复制到剪贴板。 */
    private fun showTranslationManualDownload(ctx: Context, pairs: List<LanguagePair>) {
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
    private fun startTranslationImport(ctx: Context, pairs: List<LanguagePair>) {
        if (pairs.size == 1) {
            translationImportPair = pairs[0]
            translationZipLauncher.launch(arrayOf("*/*"))
            return
        }
        AlertDialog.Builder(ctx)
            .setTitle("导入到哪个语向？")
            .setMessage("一个 ZIP 对应一个语向，请选择要导入的方向。")
            .setItems(pairs.map { "${it.source} → ${it.target}" }.toTypedArray()) { _, which ->
                translationImportPair = pairs[which]
                translationZipLauncher.launch(arrayOf("*/*"))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 导入本地 ZIP 为指定语向的翻译模型。 */
    private fun startTranslationZipImport(ctx: Context, uri: Uri, pair: LanguagePair) {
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

    private fun downloadTranslationPacks(
        ctx: Context,
        pairs: List<LanguagePair>,
    ) {
        lifecycleScope.launch(Dispatchers.IO) {
            val dialog =
                withContext(Dispatchers.Main) {
                    AlertDialog.Builder(ctx)
                        .setTitle("正在准备离线语言包")
                        .setMessage("下载中，请保持网络连接…\n每套约 50 MiB，首次可能需要几分钟。")
                        .setCancelable(false)
                        .show()
                }
            var ready = 0
            for (pair in pairs) {
                if (OfflineTranslator.prepare(ctx, pair) != null) ready++
            }
            withContext(Dispatchers.Main) {
                runCatching { dialog.dismiss() }
                Toast.makeText(ctx, "语言包就绪 $ready / ${pairs.size} 套", Toast.LENGTH_SHORT).show()
                refresh(ctx)
            }
        }
    }

    private fun deleteTranslationPacks(
        ctx: Context,
        pairs: List<LanguagePair>,
    ) {
        lifecycleScope.launch(Dispatchers.IO) {
            for (pair in pairs) {
                OfflineTranslator.delete(ctx, pair)
                OfflineTranslator.deleteImported(ctx, pair)
            }
            withContext(Dispatchers.Main) {
                Toast.makeText(ctx, "已删除所选方向的语言包", Toast.LENGTH_SHORT).show()
                refresh(ctx)
            }
        }
    }

    // ---- 离线朗读模型 ----

    /** 朗读模型操作：下载安装 / 手动下载 / 导入 ZIP / 测试 / 删除。 */
    private fun showTtsModelMenu(ctx: Context) {
        val ready = TtsModelStore.isReady(ctx)
        val entries =
            buildList {
                if (!ready) add("下载并安装（约 14 MB）")
                add("手动下载（复制链接）")
                add("从本地导入 ZIP")
                if (ready) {
                    add("试听一句")
                    add("删除模型")
                }
            }
        AlertDialog.Builder(ctx)
            .setTitle("朗读模型（中文女声 · 离线）")
            .setItems(entries.toTypedArray()) { _, which ->
                when {
                    !ready && which == 0 -> startTtsInstall(ctx)
                    (!ready && which == 1) || (ready && which == 0) ->
                        showTtsManualDownload(ctx)
                    (!ready && which == 2) || (ready && which == 1) ->
                        ttsZipLauncher.launch(arrayOf("*/*"))
                    ready && which == 2 -> TtsController.speakForTest(ctx, "你好，这是离线朗读测试。")
                    ready && which == 3 -> confirmDeleteTts(ctx)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 手动下载：列出镜像与官方链接，点某项复制。 */
    private fun showTtsManualDownload(ctx: Context) {
        val urls = TtsModelStore.manualDownloadUrls()
        AlertDialog.Builder(ctx)
            .setTitle("手动下载 · 点一项复制链接")
            .setMessage("下载后是一个 ZIP，解压前不要改动；再用「从本地导入 ZIP」装进来。")
            .setItems(urls.map { it.first }.toTypedArray()) { _, which ->
                copyUrl(ctx, urls[which].second)
                toast(ctx, "链接已复制")
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 下载安装朗读模型（复用统一进度对话框）。 */
    private fun startTtsInstall(ctx: Context) =
        runInstall(ctx, "下载朗读模型") { _, onStage ->
            withContext(Dispatchers.IO) {
                TtsModelStore.install(
                    ctx.applicationContext,
                    { true },
                    { phase, percent, note -> onStage(phase, percent, note) },
                )
                refresh(ctx)
                TtsModelStore.modelFile(ctx.applicationContext)
            }
        }

    /** 从本地 ZIP 导入朗读模型。 */
    private fun startTtsImport(ctx: Context, uri: android.net.Uri) =
        runInstall(ctx, "导入朗读模型") { _, _ ->
            withContext(Dispatchers.IO) {
                OfflineTtsEngine.unload()
                if (!TtsModelStore.importFromZip(ctx.applicationContext, uri)) {
                    throw IOException("朗读模型导入失败：ZIP 内需含 onnx/tokens/lexicon/fst 文件")
                }
                refresh(ctx)
                TtsModelStore.modelFile(ctx.applicationContext)
            }
        }

    /** 删除朗读模型：先释放 native，再删文件。 */
    private fun confirmDeleteTts(ctx: Context) {
        AlertDialog.Builder(ctx)
            .setTitle("删除朗读模型")
            .setMessage("将从应用私有目录删除中文朗读模型（约 14 MB）。")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    OfflineTtsEngine.unload()
                    val ok = TtsModelStore.uninstall(ctx.applicationContext)
                    withContext(Dispatchers.Main) {
                        toast(ctx, if (ok) "朗读模型已删除" else "删除失败")
                        refresh(ctx)
                    }
                }
            }
            .show()
    }

    /** 统一分组样式：不占图标位，标题不与组内第一项重名。 */
    private fun category(ctx: Context, key: String, title: String) = PreferenceCategory(ctx).apply {
        this.key = key
        this.title = title
        isIconSpaceReserved = false
    }

    /** voice 目录里真实存在的模型（下载安装 / ZIP 导入 / 手动放置）。 */
    private fun localPackages(ctx: Context): List<LocalVoicePackage> =
        runCatching { ModelInstaller.localPackages(ctx) }.getOrDefault(emptyList())

    /** 用绝对路径做选项值：不同目录下同名文件夹不会互相覆盖，选中哪套就固定用哪套。 */
    private fun localValue(pkg: LocalVoicePackage): String =
        "local|${pkg.familyId}|${pkg.dir.absolutePath}"

    /**
     * 「语音识别引擎」列出 voice 目录里**每一套**真实存在的模型。
     * 以前只列「非规格目录」的手动包，再加上按 family/key 推断的规格项，
     * 多套引擎放在同一目录时会被合并成一项，导致只能选到一个引擎。
     */
    private fun engineRows(ctx: Context): List<EngineRow> {
        val rows = mutableListOf<EngineRow>()
        val packages = localPackages(ctx)
        if (packages.isNotEmpty()) {
            rows += EngineRow.Header("本地语音包（共 ${packages.size} 套）· 点击设为当前")
            packages.forEach { pkg ->
                val engineName = VoiceModels.family(pkg.familyId)?.label?.substringBefore("（")
                    ?: pkg.familyId
                rows += EngineRow.Option(
                    localValue(pkg),
                    "$engineName · ${pkg.dir.name}",
                    "${formatMiB(pkg.sizeBytes)} · ${displayPath(ctx, pkg.dir.absolutePath)}",
                )
            }
        }
        // 只补列没被扫描进本地包的规格模型（例如装在旧位置的目录），避免重复项。
        val listed = packages.map { it.dir.absolutePath }.toHashSet()
        val ready = ModelCatalog.VARIANTS
            .filter { ModelInstaller.isInstalled(ctx, it) }
            .filterNot { ModelInstaller.installedDir(ctx, it).absolutePath in listed }
            .sortedWith(compareBy({ it.familyLabel }, { it.downloadMiB }))
        if (ready.isNotEmpty()) {
            rows += EngineRow.Header("已安装模型 · 点击设为当前")
            ready.forEach { v ->
                rows += EngineRow.Option(
                    "${v.familyId}|${v.key}",
                    "${v.familyLabel} · ${v.label}",
                    "约 ${v.downloadMiB} MiB · " +
                        displayPath(ctx, ModelInstaller.installedDir(ctx, v).absolutePath),
                )
            }
        }
        if (rows.none { it is EngineRow.Option }) {
            rows += EngineRow.Header("暂无已安装模型 · 请先在「下载并安装模型」里安装")
        }
        return rows
    }

    /** 自动项切换引擎；具体模型项要么设为当前，要么触发下载；local| 指向手动放置的目录。 */
    private fun onEngineSelected(ctx: Context, value: String) {
        if (value.startsWith("local|")) {
            val parts = value.split('|', limit = 3)
            val familyId = parts.getOrElse(1) { "" }
            val path = parts.getOrElse(2) { "" }
            if (familyId.isNotBlank()) {
                LocalVoiceSettings.setVendor(ctx, familyId)
                // 旧版把目录名存在 selectedVariant 里，这里统一改成记住绝对目录，
                // 用户目录下的任意引擎文件夹都能被准确选中并切换。
                LocalVoiceSettings.setSelectedVariant(ctx, familyId, "")
                LocalVoiceSettings.setSelectedModelDir(ctx, path)
            }
            refresh(ctx)
            return
        }
        val familyId = value.substringBefore('|')
        val variantKey = value.substringAfter('|')
        if (variantKey.isEmpty()) {
            LocalVoiceSettings.setVendor(ctx, familyId)
            LocalVoiceSettings.setSelectedVariant(ctx, familyId, "")
            LocalVoiceSettings.setSelectedModelDir(ctx, "")
            refresh(ctx)
            return
        }
        val variant = ModelCatalog.byId("$familyId/$variantKey")
        if (variant == null) {
            refresh(ctx)
            return
        }
        if (ModelInstaller.isInstalled(ctx, variant)) {
            LocalVoiceSettings.setVendor(ctx, familyId)
            LocalVoiceSettings.setSelectedVariant(ctx, familyId, variantKey)
            refresh(ctx)
        } else {
            confirmDownload(ctx, variant) { refresh(ctx) }
        }
    }

    /** 自定义单选弹窗：只列已安装模型，分组标题不可点，选项两行文字 + 单选标记。 */
    private fun showEnginePicker(ctx: Context) {
        val rows = engineRows(ctx)
        val family = LocalVoiceSettings.vendor(ctx)
        val key = LocalVoiceSettings.selectedVariant(ctx, family)
        val pinned = LocalVoiceSettings.selectedModelDir(ctx)
        val packages = localPackages(ctx)
        val current = when {
            pinned.isNotBlank() -> "local|$family|$pinned"
            key.isNotEmpty() && ModelCatalog.byId("$family/$key") == null ->
                packages.firstOrNull { it.key == key }
                    ?.let { "local|$family|${it.dir.absolutePath}" } ?: "$family|$key"
            key.isEmpty() ->
                packages.firstOrNull { it.key.isEmpty() }
                    ?.let { "local|$family|${it.dir.absolutePath}" } ?: "$family|"
            else -> "$family|$key"
        }
        AlertDialog.Builder(ctx)
            .setTitle(getString(R.string.local_asr_vendor))
            .setAdapter(engineAdapter(ctx, rows, current, showRadio = true)) { dialog, which ->
                val row = rows.getOrNull(which) as? EngineRow.Option ?: return@setAdapter
                dialog.dismiss()
                onEngineSelected(ctx, row.value)
            }
            .setPositiveButton("下载模型") { _, _ -> showModelManager(ctx) }
            .setNeutralButton("删除模型") { _, _ -> showDeleteModels(ctx) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 「模型下载与管理」：始终给完整选择列表，先列本地语音包再列可下载规格。
     * 空目录时也列出全部规格，不再默默替用户下载体积最小的那一个。
     */
    private fun showModelManager(ctx: Context) {
        val packages = localPackages(ctx)
        val variants = ModelCatalog.VARIANTS.sortedWith(
            compareByDescending<ModelVariant> { ModelInstaller.isInstalled(ctx, it) }
                .thenBy { it.familyLabel }
                .thenBy { it.downloadMiB },
        )
        val rows = mutableListOf<EngineRow>()
        if (packages.isNotEmpty()) {
            rows += EngineRow.Header("本地语音包（已安装 ${packages.size} 套）· 点击管理")
            packages.forEach { pkg ->
                rows += EngineRow.Option(
                    localValue(pkg),
                    pkg.label,
                    "${formatMiB(pkg.sizeBytes)} · ${displayPath(ctx, pkg.dir.absolutePath)}",
                )
            }
        }
        rows += EngineRow.Header("可下载模型（${variants.size} 种）· 点击下载")
        var lastFamily = ""
        variants.forEach { v ->
            if (v.familyLabel != lastFamily) {
                rows += EngineRow.Header(v.familyLabel)
                lastFamily = v.familyLabel
            }
            val state = if (ModelInstaller.isInstalled(ctx, v)) {
                "已安装 · 点击设为当前"
            } else {
                "${v.downloadMiB} MiB · 点击下载"
            }
            rows += EngineRow.Option("catalog|${v.id}", v.label, state)
        }
        AlertDialog.Builder(ctx)
            .setTitle("下载并安装模型")
            .setAdapter(engineAdapter(ctx, rows, current = "", showRadio = false)) { dialog, which ->
                val row = rows.getOrNull(which) as? EngineRow.Option ?: return@setAdapter
                dialog.dismiss()
                when {
                    row.value.startsWith("local|") -> {
                        val pkg = packages.firstOrNull { localValue(it) == row.value }
                        if (pkg != null) showLocalPackageActions(ctx, pkg)
                    }
                    row.value.startsWith("catalog|") -> {
                        val variant = ModelCatalog.byId(row.value.removePrefix("catalog|"))
                        if (variant != null) {
                            if (ModelInstaller.isInstalled(ctx, variant)) {
                                LocalVoiceSettings.setVendor(ctx, variant.familyId)
                                LocalVoiceSettings.setSelectedVariant(ctx, variant.familyId, variant.key)
                                refresh(ctx)
                            } else {
                                confirmDownload(ctx, variant) { refresh(ctx) }
                            }
                        }
                    }
                }
            }
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton("从本地导入 ZIP") { _, _ -> openZipLauncher.launch(arrayOf("*/*")) }
            .setNegativeButton("删除管理") { _, _ -> showDeleteModels(ctx) }
            .show()
    }

    /** 本地语音包的操作：设为当前 / 指定引擎类型 / 复制路径 / 删除。 */
    private fun showLocalPackageActions(ctx: Context, pkg: LocalVoicePackage) {
        val actions = arrayOf("设为当前引擎", "更换识别引擎类型", "复制目录路径", "删除此模型")
        val engine = VoiceModels.family(pkg.familyId)?.label?.substringBefore("（") ?: pkg.familyId
        AlertDialog.Builder(ctx)
            .setTitle(pkg.label)
            .setMessage(
                "目录：${displayPath(ctx, pkg.dir.absolutePath)}\n" +
                    "占用：${formatMiB(pkg.sizeBytes)}\n" +
                    "识别引擎：$engine",
            ).setItems(actions) { _, which ->
                when (which) {
                    0 -> onEngineSelected(ctx, localValue(pkg))
                    1 -> showFamilyPickerForPackage(ctx, pkg)
                    2 -> copyPath(ctx, pkg.dir.absolutePath)
                    else -> confirmDelete(
                        ctx,
                        listOf(
                            InstalledModel(
                                dir = pkg.dir,
                                label = pkg.label,
                                sizeBytes = pkg.sizeBytes,
                                flatRoot = pkg.flatRoot,
                            ),
                        ),
                    )
                }
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 目录名没有官方包名特征时，文件组又可能多个家族共用（SenseVoice / FireRedASR /
     * TeleSpeech 都是 tokens.txt + model.onnx），自动推断未必准确。这里让用户直接指定，
     * 保证 voice 里的每一套模型都能作为独立引擎被选中。
     */
    private fun showFamilyPickerForPackage(ctx: Context, pkg: LocalVoicePackage) {
        val families = VoiceModels.FAMILIES
        AlertDialog.Builder(ctx)
            .setTitle("选择这套模型的识别引擎")
            .setItems(families.map { it.label }.toTypedArray()) { _, which ->
                val f = families[which]
                LocalVoiceSettings.setVendor(ctx, f.id)
                LocalVoiceSettings.setSelectedVariant(ctx, f.id, "")
                LocalVoiceSettings.setSelectedModelDir(ctx, pkg.dir.absolutePath)
                toast(ctx, "已设为 ${f.label.substringBefore("（")}")
                refresh(ctx)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 「模型列表」弹窗：同样两行文字，按已安装 → 引擎家族 → 体积排序。 */
    private fun showModelList(ctx: Context) {
        val variants = ModelCatalog.VARIANTS.sortedWith(
            compareByDescending<ModelVariant> { ModelInstaller.isInstalled(ctx, it) }
                .thenBy { it.familyLabel }
                .thenBy { it.downloadMiB },
        )
        val installed = getString(R.string.local_asr_model_installed)
        val notInstalled = getString(R.string.local_asr_model_not_installed)
        val rows = variants.map { v ->
            val state = if (ModelInstaller.isInstalled(ctx, v)) installed else notInstalled
            EngineRow.Option(v.id, "${v.familyLabel} · ${v.label}", "${v.downloadMiB} MiB · $state")
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.local_asr_models)
            .setAdapter(engineAdapter(ctx, rows, current = "", showRadio = false)) { dialog, which ->
                val variant = variants[which]
                dialog.dismiss()
                if (ModelInstaller.isInstalled(ctx, variant)) {
                    showInstalledActions(ctx, variant)
                } else {
                    confirmDownload(ctx, variant) { refresh(ctx) }
                }
            }
            .setNeutralButton("删除模型") { _, _ -> showDeleteModels(ctx) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun engineAdapter(
        ctx: Context,
        rows: List<EngineRow>,
        current: String,
        showRadio: Boolean,
        wrapSubtitle: Boolean = false,
    ): BaseAdapter = object : BaseAdapter() {
        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): EngineRow = rows[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int = 2
        override fun getItemViewType(position: Int): Int =
            if (rows[position] is EngineRow.Header) 0 else 1
        override fun isEnabled(position: Int): Boolean = rows[position] is EngineRow.Option
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            when (val row = rows[position]) {
                is EngineRow.Header -> headerView(ctx, row.title)
                is EngineRow.Option -> optionView(
                    ctx, row.title, row.subtitle, showRadio && row.value == current, showRadio,
                    wrapSubtitle,
                )
            }
    }

    /** 咩版把当前选中项用主题强调色标出，而不是只靠单选圈。 */
    private fun accentColor(ctx: Context): Int {
        val value = TypedValue()
        return if (ctx.theme.resolveAttribute(android.R.attr.colorAccent, value, true)) {
            value.data
        } else {
            0xFF7C4DFF.toInt()
        }
    }

    private fun headerView(ctx: Context, title: String): View {
        val d = ctx.resources.displayMetrics.density
        return TextView(ctx).apply {
            text = title
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            alpha = 0.7f
            setPadding((24 * d).toInt(), (12 * d).toInt(), (24 * d).toInt(), (6 * d).toInt())
        }
    }

    private fun optionView(
        ctx: Context,
        title: String,
        subtitle: String,
        checked: Boolean,
        showRadio: Boolean,
        wrapSubtitle: Boolean = false,
    ): View {
        val d = ctx.resources.displayMetrics.density
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (56 * d).toInt()
            setPadding((24 * d).toInt(), (10 * d).toInt(), (24 * d).toInt(), (10 * d).toInt())
        }
        if (showRadio) {
            row.addView(
                RadioButton(ctx).apply {
                    isChecked = checked
                    isClickable = false
                    isFocusable = false
                    setPadding(0, 0, (8 * d).toInt(), 0)
                },
            )
        }
        val texts = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(
            TextView(ctx).apply {
                text = title
                textSize = 16f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setTypeface(typeface, if (checked) Typeface.BOLD else Typeface.NORMAL)
                if (checked) setTextColor(accentColor(ctx))
            },
        )
        texts.addView(
            TextView(ctx).apply {
                text = subtitle
                textSize = 13f
                alpha = 0.65f
                if (wrapSubtitle) {
                    // 下载地址必须整条显示出来，不能被单行省略号截断。
                    maxLines = 10
                } else {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
            },
        )
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun showInstalledActions(ctx: Context, variant: ModelVariant) {
        val path = ModelInstaller.installedDir(ctx, variant).absolutePath
        val actions = arrayOf(
            getString(R.string.local_asr_model_set_current),
            getString(R.string.local_asr_copy_path),
            getString(R.string.local_asr_model_delete),
        )
        AlertDialog.Builder(ctx)
            .setTitle(getString(R.string.local_asr_model_actions, variant.displayName))
            .setMessage(getString(R.string.local_asr_model_dir, displayPath(ctx, path)))
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> {
                        LocalVoiceSettings.setVendor(ctx, variant.familyId)
                        LocalVoiceSettings.setSelectedVariant(ctx, variant.familyId, variant.key)
                        refresh(ctx)
                    }
                    1 -> copyPath(ctx, path)
                    else -> confirmDeleteVariant(ctx, variant)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 单个规格模型的删除确认，避免误点就删掉几百 MB。 */
    private fun confirmDeleteVariant(ctx: Context, variant: ModelVariant) {
        AlertDialog.Builder(ctx)
            .setTitle(getString(R.string.local_asr_model_delete))
            .setMessage(
                "确定删除 ${variant.displayName} 的模型文件吗？\n" +
                    "目录：${displayPath(ctx, ModelInstaller.installedDir(ctx, variant).absolutePath)}\n" +
                    "删除后需重新下载才能使用，此操作不可恢复。",
            ).setPositiveButton("删除") { _, _ ->
                // uninstall 会等待 native 识别器释放并递归删除几百 MB 文件，
                // 绝不能放在主线程，否则 ANR / native 崩溃直接把 APP 关掉。
                runDeletion(ctx, "已删除 ${variant.displayName}") {
                    ModelInstaller.uninstall(ctx.applicationContext, variant)
                }
            }.setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 统一管理入口：列出 voice 目录里所有真实存在的模型（含 ZIP 导入、手动放置、
     * 安装失败残留），支持多选删除；另外可单独清理未完成的下载缓存。
     */
    private fun showDeleteModels(ctx: Context) {
        val models = ModelInstaller.installedModels(ctx)
        val cacheBytes = ModelInstaller.downloadCacheSize(ctx)
        if (models.isEmpty() && cacheBytes <= 0L) {
            toast(ctx, "没有可删除的模型或下载缓存")
            return
        }
        val labels = models.map { "${it.label} · ${formatMiB(it.sizeBytes)}" }.toTypedArray()
        val checked = BooleanArray(models.size)
        AlertDialog.Builder(ctx)
            .setTitle("删除已安装模型")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("删除所选") { _, _ ->
                val selected = models.filterIndexed { index, _ -> checked[index] }
                if (selected.isEmpty()) {
                    toast(ctx, "未勾选任何模型")
                } else {
                    confirmDelete(ctx, selected)
                }
            }
            .setNeutralButton("清理缓存（${formatMiB(cacheBytes)}）") { _, _ ->
                val app = ctx.applicationContext
                runDeletion(
                    ctx,
                    if (cacheBytes > 0L) "已清理下载缓存 ${formatMiB(cacheBytes)}" else "下载缓存为空",
                ) { ModelInstaller.clearDownloadCache(app) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmDelete(ctx: Context, models: List<InstalledModel>) {
        val total = models.sumOf { it.sizeBytes }
        val message = buildString {
            appendLine("将永久删除以下模型（不可恢复）：")
            models.forEach { appendLine("· ${it.label} · ${formatMiB(it.sizeBytes)}") }
            appendLine()
            append("共 ${models.size} 套，约 ${formatMiB(total)}。删除后需重新下载或导入。")
        }
        AlertDialog.Builder(ctx)
            .setTitle("确认删除模型")
            .setMessage(message)
            .setPositiveButton("删除") { _, _ -> performDelete(ctx, models) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun performDelete(ctx: Context, models: List<InstalledModel>) {
        val app = ctx.applicationContext
        runDeletion(ctx, "已删除 ${models.size} 套模型，释放 ${formatMiB(models.sumOf { it.sizeBytes })}") {
            ModelInstaller.deleteModels(app, models)
        }
    }

    /**
     * 所有删除 / 清理统一走这里：进度对话框 + IO 线程 + 捕获全部异常。
     * 之前删除动作直接在主线程 free native 识别器并递归删几百 MB，异常或 ANR
     * 都会让进程直接退出；现在即使失败也只给一条中文提示。
     */
    private fun runDeletion(
        ctx: Context,
        successMessage: String,
        block: suspend () -> Unit,
    ) {
        val dialog = AlertDialog.Builder(ctx)
            .setTitle("正在删除模型")
            .setMessage("正在释放识别器并删除模型文件，请稍候…")
            .setCancelable(false)
            .show()
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { block() }
                toast(ctx, successMessage)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                toast(ctx, "删除失败：${t.message ?: t.javaClass.simpleName}")
            } finally {
                runCatching { dialog.dismiss() }
                if (isAdded) context?.let(::refresh)
            }
        }
    }

    private fun formatMiB(bytes: Long): String = "%.1f MiB".format(bytes / 1048576.0)

    /**
     * 切换下载源：每个源都把完整地址显示出来（以体积最小的模型为例）。
     * 只用 setAdapter + Header 行，不再 setMessage：之前两者同用会把地址列表挤出可视区。
     */
    private fun showSourceDialog(ctx: Context) {
        val original = LocalVoiceSettings.downloadSource(ctx)
        val sample = ModelCatalog.VARIANTS.minByOrNull { it.downloadMiB } ?: return
        val rows = mutableListOf<EngineRow>()
        rows += EngineRow.Header(
            "点选即切换下载源。下面以 ${sample.zipName} 为例，列出每个源的完整地址；\n" +
                "「模型地址」里可查看并复制所选模型的全部下载地址。",
        )
        ModelCatalog.sourceExamples(sample).forEachIndexed { index, (name, url) ->
            rows += EngineRow.Option(index.toString(), name, url)
        }
        AlertDialog.Builder(ctx)
            .setTitle(getString(R.string.local_asr_source))
            .setAdapter(
                engineAdapter(ctx, rows, original.toString(), showRadio = true, wrapSubtitle = true),
            ) { dialog, which ->
                val row = rows.getOrNull(which) as? EngineRow.Option ?: return@setAdapter
                LocalVoiceSettings.setDownloadSource(ctx, row.value.toInt())
                dialog.dismiss()
                refresh(ctx)
            }
            .setPositiveButton(android.R.string.ok) { _, _ -> refresh(ctx) }
            .setNeutralButton("模型地址") { _, _ -> showManualDownload(ctx) }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                LocalVoiceSettings.setDownloadSource(ctx, original)
                refresh(ctx)
            }
            .show()
    }

    /** 手动下载：先选模型，再列出全部下载源；点击某个源直接复制该源地址。 */
    private fun showManualDownload(ctx: Context) {
        val variants = ModelCatalog.VARIANTS
        AlertDialog.Builder(ctx)
            .setTitle("手动下载模型")
            .setItems(variants.map { "${it.displayName} · ${it.downloadMiB} MiB" }.toTypedArray()) { _, which ->
                showDownloadUrls(ctx, variants[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 显示全部下载源的完整地址，点哪个源就复制哪个源的地址。
     * 说明文字作为列表第一行 Header，整条 URL 允许多行显示，不再被单行省略号截断。
     */
    private fun showDownloadUrls(ctx: Context, variant: ModelVariant) {
        val source = LocalVoiceSettings.downloadSource(ctx)
        val sources = ModelCatalog.sourceUrls(variant)
        val rows = mutableListOf<EngineRow>()
        rows += EngineRow.Header(
            buildString {
                appendLine(variant.displayName)
                appendLine("文件名：${variant.zipName}")
                appendLine("大小：约 ${variant.downloadMiB} MiB")
                appendLine("当前下载源：${ModelCatalog.SOURCES[source]}")
                appendLine()
                appendLine("下面是全部 ${sources.size} 个下载源的完整地址（自动模式会依次尝试）。")
                appendLine("点某个源即复制该源地址；下载好 ZIP 后，用「从本地导入模型（ZIP）」安装。")
            }.trimEnd(),
        )
        sources.forEach { (label, url) -> rows += EngineRow.Option(url, label, url) }
        AlertDialog.Builder(ctx)
            .setTitle("模型下载地址 · 全部 ${sources.size} 个源")
            .setAdapter(
                engineAdapter(ctx, rows, current = "", showRadio = false, wrapSubtitle = true),
            ) { dialog, which ->
                val row = rows.getOrNull(which) as? EngineRow.Option ?: return@setAdapter
                dialog.dismiss()
                copyUrl(ctx, row.value)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmDownload(ctx: Context, variant: ModelVariant, onFinished: () -> Unit) {
        AlertDialog.Builder(ctx)
            .setTitle(variant.displayName)
            .setMessage(
                getString(
                    R.string.local_asr_download_confirm,
                    variant.displayName,
                    variant.downloadMiB,
                ),
            )
            .setPositiveButton(android.R.string.ok) { _, _ -> startInstall(ctx, variant, onFinished) }
            .setNegativeButton(android.R.string.cancel) { _, _ -> onFinished() }
            .show()
    }

    private fun startInstall(ctx: Context, variant: ModelVariant, onFinished: () -> Unit) =
        runInstall(ctx, ModelInstaller.PHASE_DOWNLOAD, onFinished) { active, onStage ->
            ModelInstaller.install(
                context = ctx.applicationContext,
                variant = variant,
                sourceIndex = LocalVoiceSettings.downloadSource(ctx),
                isActive = active,
                onStage = onStage,
            )
        }

    private fun startImport(ctx: Context, uri: Uri, displayName: String) =
        runInstall(ctx, ModelInstaller.PHASE_IMPORT) { active, onStage ->
            ModelInstaller.installFromUri(
                context = ctx.applicationContext,
                source = uri,
                displayName = displayName,
                isActive = active,
                onStage = onStage,
            )
        }

    /** 下载安装神经自动标点模型（CT-Transformer），复用统一进度对话框。 */
    private fun startPunctInstall(ctx: Context) =
        runInstall(ctx, PunctuationModels.PHASE_DOWNLOAD) { active, onStage ->
            PunctuationModels.install(
                context = ctx.applicationContext,
                isActive = active,
                onStage = onStage,
            )
        }

    /** 标点模型操作：下载并安装 / 手动下载（复制链接）/ 从本地导入 ZIP / 删除。 */
    private fun showPunctModelMenu(ctx: Context) {
        val ready = PunctuationModels.isReady(ctx)
        val entries =
            mutableListOf(
                if (ready) "重新下载安装" else "下载并安装（72 MB）",
                "手动下载（复制链接）",
                "从本地导入 ZIP",
            )
        if (ready) entries += "删除模型"
        AlertDialog.Builder(ctx)
            .setTitle("标点模型（神经自动标点）")
            .setItems(entries.toTypedArray()) { _, which ->
                when (which) {
                    0 -> startPunctInstall(ctx)
                    1 -> copyUrl(ctx, PunctuationModels.officialUrl())
                    2 -> punctZipLauncher.launch(arrayOf("*/*"))
                    else -> confirmDeletePunct(ctx)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun confirmDeletePunct(ctx: Context) {
        AlertDialog.Builder(ctx)
            .setTitle("删除标点模型")
            .setMessage("将从应用私有目录删除 CT-Transformer 标点模型（约 72 MB）。")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("删除") { _, _ ->
                lifecycleScope.launch(Dispatchers.IO) {
                    val ok = PunctuationModels.uninstall(ctx)
                    withContext(Dispatchers.Main) {
                        toast(ctx, if (ok) "标点模型已删除" else "删除失败")
                        refresh(ctx)
                    }
                }
            }
            .show()
    }

    /** 从本地 ZIP 导入标点模型，复用统一进度对话框。 */
    private fun startPunctImport(ctx: Context, uri: Uri) =
        runInstall(ctx, "导入标点模型") { _, _ ->
            withContext(Dispatchers.IO) {
                if (!PunctuationModels.importFromZip(ctx.applicationContext, uri)) {
                    throw IOException("标点模型导入失败：ZIP 内需含 model.int8.onnx")
                }
                refresh(ctx)
                PunctuationModels.modelFile(ctx.applicationContext)
            }
        }

    /** 下载安装与本地 ZIP 导入共用的进度对话框、结果提示与错误处理。 */
    private fun runInstall(
        ctx: Context,
        initialPhase: String,
        onFinished: () -> Unit = {},
        installBlock: suspend (
            active: () -> Boolean,
            onStage: suspend (String, Int, String) -> Unit,
        ) -> File,
    ) {
        val density = ctx.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val progress = ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            isIndeterminate = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val detail = TextView(ctx).apply {
            setPadding(0, pad / 2, 0, 0)
            text = getString(R.string.local_asr_progress, initialPhase, 0, "")
        }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
            addView(progress)
            addView(detail)
        }
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(R.string.local_asr_install_title)
            .setView(container)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> installJob?.cancel() }
            .show()
        progressDialog = dialog

        installJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val active: () -> Boolean = { isActive }
                val dir = installBlock(active) { phase, percent, note ->
                    withContext(Dispatchers.Main) {
                        // 安装过程中用户可能已返回（Fragment 已 detach），此时取字符串会抛
                        // "not attached to a context"。先确认仍附加再更新进度，否则直接跳过。
                        if (!isAdded) return@withContext
                        val pct = percent.coerceIn(0, 100)
                        progress.progress = pct
                        detail.text = getString(R.string.local_asr_progress, phase, pct, note)
                    }
                }
                withContext(Dispatchers.Main) {
                    val path = dir.absolutePath
                    AlertDialog.Builder(ctx)
                        .setTitle(R.string.local_asr_install_done)
                        .setMessage(
                            getString(R.string.local_asr_install_done_msg, dir.name, displayPath(ctx, path)),
                        )
                        .setPositiveButton(android.R.string.ok, null)
                        .setNeutralButton(R.string.local_asr_copy_path) { _, _ -> copyPath(ctx, path) }
                        .show()
                }
            } catch (_: CancellationException) {
                // 安装被取消（用户返回或点「取消」）时协程已脱离生命周期，此处必须用捕获的
                // ctx 取字符串，不能直接调 this.getString()，否则已 detach 的 Fragment 会抛
                // "not attached to a context" 直接崩进程。
                main.post { toast(ctx, ctx.getString(R.string.local_asr_install_cancelled)) }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    val root = VoiceModels.primaryRoot(ctx).absolutePath
                    AlertDialog.Builder(ctx)
                        .setTitle(R.string.local_asr_install_failed)
                        .setMessage(
                            getString(
                                R.string.local_asr_install_failed_msg,
                                t.message ?: t.javaClass.simpleName,
                                displayPath(ctx, root),
                            ),
                        )
                        .setPositiveButton(android.R.string.ok, null)
                        .setNeutralButton(R.string.local_asr_copy_path) { _, _ -> copyPath(ctx, root) }
                        .show()
                }
            } finally {
                main.post {
                    runCatching { dialog.dismiss() }
                    if (progressDialog === dialog) progressDialog = null
                    if (isAdded) {
                        refresh(ctx)
                        onFinished()
                    }
                }
            }
        }
    }

    private fun queryDisplayName(ctx: Context, uri: Uri): String = runCatching {
        ctx.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
        ?: "model.zip"

    private fun toast(ctx: Context, message: String) {
        runCatching { Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show() }
    }

    /**
     * 「模型驻留内存 → 自定义空闲时间」：填入任意分钟数，写入与预设档相同的
     * loc.<family>.keep_alive（>0 即空闲 N 分钟后卸载），离线与流式引擎都按这个值调度。
     */
    private fun showCustomKeepAliveDialog(ctx: Context) {
        val family = LocalVoiceSettings.vendor(ctx)
        val current = LocalVoiceSettings.keepAliveMinutes(ctx, family)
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
            .setMessage(
                "最后一次语音识别结束后，模型空闲指定分钟数再自动卸载；期间再次说话会重新计时。" +
                    "\n可填 1 – $max 分钟。",
            )
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val minutes = input.text.toString().trim().toIntOrNull()
                if (minutes == null || minutes !in 1..max) {
                    toast(ctx, "请输入 1 – $max 之间的分钟数")
                } else {
                    LocalVoiceSettings.setKeepAliveMinutes(ctx, family, minutes)
                    refresh(ctx)
                    toast(ctx, "已设为空闲 $minutes 分钟后卸载")
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 锁定语音「说完判定」自定义静音时长：弹数字输入框，填毫秒（范围同
     * [LocalVoiceSettings.setSpaceVoiceLockSilenceMs] 的 800–5000）。确认后写值并刷新，
     * 列表项自动定位回自定义输入值；取消不写值，列表维持原选中项。
     */
    private fun promptCustomLockSilence(ctx: Context) {
        val current = LocalVoiceSettings.spaceVoiceLockSilenceMs(ctx)
        val min = LocalVoiceSettings.MIN_LOCK_SILENCE_MS
        val max = LocalVoiceSettings.MAX_LOCK_SILENCE_MS
        val density = ctx.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val input =
            EditText(ctx).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(current.toString())
                setSelection(current.toString().length)
                hint = "$min – $max"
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
            .setTitle("自定义说完判定（静音时长）")
            .setMessage("锁定语音松手后，静音该时长（毫秒）即判定说完并自动识别。可填 $min – $max 毫秒。")
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val ms = input.text.toString().trim().toIntOrNull()
                if (ms == null || ms !in min..max) {
                    toast(ctx, "请输入 $min – $max 之间的毫秒数")
                } else {
                    LocalVoiceSettings.setSpaceVoiceLockSilenceMs(ctx, ms)
                    refresh(ctx)
                    toast(ctx, "已设为静音 $ms 毫秒后判定说完")
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** 摘要显示统一词库文件的词条数与短路径，方便确认读的是哪一份。 */
    private fun correctionsSummary(ctx: Context): String =
        "当前 ${VoiceCorrections.ruleCount()} 条规则 · voice/corrections.txt"

    /** 编辑「错词=正词」表；写回后立刻 force reload，绕开 mtime 精度问题。 */
    private fun showCorrectionsDialog(ctx: Context) {
        val pad = (16 * ctx.resources.displayMetrics.density).toInt()
        val input =
            EditText(ctx).apply {
                setText(VoiceCorrections.text(ctx))
                setSelection(text.length)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                hint = "尧舜禹=姚顺雨"
                maxLines = 14
                isSingleLine = false
                setHorizontallyScrolling(false)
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
            .setTitle("识别结果纠错词库")
            .setMessage(
                "每行一条：错词=正词（也支持 => 或 →），# 后面是注释。\n" +
                    "最长匹配优先，英文只在整词边界生效，替换结果不会被下一条规则再改一次。\n" +
                    "文件：" + displayPath(ctx, VoiceCorrections.file(ctx).absolutePath)
            )
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val ok = VoiceCorrections.saveText(ctx, input.text.toString())
                correctionsPreference?.summary = correctionsSummary(ctx)
                toast(ctx, if (ok) "纠错词库已保存" else "写入失败，请检查 voice 目录权限")
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun hotwordsSummary(ctx: Context): String {
        VoiceHotwordBook.ensureFresh(ctx)
        val count = VoiceHotwordBook.wordCount()
        val path = displayPath(ctx, VoiceHotwordBook.filePath(ctx))
        return if (count == 0) "尚无词条 · $path" else "已载入 $count 条词条 · $path"
    }

    /** 编辑统一词库文件 voice/hotwords.txt 全文：每行一个词，# 开头为注释。 */
    private fun showHotwordsBookDialog(ctx: Context) {
        val current = VoiceHotwordBook.text(ctx)
        val density = ctx.resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val input =
            EditText(ctx).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                setText(current)
                setSelection(current.length)
                hint = "张三\n同文输入法"
                maxLines = 12
                isSingleLine = false
                setHorizontallyScrolling(false)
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
            .setTitle("热词 / 上下文词库")
            .setMessage(
                "每行一个词，# 开头为注释；词条长度 2-12 字，识别时取前 60 条。\n" +
                    "文件：" + displayPath(ctx, VoiceHotwordBook.filePath(ctx)) +
                    "\n也可直接用文本编辑器改这个文件，改完点「重新载入词库文件」。"
            )
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val ok = VoiceHotwordBook.saveText(ctx, input.text.toString())
                hotwordsCustomPreference?.summary = hotwordsSummary(ctx)
                toast(ctx, if (ok) "词库已保存" else "写入失败，请检查 voice 目录权限")
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /**
     * 界面上只显示短路径，避免 Android/data/…/files/rime/voice/… 一整串把设置项撑成好几行；
     * 复制到剪贴板的仍是完整绝对路径。
     */
    private fun displayPath(ctx: Context, path: String): String {
        val root = VoiceModels.primaryRoot(ctx).absolutePath
        return when {
            path == root -> "…/rime/voice"
            path.startsWith("$root/") -> "voice/" + path.removePrefix("$root/")
            else -> {
                val parts = path.split('/').filter { it.isNotEmpty() }
                if (parts.size <= 3) path else "…/" + parts.takeLast(3).joinToString("/")
            }
        }
    }

    /** 应用私有外部目录在部分文件管理器里不可见，允许直接复制绝对路径到 adb / 文件管理器。 */
    private fun copyPath(ctx: Context, path: String) {
        runCatching {
            val manager = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText("voice model path", path))
            toast(ctx, getString(R.string.local_asr_path_copied, displayPath(ctx, path)))
        }.onFailure { toast(ctx, path) }
    }

    private fun copyUrl(ctx: Context, url: String) {
        runCatching {
            val manager = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            manager.setPrimaryClip(ClipData.newPlainText("model download url", url))
            toast(ctx, "已复制下载地址：$url")
        }.onFailure { toast(ctx, url) }
    }

    private fun refresh(ctx: Context) {
        // 后台协程（翻译包下载/删除等）也可能在 Fragment 已 detach 后回调到这里，
        // 此时 this.getString() 会抛 "not attached to a context"。未附加时直接跳过整页刷新。
        if (!isAdded) return
        val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        permissionPreference?.summary = if (granted) {
            getString(R.string.local_asr_permission_granted)
        } else {
            getString(R.string.local_asr_permission_denied)
        }

        val family = LocalVoiceSettings.vendor(ctx)
        vendorPreference?.summary = buildEngineSummary(ctx, family)
        hotwordsCustomPreference?.summary = hotwordsSummary(ctx)
        correctionsPreference?.summary = correctionsSummary(ctx)

        // 咩版式：每项直接显示「当前：值」，说明不再塞进摘要。
        val threads = LocalVoiceSettings.threads(ctx, family).toString()
        threadsPreference?.apply {
            value = if (threads in THREAD_VALUES) threads else "2"
            summary = "当前：$value 线程"
        }
        // 只有这两个家族的 sherpa-onnx 配置类带 language 字段；其余隐藏，避免给出无效选项。
        val supportsLanguage = family in LANGUAGE_FAMILIES
        languagePreference?.apply {
            isVisible = supportsLanguage
            if (supportsLanguage) {
                val current = LocalVoiceSettings.language(ctx, family)
                val v = if (current in LANGUAGE_VALUES) current else ""
                value = v
                summary = "当前：${LANGUAGE_LABELS[LANGUAGE_VALUES.indexOf(v)]}"
            }
        }
        // ITN 只在引擎真正读取该字段的家族里显示。
        itnPreference?.isVisible = family in ITN_FAMILIES
        itnPreference?.isChecked = LocalVoiceSettings.isItn(ctx, family)
        val conversion = LocalVoiceSettings.outputConversion(ctx)
        conversionPreference?.apply {
            value = conversion
            val label = CONVERSION_SHORT[CONVERSION_VALUES.indexOf(conversion).coerceAtLeast(0)]
            summary = "当前：$label"
        }
        // 后备复核只对流式家族有意义；没有后备模型时控制器会自动退回仅流式。
        val backupOn = LocalVoiceSettings.isStreamBackupEnabled(ctx)
        val streamingSelected = VoiceModels.isStreaming(family)
        streamBackupPreference?.apply {
            isVisible = streamingSelected
            isChecked = backupOn
            summary = if (backupOn) {
                "已开启：流式先出字，松手后整段复核补标点；失败保留流式结果"
            } else {
                "仅流式：松手即定稿，延迟最低"
            }
        }
        streamBackupFamilyPreference?.apply {
            isVisible = streamingSelected && backupOn
            val v = LocalVoiceSettings.streamBackupFamily(ctx)
            value = v
            summary = "当前：${BACKUP_LABELS[BACKUP_VALUES.indexOf(v).coerceAtLeast(0)]}"
        }
        val translateOn = LocalVoiceSettings.isTranslateEnabled(ctx)
        translatePreference?.isChecked = translateOn
        translateDirectionPreference?.apply {
            isVisible = translateOn
            val d = LocalVoiceSettings.translateDirection(ctx)
            value = d
            summary = "当前：${OfflineTranslator.DIRECTION_LABELS[OfflineTranslator.DIRECTION_VALUES.indexOf(d).coerceAtLeast(0)]}"
        }
        // 语言包项跟随「活动翻译方向」：文本翻译开关开启时按文本方向，否则按语音方向；
        // 任一翻译开关开即显示，避免用户开了文本翻译却看不到语言包项。
        val textTranslateOn = LocalVoiceSettings.isTextTranslateEnabled(ctx)
        val packsVisible = translateOn || textTranslateOn
        val activeDirection =
            if (textTranslateOn) LocalVoiceSettings.textTranslateDirection(ctx)
            else LocalVoiceSettings.translateDirection(ctx)
        translatePacksPreference?.apply {
            isVisible = packsVisible
            summary =
                if (!OfflineTranslator.isAvailable()) {
                    "当前设备不支持（需 Android 9+ / arm64）"
                } else {
                    val n = OfflineTranslator.pairsFor(activeDirection).size
                    "当前方向需要 $n 套语言包"
                }
        }
        // 选中文本翻译：独立于语音翻译开关，仅当 Foxlet 可用（Android 9+ / arm64）时显示。
        textTranslatePreference?.apply {
            isVisible = OfflineTranslator.isAvailable()
            isChecked = textTranslateOn
        }
        textTranslateDirectionPreference?.apply {
            isVisible = textTranslateOn && OfflineTranslator.isAvailable()
            val d = LocalVoiceSettings.textTranslateDirection(ctx)
            value = d
            summary = "当前：${OfflineTranslator.DIRECTION_LABELS[OfflineTranslator.DIRECTION_VALUES.indexOf(d).coerceAtLeast(0)]}"
        }
        // 朗读模型：摘要随就绪状态变化；不支持的设备给出明确提示。
        ttsModelPreference?.apply {
            summary =
                when {
                    !OfflineTtsEngine.isAvailable() -> "当前设备不支持（需 Android 9+ / arm64）"
                    TtsModelStore.isReady(ctx) -> "已就绪 · 中文女声（点此试听/管理）"
                    else -> "未下载（约 14 MB，点此下载/导入）"
                }
        }
        powerSavePreference?.isChecked = LocalVoiceSettings.isPowerSave(ctx)
        // 神经自动标点：摘要随模型就绪状态变化；未就绪时开关仍是可点的，
        // 但切换回调会拒绝开启并提示先下载，避免开了却没效果。
        val punctReady = PunctuationModels.isReady(ctx)
        neuralPunctuationPreference?.apply {
            isChecked = LocalVoiceSettings.isNeuralPunctuationEnabled(ctx)
            summary = if (punctReady) {
                "已就绪 · 定稿时补全句中/句末标点（覆盖句末自动补标点）"
            } else {
                "模型未安装 · 点击下方「标点模型」下载后可用"
            }
        }
        punctModelPreference?.summary = if (punctReady) {
            "已就绪（72 MB）· 点击重新安装"
        } else {
            "未安装（72 MB）· 点击下载"
        }
        // 锁定语音「说完判定」：自定义毫秒数不在预设档位里时，选中态落在「自定义…」入口，
        // 副标题显示实际毫秒；预设档位则直接定位到对应秒数。
        val lockSilenceMs = LocalVoiceSettings.spaceVoiceLockSilenceMs(ctx)
        val lockSilence = lockSilenceMs.toString()
        lockSilencePreference?.apply {
            val v = if (lockSilence in LOCK_SILENCE_VALUES) lockSilence else CUSTOM_LOCK_SILENCE
            value = v
            summary =
                if (v == CUSTOM_LOCK_SILENCE) {
                    "当前：自定义 · 静音 ${lockSilenceMs} 毫秒后判定说完"
                } else {
                    "当前：${LOCK_SILENCE_LABELS[LOCK_SILENCE_VALUES.indexOf(v)]}"
                }
        }
        val keepAliveMinutes = LocalVoiceSettings.keepAliveMinutes(ctx, family)
        val keepAlive = keepAliveMinutes.toString()
        keepAlivePreference?.apply {
            // 自定义分钟数不在预设档位里：选中态落在「自定义…」入口，副标题显示实际数值。
            val v = if (keepAlive in KEEP_ALIVE_VALUES) keepAlive else KEEP_ALIVE_CUSTOM
            value = v
            summary =
                if (v == KEEP_ALIVE_CUSTOM) {
                    "当前：自定义 · 空闲 $keepAliveMinutes 分钟后卸载"
                } else {
                    "当前：${KEEP_ALIVE_LABELS[KEEP_ALIVE_VALUES.indexOf(v)]}"
                }
        }
        unloadDelayPreference?.apply {
            isVisible = keepAlive == LocalVoiceSettings.MODE_FOLLOW_KEYBOARD.toString()
            val v = LocalVoiceSettings.unloadDelayMinutes(ctx).toString()
            value = v
            summary = "当前：键盘关闭 $v 分钟后卸载"
        }

        val source = LocalVoiceSettings.downloadSource(ctx)
        sourcePreference?.summary = "当前：${ModelCatalog.SOURCES[source]}"

        // 模型存放位置：综合「开关 + 所有文件权限 + 已选资料夹」展示当前真实落点。
        userDirPreference?.apply {
            isChecked = LocalVoiceSettings.useUserDataDir(ctx)
            summary = when {
                !LocalVoiceSettings.useUserDataDir(ctx) ->
                    "当前：应用私有目录（Android/data/…/files/rime/voice）"
                !VoiceModels.hasAllFilesAccess() ->
                    "需先在系统设置授予「所有文件访问权限」后，模型才会放进使用者资料夹"
                UserDataManager.externalRimeDirAsFile() == null ->
                    "需先在「数据位置」选择使用者资料夹"
                else ->
                    "当前：使用者资料夹（${displayPath(ctx, VoiceModels.primaryRoot(ctx).absolutePath)}）"
            }
        }

        val present = ModelInstaller.installedModels(ctx)
        modelsPreference?.apply {
            title = "下载并安装模型"
            summary = if (present.isEmpty()) {
                "本地暂无语音包 · 可下载 ${ModelCatalog.VARIANTS.size} 种"
            } else {
                "本地语音包 ${present.size} 套（占用 ${formatMiB(present.sumOf { it.sizeBytes })}）· " +
                    "可下载 ${ModelCatalog.VARIANTS.size} 种"
            }
        }
        deletePreference?.summary = if (present.isEmpty()) {
            "暂无已安装的模型"
        } else {
            "已安装 ${present.size} 套 · 占用 ${formatMiB(present.sumOf { it.sizeBytes })}"
        }
        // 切换引擎 / 线程数 / 删除模型都会卸载识别器；从设置页返回时键盘常常已经弹着，
        // 不会再触发 onStartInputView，这里主动补一次后台预热，避免首次按语音键冷加载。
        VoiceLifecycle.warmUp(ctx.applicationContext)
    }

    /** 只显示已检测到的模型名称；没有可用模型时显示「当前：空」。 */
    private fun buildEngineSummary(ctx: Context, family: String): String {
        val pinned = LocalVoiceSettings.selectedModelDir(ctx)
        if (pinned.isNotBlank()) {
            val pkg = localPackages(ctx).firstOrNull { it.dir.absolutePath == pinned }
            val engine = VoiceModels.family(family)?.label?.substringBefore("（") ?: family
            return "当前：$engine · ${pkg?.dir?.name ?: File(pinned).name}"
        }
        val key = LocalVoiceSettings.selectedVariant(ctx, family)
        val variant = ModelCatalog.VARIANTS.firstOrNull { it.familyId == family && it.key == key }
        val localSelected = localPackages(ctx).firstOrNull { it.familyId == family && it.key == key }
        val name = when {
            variant != null && ModelInstaller.isInstalled(ctx, variant) -> variant.displayName
            key.isNotBlank() && localSelected != null -> localSelected.label
            else -> ""
        }
        return if (name.isBlank()) "当前：空" else "当前：$name"
    }

    /** 咩版式说明分层：完整模型信息（目录、缺件、官方包名）只在点击后展示。 */
    private fun showModelDetail(ctx: Context) {
        val familyId = LocalVoiceSettings.vendor(ctx)
        val family = VoiceModels.family(familyId) ?: VoiceModels.FAMILIES.first()
        val status = runCatching { VoiceModels.status(ctx, familyId) }.getOrNull()
        val root = status?.root?.absolutePath ?: VoiceModels.primaryRoot(ctx).absolutePath
        val message = buildString {
            append(getString(R.string.local_asr_model_root, displayPath(ctx, root)))
            if (VoiceModels.canExportToUserDataFolder()) {
                append("\n识别直接使用使用者资料夹里的模型\n")
            } else {
                append("\n识别使用应用私有目录；可在「模型存放位置」切换到使用者资料夹\n")
            }
            val pinned = LocalVoiceSettings.selectedModelDir(ctx)
            val selected = LocalVoiceSettings.selectedVariant(ctx, familyId)
            if (pinned.isNotBlank()) {
                append("当前模型目录：${displayPath(ctx, pinned)}\n")
            } else if (selected.isNotBlank()) {
                append("当前模型：$familyId/$selected\n")
            }
            if (status?.ready == true) {
                append(getString(R.string.local_asr_model_ready))
                status.resolved?.dir?.let { append("\n检测到模型：${displayPath(ctx, it.absolutePath)}") }
            } else {
                append(getString(R.string.local_asr_model_missing))
                append("\n需要文件：${family.groups.joinToString("、") { it.first() }}")
                if (status?.missing?.isNotEmpty() == true) {
                    append("\n尚缺：${status.missing.joinToString("、")}")
                }
                append("\n官方模型包：${family.packageName}")
            }
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.local_asr_model_status)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.local_asr_copy_path) { _, _ -> copyPath(ctx, root) }
            .show()
    }

    private companion object {
        const val REQUEST_MIC = 1001
        const val KEY_ENABLED = "lv_enabled"
        const val KEY_SPACE_VOICE = "lv_space_voice"
        const val KEY_SPACE_VOICE_LOCK = "lv_space_voice_lock"
        const val KEY_SPACE_VOICE_LOCK_SILENCE = "lv_space_voice_lock_silence"

        /** 说完判定列表里「自定义」项的 entryValue，选中后弹输入框填毫秒。 */
        const val CUSTOM_LOCK_SILENCE = "custom"
        const val KEY_VENDOR = "lv_vendor"
        const val KEY_PERMISSION = "lv_permission"
        const val KEY_CATEGORY_BASIC = "lv_category_basic"
        const val KEY_CATEGORY_MODELS = "lv_category_models"
        const val KEY_CATEGORY_TRANSLATE = "lv_category_translate"
        const val KEY_CATEGORY_TTS = "lv_category_tts"
        const val KEY_TTS = "lv_tts"
        const val KEY_TTS_ON_RECOGNIZE = "lv_tts_on_recognize"
        const val KEY_TTS_ON_TRANSLATE = "lv_tts_on_translate"
        const val KEY_TTS_SPEED = "lv_tts_speed"
        const val KEY_TTS_MODEL = "lv_tts_model"
        const val KEY_CATEGORY_RUNTIME = "lv_category_runtime"
        const val KEY_MODELS = "lv_models"
        const val KEY_IMPORT_ZIP = "lv_import_zip"
        const val KEY_DELETE_MODELS = "lv_delete_models"
        const val KEY_SOURCE = "lv_source"
        const val KEY_CATEGORY_RECOG = "lv_category_recog"
        const val KEY_THREADS = "lv_threads"
        const val KEY_LANGUAGE = "lv_language"
        const val KEY_ITN = "lv_itn"
        const val KEY_OUTPUT_CONVERSION = "lv_output_conversion"
        const val KEY_END_PUNCTUATION = "lv_end_punctuation"
        const val KEY_NEURAL_PUNCTUATION = "lv_neural_punctuation"
        const val KEY_PUNCT_MODEL = "lv_punct_model"
        const val KEY_STREAM_BACKUP = "lv_stream_backup"
        const val KEY_STREAM_BACKUP_FAMILY = "lv_stream_backup_family"
        const val KEY_KEEP_ALIVE = "lv_keep_alive"
        const val KEY_POWER_SAVE = "lv_power_save"
        const val KEY_UNLOAD_DELAY = "lv_unload_delay"
        /** 「自定义空闲时间」只是 ListPreference 的入口值，真实分钟数仍存进 keep_alive。 */
        const val KEEP_ALIVE_CUSTOM = "custom"
        const val KEY_TRANSLATE = "lv_translate"
        const val KEY_TRANSLATE_DIRECTION = "lv_translate_direction"
        const val KEY_TRANSLATE_PACKS = "lv_translate_packs"
        const val KEY_TEXT_TRANSLATE = "lv_text_translate"
        const val KEY_TEXT_TRANSLATE_DIRECTION = "lv_text_translate_direction"
        const val KEY_SAVE_RECORDING = "lv_save_recording"
        const val KEY_USAGE = "lv_usage"
        const val KEY_CATEGORY_HOTWORDS = "lv_category_hotwords"
        const val KEY_HOTWORDS = "lv_hotwords"
        const val KEY_HOTWORDS_CUSTOM = "lv_hotwords_custom"
        const val KEY_HOTWORDS_CONTEXT = "lv_hotwords_context"
        const val KEY_HOTWORDS_BOOK_RELOAD = "lv_hotwords_book_reload"
        const val KEY_HOTWORDS_BOOK_IMPORT = "lv_hotwords_book_import"
        const val KEY_CORRECTIONS_ENABLED = "lv_corrections_enabled"
        const val KEY_CORRECTIONS_EDIT = "lv_corrections_edit"
        const val KEY_CORRECTIONS_RELOAD = "lv_corrections_reload"
        /** 模型存放位置：用户目录（使用者资料夹，native 可直接读取）。 */
        const val KEY_USER_DIR = "lv_user_dir"
        const val BIBI_REPO_URL = "https://github.com/BryceWG/BiBi-Keyboard"
        val THREAD_VALUES = arrayOf("1", "2", "3", "4", "6", "8")
        /** 空串 = 自动识别（与 LocalVoiceSettings.language 默认值、引擎 ifBlank{"auto"} 一致）。 */
        val LANGUAGE_VALUES = arrayOf("", "zh", "en", "ja", "ko", "yue")
        val LANGUAGE_LABELS = arrayOf(
            "自动识别（推荐）",
            "中文",
            "英文",
            "日文",
            "韩文",
            "粤语",
        )
        /** AAR 中确实带 language 字段的离线家族。 */
        val LANGUAGE_FAMILIES = setOf("sensevoice", "funasr_nano")
        /** 引擎里真正读取 ITN 的家族；其余家族隐藏该开关，避免给出无效选项。 */
        val ITN_FAMILIES = LANGUAGE_FAMILIES
        /** 可作后备复核的离线家族（流式家族自己不能当自己的后备）。 */
        val BACKUP_FAMILIES = VoiceModels.FAMILIES.filterNot { VoiceModels.isStreaming(it.id) }
        val BACKUP_VALUES = arrayOf("auto") + BACKUP_FAMILIES.map { it.id }.toTypedArray()
        val BACKUP_LABELS = arrayOf("自动（优先 SenseVoice）") + BACKUP_FAMILIES.map { it.label }.toTypedArray()
        /** 简繁转换档位：顺序固定为 正常 / 标准 / 台湾 / 香港 / 繁转简 / 跟随。 */
        val CONVERSION_VALUES = arrayOf("off", "s2t", "s2tw", "s2hk", "t2s", "auto")
        val CONVERSION_LABELS = arrayOf(
            "正常输出",
            "简体 → 繁体（标准）",
            "简体 → 繁体（台湾）",
            "简体 → 繁体（香港）",
            "繁体 → 简体",
            "跟随输入法简/繁开关",
        )
        val CONVERSION_SHORT = CONVERSION_LABELS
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
        val LOCK_SILENCE_VALUES = arrayOf("1000", "1500", "2000", "3000", CUSTOM_LOCK_SILENCE)
        val LOCK_SILENCE_LABELS = arrayOf(
            "1 秒",
            "1.5 秒（推荐）",
            "2 秒",
            "3 秒",
            "自定义…（自己填毫秒数）",
        )
        val UNLOAD_DELAY_VALUES = arrayOf("1", "3", "5", "10", "30")
        val UNLOAD_DELAY_LABELS = arrayOf(
            "1 分钟",
            "3 分钟（推荐）",
            "5 分钟",
            "10 分钟",
            "30 分钟",
        )
    }
}