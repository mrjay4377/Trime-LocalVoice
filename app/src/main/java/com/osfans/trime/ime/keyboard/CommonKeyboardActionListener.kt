/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.Intent
import android.os.SystemClock
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.R
import com.osfans.trime.actions.ocr.OcrCaptureActivity
import com.osfans.trime.actions.ocr.OcrWindow
import com.osfans.trime.core.KeyModifiers
import com.osfans.trime.core.RimeApi
import com.osfans.trime.core.RimeKeyEvent
import com.osfans.trime.daemon.RimeSession
import com.osfans.trime.daemon.launchDeploy
import com.osfans.trime.daemon.launchOnReady
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.theme.ColorManager
import com.osfans.trime.data.theme.Theme
import com.osfans.trime.data.theme.ThemeManager
import com.osfans.trime.data.theme.model.LiquidKeyboard
import com.osfans.trime.ime.bar.InputBarDelegate
import com.osfans.trime.ime.clipboard.ClipboardWindow
import com.osfans.trime.ime.core.TrimeInputMethodService
import com.osfans.trime.ime.dialog.EnabledSchemaPickerDialog
import com.osfans.trime.handwriting.HandwritingSettings
import com.osfans.trime.ime.handwriting.HandwritingWindow
import com.osfans.trime.ime.voice.LocalVoiceController
import com.osfans.trime.ime.voice.LocalVoiceSettings
import com.osfans.trime.ime.voice.OfflineTranslator
import com.osfans.trime.ime.voice.TtsController
import com.osfans.trime.ime.switches.SwitchOptionWindow
import com.osfans.trime.ime.symbol.LiquidWindow
import com.osfans.trime.ime.window.BoardWindowManager
import com.osfans.trime.ui.main.settings.ColorPickerDialog
import com.osfans.trime.ui.main.settings.SoundEffectPickerDialog
import com.osfans.trime.ui.main.settings.ThemePickerDialog
import com.osfans.trime.util.AppUtils
import com.osfans.trime.util.InputMethodUtils
import com.osfans.trime.util.buildIntentFromAction
import com.osfans.trime.util.buildIntentFromArgument
import com.osfans.trime.util.customFormatDateTime
import com.osfans.trime.util.isAsciiPrintable
import com.osfans.trime.util.toast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.kodein.di.DI
import org.kodein.di.DIAware
import org.kodein.di.instance
import splitties.systemservices.clipboardManager
import splitties.systemservices.inputMethodManager
import timber.log.Timber

private val ONE_HAND_OPTIONS =
    setOf("_one_hand_mode_1", "_one_hand_mode_2", "_one_hand_mode_3")

class CommonKeyboardActionListener(override val di: DI) : DIAware {

    private val context: ContextThemeWrapper by instance()
    private val service: TrimeInputMethodService by instance()
    private val theme: Theme by instance()
    private val rime: RimeSession by instance()
    private val windowManager: BoardWindowManager by instance()
    private val keyboardWindow: KeyboardWindow by instance()
    private val liquidWindow: LiquidWindow by instance()

    private val prefs = AppPrefs.defaultInstance()

    /** 候选栏：录音时切到「语音标注」页。 */
    private val inputBarDelegate: InputBarDelegate by instance()

    /** 本地（离线）语音控制器：模型固定从「用户目录 / voice」读取。 */
    private val voiceController: LocalVoiceController by lazy {
        LocalVoiceController(service).apply {
            // 候选栏只负责录音波形；流式中间文字由控制器直接写进目标输入框。
            onRecordingChanged = { active -> inputBarDelegate.setVoiceRecording(active) }
            onLevelChanged = { level -> inputBarDelegate.setVoiceLevel(level) }
            onRecognizingChanged = { recognizing -> inputBarDelegate.setVoiceRecognizing(recognizing) }
        }
    }

    /** 录音起点，用于给「无松手回调」的入口保留再次点击结束的兜底。 */
    private var voiceStartedAt = 0L

    /** 锁定语音状态：请求中 + 首次松手忽略（长按那一下的 UP 不能立刻结束录音）。 */
    private var voiceLockRequested = false
    private var voiceLockIgnoreRelease = false

    /** 仅在「锁定录音进行中（尚未进入识别）」时为 true，供 KeyView 吞掉结束用的空格短按。 */
    private fun isVoiceLockActive(): Boolean =
        voiceLockRequested && voiceController.isActive && !voiceController.isRecognizing

    private fun showDialog(dialog: suspend (RimeApi) -> Dialog) {
        rime.launchOnReady { api ->
            service.lifecycleScope.launch {
                service.showDialog(dialog(api))
            }
        }
    }

    private fun showThemePicker() {
        showDialog { api ->
            ThemePickerDialog.build(service.lifecycleScope, context) {
                api.commitComposition()
            }
        }
    }

    private fun showColorPicker() {
        showDialog { api ->
            ColorPickerDialog.build(service.lifecycleScope, context) {
                api.commitComposition()
            }
        }
    }

    private fun showSoundEffectPicker() {
        showDialog {
            SoundEffectPickerDialog.build(service.lifecycleScope, context)
        }
    }

    private fun showEnabledSchemaPicker() {
        showDialog { api ->
            EnabledSchemaPickerDialog.build(api, service.lifecycleScope, context) {
                setNegativeButton(R.string.enable_schemata) { _, _ ->
                    AppUtils.launchMainToSchemaList(context)
                }
            }
        }
    }

    private fun expandActiveText(input: String): String = if (input.matches(PLACEHOLDER_PATTERN)) {
        input.format(
            service.getActiveText(1),
            service.getActiveText(2),
            service.getActiveText(3),
            service.getActiveText(4),
        )
    } else {
        input
    }

    val listener by lazy {
        object : KeyboardActionListener {
            override fun onPress(keyEventCode: Int) {
                InputFeedbackManager.run {
                    keyPressSound(keyEventCode)
                    keyPressSpeak(keyEventCode)
                }
                // 专用语音键：按下即开始录音，候选栏同步出现语音标注。
                // 本地语音关闭时不在这里处理，交给 onAction 走系统语音输入法，避免切换两次。
                if (keyEventCode == KeyEvent.KEYCODE_VOICE_ASSIST &&
                    LocalVoiceSettings.isEnabled(service)
                ) {
                    startLocalVoiceInput()
                }
            }

            /**
             * 松手结束录音并触发离线识别（长按空格、专用语音键都走这里）。识别中再松手则取消。
             * 锁定语音是例外：长按那一下的松手要忽略，之后静音自动结束；再按一次空格则主动结束。
             */
            override fun onRelease(keyEventCode: Int) {
                if (voiceLockRequested) {
                    if (voiceLockIgnoreRelease) {
                        voiceLockIgnoreRelease = false
                        return
                    }
                    // 识别中（含静音自动结束后的等待）不再响应空格，避免误取消结果；
                    // 顺手清掉锁定标志，下一段重新按键时从头开始。
                    if (voiceController.isRecognizing) {
                        voiceLockRequested = false
                        return
                    }
                    if (voiceController.isActive) {
                        voiceLockRequested = false
                        voiceController.finish()
                    } else {
                        voiceLockRequested = false
                    }
                    return
                }
                if (voiceController.isActive) {
                    if (voiceController.isRecognizing) voiceController.cancel()
                    else voiceController.finish()
                }
            }

            /** 滑出按键 / 触摸被系统打断时放弃本次录音，不上屏。 */
            override fun onCancel() {
                voiceLockRequested = false
                voiceLockIgnoreRelease = false
                voiceController.cancel()
            }

            /** 长按空格键触发语音：与主题 long_click 映射无关，松手由 onRelease 结束。 */
            override fun onSpaceVoice() {
                voiceLockRequested = false
                voiceLockIgnoreRelease = false
                handleLocalVoiceInput()
            }

            /** 长按空格进入锁定语音：松手不结束，说完自动停止；再点一次空格主动结束。 */
            override fun onSpaceVoiceLock() {
                if (!LocalVoiceSettings.isEnabled(service)) {
                    switchToVoiceInputMethod()
                    return
                }
                // 已在录音：视为「再按一次」主动结束（走与 onRelease 相同语义）。
                if (voiceController.isActive) {
                    if (voiceController.isRecognizing) voiceController.cancel()
                    else {
                        voiceLockRequested = false
                        voiceController.finish()
                    }
                    return
                }
                voiceLockRequested = true
                voiceLockIgnoreRelease = true
                if (voiceController.start(lockMode = true)) {
                    voiceStartedAt = SystemClock.elapsedRealtime()
                } else {
                    voiceLockRequested = false
                    voiceLockIgnoreRelease = false
                    inputBarDelegate.setVoiceRecording(false)
                }
            }

            override fun isVoiceLockActive(): Boolean = this@CommonKeyboardActionListener.isVoiceLockActive()

            override fun onAction(action: KeyAction) {
                val text = action.getText(KeyboardWindow.currentKeyboard)
                val shouldHandle = when {
                    action.commit.isNotEmpty() -> {
                        service.commitText(action.commit)
                        false
                    }

                    text.isNotEmpty() -> {
                        onText(text)
                        false
                    }

                    else -> true
                }

                if (shouldHandle) {
                    when (action.code) {
                        KeyEvent.KEYCODE_SWITCH_CHARSET -> handleSwitchCharset(action)
                        KeyEvent.KEYCODE_EISU -> keyboardWindow.switchKeyboard(action.select)
                        KeyEvent.KEYCODE_LANGUAGE_SWITCH -> handleLanguageSwitch(action)
                        KeyEvent.KEYCODE_FUNCTION -> handleFunctionCommand(action)
                        KeyEvent.KEYCODE_SETTINGS -> handleSettings(action)
                        KeyEvent.KEYCODE_PROG_RED -> showColorPicker()
                        KeyEvent.KEYCODE_MENU -> showEnabledSchemaPicker()
                        KeyEvent.KEYCODE_VOICE_ASSIST -> handleLocalVoiceInput()
                        else -> handleDefaultKeyAction(action)
                    }
                }
            }

            /**
             * 语音键（默认主题里是「长按空格」→ KEYCODE_VOICE_ASSIST）。
             *
             * 按住说话：onPress（专用语音键）或长按 onAction 开始录音，候选栏出现语音标注；
             * KeyView 的 onRelease 在松手时结束并识别，滑出按键则由 onCancel 放弃。
             * 录音满 2 分钟自动结束。模型放在「用户目录 / voice」，详见设置 → 本地语音识别。
             * 设置页关闭本地语音后，回退为切换系统语音输入法。
             */
            private fun handleLocalVoiceInput() {
                if (!LocalVoiceSettings.isEnabled(service)) {
                    switchToVoiceInputMethod()
                    return
                }
                // 正常路径已在录音（onPress 先开始），这里不重复开始；
                // 只有从没有松手回调的入口（如工具栏动作）再次触发且已录超过 1 秒才手动结束。
                // 识别中再次触发则取消本次识别。
                if (voiceController.isActive) {
                    if (voiceController.isRecognizing) {
                        voiceController.cancel()
                    } else if (SystemClock.elapsedRealtime() - voiceStartedAt > 1000L) {
                        voiceController.finish()
                    }
                    return
                }
                startLocalVoiceInput()
            }

            private fun startLocalVoiceInput() {
                if (voiceController.isActive) return
                if (voiceController.start()) {
                    voiceStartedAt = SystemClock.elapsedRealtime()
                } else {
                    // 权限/模型缺失导致启动失败时确保标注不会残留。
                    inputBarDelegate.setVoiceRecording(false)
                }
            }

            private fun handleSwitchCharset(action: KeyAction) {
                val option = action.toggle.ifEmpty { return }

                // 主题预设的 one_hand_switch_*（「，」「？」长按）不是 Rime 的简繁开关，
                // 直接切到本地键盘布局状态，与宫格菜单里的「单手键盘模式」保持同步。
                if (option in ONE_HAND_OPTIONS) {
                    val current = KeyboardLayoutState.mode()
                    val next =
                        when (option) {
                            "_one_hand_mode_1" ->
                                if (current == KeyboardLayoutMode.ONE_HAND_LEFT) {
                                    KeyboardLayoutMode.NORMAL
                                } else {
                                    KeyboardLayoutMode.ONE_HAND_LEFT
                                }
                            "_one_hand_mode_2" ->
                                if (current == KeyboardLayoutMode.ONE_HAND_RIGHT) {
                                    KeyboardLayoutMode.NORMAL
                                } else {
                                    KeyboardLayoutMode.ONE_HAND_RIGHT
                                }
                            else ->
                                if (current == KeyboardLayoutMode.ONE_HAND_RIGHT) {
                                    KeyboardLayoutMode.ONE_HAND_LEFT
                                } else {
                                    KeyboardLayoutMode.ONE_HAND_RIGHT
                                }
                        }
                    KeyboardLayoutState.setMode(service, next)
                    Toast.makeText(
                        service,
                        when (next) {
                            KeyboardLayoutMode.ONE_HAND_LEFT -> R.string.one_hand_left
                            KeyboardLayoutMode.ONE_HAND_RIGHT -> R.string.one_hand_right
                            else -> R.string.keyboard_layout_normal
                        },
                        Toast.LENGTH_SHORT,
                    ).show()
                    return
                }

                // 记下键盘「简/繁」键真正切换的 option 名与语义。主题和方案的命名经常不一致
                // （主题写 simplification，方案却用 zh_simp / zh_hant），语音的「跟随」档
                // 只有跟随这个按键本身，才不会永远判成简体。
                action.traditionalWhenToggleOn()?.let { traditionalWhenOn ->
                    LocalVoiceSettings.setCharsetOption(service, option)
                    LocalVoiceSettings.setCharsetTraditionalWhenOn(service, traditionalWhenOn)
                }

                rime.launchOnReady { api ->
                    service.lifecycleScope.launch {
                        val isEnabled = api.getRuntimeOption(option)
                        val isComposing = api.statusCached.isComposing
                        api.setRuntimeOption(option, !isEnabled)
                        if (option == "ascii_mode" && isComposing) {
                            api.getRawInput().takeIf { it.isNotEmpty() }?.let {
                                service.commitText(it)
                                api.clearComposition()
                            }
                        }
                    }
                }
            }

            private fun handleLanguageSwitch(action: KeyAction) {
                when {
                    action.select == ".next" -> service.switchToNextIme()
                    action.select.isNotEmpty() -> service.switchToPrevIme()
                    else -> inputMethodManager.showInputMethodPicker()
                }
            }

            private fun handleFunctionCommand(action: KeyAction) {
                val arg = expandActiveText(action.option)

                when (action.command) {
                    "liquid_keyboard" -> handleLiquidKeyboard(arg)
                    "menu_keyboard" -> windowManager.attachWindow(SwitchOptionWindow(di))
                    // 主题工具栏可配 command: handwriting 直接进入手写面板；
                    // 开箱入口在「更多」菜单里（SwitchOptionWindow）。
                    // 这里只是「入口」，不做功能开关：开关在宫格项「手写输入 · 已开启/已关闭」。
                    "handwriting" ->
                        if (!HandwritingSettings.isEnabled(service)) {
                            Toast
                                .makeText(
                                    service,
                                    R.string.handwriting_switch_off,
                                    Toast.LENGTH_SHORT,
                                ).show()
                        } else if (windowManager.currentWindowIs(HandwritingWindow::class.java)) {
                            windowManager.attachWindow(KeyboardWindow)
                        } else {
                            windowManager.attachWindow(HandwritingWindow(di))
                        }
                    "clipboard_window" -> handleClipboardWindow(arg)
                    "set_color_scheme" -> handleColorScheme(arg)
                    "set_theme" -> handleTheme(arg)
                    "broadcast" -> service.sendBroadcast(Intent(arg))
                    "clipboard" -> handleClipboard()
                    "commit" -> service.commitText(arg)
                    "date" -> service.commitText(customFormatDateTime(arg))
                    "run" -> handleRunCommand(arg)
                    "apply" -> handleApplyCommand(arg)
                    "share_text" -> service.shareText()
                    "select_candidate" -> handleSelectCandidate(arg)
                    "switch_hide_key_symbol" -> switchHideKeySymbol()
                    "switch_hide_key_hint" -> switchHideKeyHint()
                    // 选中文本翻译（离线）：入口在「更多」菜单格子，见 SwitchOptionWindow；
                    // 开关在设置页「本地语音识别 → 选中文本翻译（离线）」，独立于语音翻译。
                    "translate_selected_text" -> translateSelectedText()
                    // 朗读选中文本（离线）：入口在「更多」菜单格子，也支持 command: speak_selected_text。
                    "speak_selected_text" -> speakSelectedText()
                    // 拍照识字：拉起全屏拍照页（整个屏幕取景），识别完关页回键盘出 v146 确认卡片。
                    "ocr" -> launchOcrCapture()
                    else -> handleIntentAction(action.command, arg)                }
            }

            private fun handleLiquidKeyboard(arg: String) {
                // for compatibility
                if (arg == "剪贴" || arg == "clipboard") {
                    windowManager.attachWindow(ClipboardWindow(di))
                    return
                }
                val liquidTagList = theme.liquidKeyboard.getTagList()
                val index = liquidTagList.indexOfFirst { tag ->
                    tag.label == arg || runCatching {
                        LiquidKeyboard.DataType.valueOf(arg.uppercase())
                    }.getOrNull() == tag.type
                }

                if (index >= 0) {
                    windowManager.attachWindow(LiquidWindow)
                    liquidWindow.setDataByIndex(index)
                } else {
                    windowManager.attachWindow(KeyboardWindow)
                }
            }

            /** 拉起全屏拍照识字页（整个屏幕取景）。输入法 Service 启动 Activity 必须带 NEW_TASK。 */
            private fun launchOcrCapture() {
                val launched =
                    runCatching {
                        service.startActivity(
                            Intent(service, OcrCaptureActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }.onFailure { Timber.w(it, "ocr: launch full-screen capture failed") }.isSuccess
                // 降级：极少数 ROM 不允许从 IME 启动 Activity，退回面板内取景，保证功能可用。
                if (!launched) windowManager.attachWindow(OcrWindow(di))
            }

            private fun handleClipboardWindow(arg: String) {
                val tabIndex = arg.toIntOrNull()?.coerceIn(0, 1) ?: 0
                windowManager.attachWindow(ClipboardWindow(di, tabIndex))
            }

            private fun handleColorScheme(arg: String) {
                if (arg in ThemeManager.activeTheme.presetColorSchemes) {
                    ColorManager.setColorScheme(arg)
                }
            }

            private fun handleTheme(arg: String) {
                if (arg.isEmpty()) {
                    // 参数为空时，刷新当前主题
                    val themeId = ThemeManager.prefs.selectedTheme.getValue()
                    service.lifecycleScope.launch { ThemeManager.selectTheme(themeId) }
                } else {
                    // 通过主题名称查找对应的配置ID并切换主题
                    ThemeManager.getAllThemes()
                        .find { it.name.equals(arg, ignoreCase = true) }?.let { item ->
                            service.lifecycleScope.launch { ThemeManager.selectTheme(item.configId) }
                        }
                }
            }

            private fun handleClipboard() {
                clipboardManager.primaryClip
                    ?.getItemAt(0)
                    ?.coerceToText(service)
                    ?.let { service.commitText(it.toString()) }
            }

            private fun handleRunCommand(arg: String) {
                buildIntentFromArgument(arg)?.let { intent ->
                    intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY
                    service.startActivity(intent)
                }
            }

            private fun handleApplyCommand(arg: String) {
                when (arg) {
                    "DEPLOY" -> {
                        Timber.i("try to start maintenance via command ...")
                        rime.launchDeploy(service)
                    }

                    "SYNC_USER_DATA" -> {
                        Timber.i("try to sync rime user data via command ...")
                        rime.launchOnReady { api -> api.syncUserData() }
                    }

                    "UPDATE_CONFIG" -> {
                        Timber.i("try to update rime config via command ...")
                        rime.launchOnReady { api ->
                            api.updateConfig()
                            service.lifecycleScope.launch {
                                Toast.makeText(service, R.string.done, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }

                    else -> Timber.w("Unknown apply method: $arg")
                }
            }

            private fun handleIntentAction(command: String, arg: String) {
                buildIntentFromAction(command, arg)?.let { intent ->
                    intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_HISTORY
                    service.startActivity(intent)
                }
            }

            private fun handleSelectCandidate(arg: String) {
                val index = arg.toIntOrNull() ?: return
                rime.launchOnReady { api ->
                    service.lifecycleScope.launch {
                        api.selectCandidate(index, false)
                    }
                }
            }

            private fun switchHideKeySymbol() {
                val preference = prefs.keyboard.hideKeySymbol
                preference.setValue(!preference.getValue())
            }

            private fun switchHideKeyHint() {
                val preference = prefs.keyboard.hideKeyHint
                preference.setValue(!preference.getValue())
            }

            private fun handleSettings(action: KeyAction) {
                when (action.option) {
                    "theme" -> showThemePicker()
                    "color" -> showColorPicker()
                    "schema" -> AppUtils.launchMainToSchemaList(context)
                    "sound" -> showSoundEffectPicker()
                    else -> AppUtils.launchMainActivity(service)
                }
            }

            private fun switchToVoiceInputMethod() {
                val pkgName = prefs.general.preferredVoiceInput.getValue()
                val voiceInputSubType = if (pkgName.isNotEmpty()) {
                    InputMethodUtils.voiceInputMethods().find {
                        it.first.packageName == pkgName
                    }?.let {
                        it.first.id to it.second
                    } ?: InputMethodUtils.firstVoiceInput()
                } else {
                    InputMethodUtils.firstVoiceInput()
                }
                if (voiceInputSubType != null) {
                    val (id, subType) = voiceInputSubType
                    InputMethodUtils.switchInputMethod(service, id, subType)
                } else {
                    service.toast(R.string.no_voice_input_installed)
                }
            }

            private fun handleDefaultKeyAction(action: KeyAction) {
                val shouldHookShiftKey = when {
                    prefs.keyboard.hookShiftSpace.getValue() && action.code == KeyEvent.KEYCODE_SPACE -> true
                    prefs.keyboard.hookShiftNum.getValue() && action.code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> true
                    prefs.keyboard.hookShiftSymbol.getValue() && action.code in KeyEvent.KEYCODE_GRAVE..KeyEvent.KEYCODE_SLASH -> true
                    prefs.keyboard.hookShiftSymbol.getValue() && action.code in setOf(KeyEvent.KEYCODE_COMMA, KeyEvent.KEYCODE_PERIOD) -> true
                    else -> false
                }

                if (action.modifier == 0 && KeyboardWindow.currentKeyboard.isOnlyShiftOn && shouldHookShiftKey) {
                    onKey(action.code, 0)
                    return
                }

                val modifier = when {
                    action.modifier == 0 -> KeyboardWindow.currentKeyboard.modifier

                    (action.modifier and KeyEvent.META_CTRL_ON) != 0 && isNavigationKey(action.code) ->
                        action.modifier or KeyboardWindow.currentKeyboard.modifier

                    else -> action.modifier
                }

                onKey(action.code, modifier)
            }

            private fun isNavigationKey(keyCode: Int): Boolean = keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT ||
                keyCode == KeyEvent.KEYCODE_MOVE_HOME ||
                keyCode == KeyEvent.KEYCODE_MOVE_END

            override fun onKey(
                keyEventCode: Int,
                metaState: Int,
            ) {
                // An uppercase letter key (e.g. from `{x: A}`) is passed to
                // rime as the uppercase keysym with Shift, matching what a
                // physical keyboard reports via the unicode char, so that
                // rime commits the uppercase letter in ascii mode as well.
                // The generated reverse mapping would otherwise resolve e.g.
                // KEYCODE_A to the lowercase name "a" (XK_a).
                val value =
                    if (metaState and KeyEvent.META_SHIFT_ON != 0 &&
                        keyEventCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z
                    ) {
                        'A'.code + (keyEventCode - KeyEvent.KEYCODE_A) // XK_A..XK_Z
                    } else {
                        val name = KeyCode.codeToKeyName(keyEventCode) ?: "VoidSymbol"
                        RimeKeyEvent.getKeycodeByName(name)
                    }
                val m = if (keyEventCode in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_EQUALS) {
                    metaState or KeyEvent.META_NUM_LOCK_ON
                } else {
                    metaState
                }
                val modifiers = KeyModifiers.fromMetaState(m).modifiers
                service.postRimeJob {
                    if (service.hookKeyboard(keyEventCode, m)) {
                        Timber.d("handleKey: hook")
                        return@postRimeJob
                    }
                    if (processKey(value, modifiers)) {
                        Timber.d("handleKey: processKey")
                        return@postRimeJob
                    }
                    if (AppUtils.launchKeyCategory(service, keyEventCode)) {
                        Timber.d("handleKey: openCategory")
                        return@postRimeJob
                    }
                    // other special cases
                    if (keyEventCode == KeyEvent.KEYCODE_BACK) {
                        service.requestHideSelf(0)
                    }
                }
            }

            override fun onText(input: String) {
                if (input.isEmpty()) return
                Timber.d("onText: $input")
                val status = rime.run { statusCached }
                if (!input[0].isAsciiPrintable() && status.isComposing) {
                    service.postRimeJob { commitComposition() }
                }

                val escaped = input.replace("{}", "{braceleft}{braceright}")
                var i = 0
                while (i < escaped.length) {
                    val value = when (val match = TEXT_INPUT_PATTERN.matchEntire(escaped.substring(i))) {
                        match if (match != null) -> match.groupValues[1]
                        else -> escaped[i].toString()
                    }

                    service.postRimeJob {
                        if (value.run { startsWith('{') && endsWith('}') }) {
                            val token = value.removeSurrounding("{", "}")
                            onAction(theme.resolveAction(token))
                        } else if (!value[0].isAsciiPrintable()) {
                            service.commitText(value)
                        } else {
                            simulateKeySequence(value)
                        }
                    }

                    i += value.length
                }
            }
        }
    }

    /**
     * 选中文本离线翻译（不需语音）：
     * 取目标编辑框里选中的文字（[TrimeInputMethodService.getActiveText] 的 type 3）→
     * 调 [OfflineTranslator.translate] 整段翻译 → 用译文替换原选区上屏。
     * 全程本地：除首次下载语言包需联网外，翻译不联网；语言包缺失 / 引擎不可用时
     * 不改动原文并提示，绝不让翻译失败吃掉用户已选中的内容。
     *
     * 供「更多」菜单格子（[SwitchOptionWindow] 的
     * [com.osfans.trime.ime.switches.SwitchOptionEntry.Static.Type.TranslateSelection]）直接调用；
     * 也可在主题里用 `command: translate_selected_text` 触发（见 [listener] 的 [handleFunctionCommand]）。
     */
    fun translateSelectedText() {
        if (!LocalVoiceSettings.isTextTranslateEnabled(service)) {
            service.toast(
                "选中文本翻译已在设置里关闭（设置 → 本地语音识别 → 选中文本翻译）",
                Toast.LENGTH_SHORT,
            )
            return
        }
        if (!OfflineTranslator.isAvailable()) {
            service.toast("当前设备不支持离线翻译（需 Android 9+ / arm64）", Toast.LENGTH_SHORT)
            return
        }
        // 严格取「当前选区」：getActiveText(3) 在无选区时会 fallback 到光标前文/上次提交，
        // 导致翻译错内容；这里必须只用 getSelectedText。
        // 保留选区首尾原有的空白（换行/空格行），只把中间的实际文字送去翻译；
        // 替换时再把首尾空白原样补回，否则选区附带的空行/空格行会被 trim 吃掉。
        val rawSelected = service.currentInputConnection?.getSelectedText(0)?.toString().orEmpty()
        val leadingWs = rawSelected.takeWhile { it.isWhitespace() }
        val trailingWs = rawSelected.takeLastWhile { it.isWhitespace() }
        val coreEnd = rawSelected.length - trailingWs.length
        val selected =
            if (leadingWs.length < coreEnd) rawSelected.substring(leadingWs.length, coreEnd) else ""
        val direction = LocalVoiceSettings.textTranslateDirection(service)
        val chain = OfflineTranslator.chain(direction, OfflineTranslator.isChinese(selected))
        service.lifecycleScope.launch {
            // 分步诊断：先查语言包是否真的就绪（en→zh-Hans 等），把结果直接显示出来，
            // 避免只弹「翻译未就绪」让用户不知道是没下载、没选中还是引擎出错。
            val missing =
                withContext(Dispatchers.IO) {
                    chain.pairs.filterNot { OfflineTranslator.ready(service, it) }
                        .map(OfflineTranslator::pairLabel)
                }
            if (selected.isEmpty()) {
                showTranslateDiagnostic(
                    "取不到选中文本",
                    "当前输入框没有可用的选区。\n" +
                        "· 请长按文字后点「全选/选择」手动选中一段再试；\n" +
                        "· 部分 App（如某些浏览器/微信）不允许输入法读取选区；\n" +
                        "· 可先把文字复制到剪贴板再试（后续版本会增加剪贴板翻译）。\n\n" +
                        "方向：${chain.label}\n语言包：${if (missing.isEmpty()) "已全部就绪" else "缺 ${missing.joinToString("、")}"}",
                )
                return@launch
            }
            if (missing.isNotEmpty()) {
                showTranslateDiagnostic(
                    "离线语言包未就绪",
                    "方向：${chain.label}${if (chain.pairs.size > 1) " · 需装齐 ${chain.pairs.size} 套包" else ""}\n" +
                        "缺少：${missing.joinToString("、")}\n\n" +
                        "请到 设置 → 离线翻译 →「下载并安装语言包」或「从本地导入模型（ZIP）」。\n" +
                        "每套约 30–50MB，首次需联网且下载较慢，请等提示「就绪」后再翻译。",
                )
                return@launch
            }
            service.toast("正在离线翻译…", Toast.LENGTH_SHORT)
            val translated = runCatching {
                OfflineTranslator.translate(service, selected, direction)
            }.getOrNull()
            if (translated.isNullOrBlank()) {
                val err = runCatching { OfflineTranslator.installed(service, chain.pairs[0]) }.getOrNull()
                showTranslateDiagnostic(
                    "翻译返回空结果",
                    "已选中「${selected.take(40)}${if (selected.length > 40) "…" else ""}」，" +
                        "方向 ${chain.label}，语言包已就绪，但引擎返回空。\n\n" +
                        "引擎模型状态：${err?.toString()?.take(60) ?: "未知"}\n" +
                        "请确认选中的是 ${chain.pairs[0].source} 文本（英文→中文请选英文段落）。",
                )
                return@launch
            }
            replaceSelectionWithText(translated, leadingWs, trailingWs)
            service.toast("已替换为译文：$translated", Toast.LENGTH_SHORT)
            if (LocalVoiceSettings.isTtsOnTranslate(service)) TtsController.speak(service, translated)
        }
    }

    /**
     * 朗读选中文本：取编辑器当前选区（严格用 getSelectedText，不 fallback），
     * 交给 [TtsController] 离线朗读，不改动原文。
     * 供「更多」菜单格子（[SwitchOptionEntry.Static.Type.SpeakSelection]）与
     * `command: speak_selected_text` 触发。
     */
    fun speakSelectedText() {
        val selected = service.currentInputConnection?.getSelectedText(0)?.toString()?.trim().orEmpty()
        if (selected.isEmpty()) {
            service.toast("没有选中文本，请先长按文字选中一段再朗读", Toast.LENGTH_SHORT)
            return
        }
        TtsController.speak(service, selected)
    }

    /**
     * 剪贴板条目翻译：长按剪贴板条目菜单触发。
     * 与「翻译选中文本」共用离线引擎和方向设置；译文不直接替换，而是弹窗展示，
     * 用户可选「上屏」（插入输入框）或「复制译文」，原文仍保留在剪贴板历史里。
     */
    fun translateClipboardText(text: String) {
        if (!LocalVoiceSettings.isTextTranslateEnabled(service)) {
            service.toast(
                "文本翻译已在设置里关闭（设置 → 本地语音识别 → 选中文本翻译）",
                Toast.LENGTH_SHORT,
            )
            return
        }
        if (!OfflineTranslator.isAvailable()) {
            service.toast("当前设备不支持离线翻译（需 Android 9+ / arm64）", Toast.LENGTH_SHORT)
            return
        }
        val source = text.trim()
        if (source.isEmpty()) {
            service.toast("剪贴板条目没有可翻译的文字", Toast.LENGTH_SHORT)
            return
        }
        val direction = LocalVoiceSettings.textTranslateDirection(service)
        val chain = OfflineTranslator.chain(direction, OfflineTranslator.isChinese(source))
        service.lifecycleScope.launch {
            val missing =
                withContext(Dispatchers.IO) {
                    chain.pairs.filterNot { OfflineTranslator.ready(service, it) }
                        .map(OfflineTranslator::pairLabel)
                }
            if (missing.isNotEmpty()) {
                showTranslateDiagnostic(
                    "离线语言包未就绪",
                    "方向：${chain.label}${if (chain.pairs.size > 1) " · 需装齐 ${chain.pairs.size} 套包" else ""}\n" +
                        "缺少：${missing.joinToString("、")}\n\n" +
                        "请到 设置 → 离线翻译 →「下载并安装语言包」或「从本地导入模型（ZIP）」。\n" +
                        "每套约 30–50MB，首次需联网且下载较慢，请等提示「就绪」后再翻译。",
                )
                return@launch
            }
            service.toast("正在离线翻译…", Toast.LENGTH_SHORT)
            val translated = runCatching {
                OfflineTranslator.translate(service, source, direction)
            }.getOrNull()
            if (translated.isNullOrBlank()) {
                showTranslateDiagnostic(
                    "翻译返回空结果",
                    "已取剪贴板「${source.take(40)}${if (source.length > 40) "…" else ""}」，" +
                        "方向 ${chain.label}，语言包已就绪，但引擎返回空。\n\n" +
                        "请确认该条目是 ${chain.pairs[0].source} 文本。",
                )
                return@launch
            }
            showClipboardTranslationResult(source, translated, chain.label)
        }
    }

    /** 译文结果弹窗：展示原文摘要与译文，「上屏」插入输入框，「复制译文」写入系统剪贴板。 */
    private fun showClipboardTranslationResult(
        source: String,
        translated: String,
        directionLabel: String,
    ) {
        val excerpt =
            source.take(60) + if (source.length > 60) "…" else ""
        val message =
            "方向：$directionLabel\n原文：${excerpt.replace("\n", " ⏎ ")}\n\n译文：\n$translated"
        val dialog =
            AlertDialog.Builder(context)
                .setTitle(R.string.translate_clipboard_title)
                .setMessage(message)
                .setPositiveButton(R.string.translate_clipboard_insert) { _, _ ->
                    service.commitText(translated)
                    service.toast("译文已上屏", Toast.LENGTH_SHORT)
                }
                .setNeutralButton(R.string.translate_clipboard_copy) { _, _ ->
                    runCatching {
                        clipboardManager.setPrimaryClip(ClipData.newPlainText("翻译结果", translated))
                    }
                    service.toast("译文已复制", Toast.LENGTH_SHORT)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .create()
        service.showDialog(dialog)
    }

    /**
     * 用译文替换当前选区：beginBatchEdit + 删选区 + 写入译文，避免破坏光标后内容。
     * [leading]/[trailing] 是选区首尾原有的空白（空行/空格行），删掉整个原选区后原样补回，
     * 这样翻译只改动正文，不会吃掉选区附带的换行与空格。
     */
    private fun replaceSelectionWithText(translated: String, leading: String, trailing: String) {
        val ic = service.currentInputConnection ?: return
        ic.beginBatchEdit()
        // 关键：绝不能用 deleteSurroundingText 删选区。Android BaseInputConnection 在
        // 「当前有选区」时会先删选区，再按 beforeLength 额外删光标之前的字符——传 selLen
        // 等于「删掉选区 + 再删掉选区前同样长度的文字」，正好把选区前面的空行/空格行吃掉。
        // commitText 按 InputConnection 规范会自动替换当前选区，选区外内容一律不动。
        ic.commitText(leading + translated + trailing, 1)
        ic.endBatchEdit()
    }

    /** 在输入法窗口上弹一个可截图的诊断框，替代一闪而过的 toast。 */
    private fun showTranslateDiagnostic(title: String, message: String) {
        service.lifecycleScope.launch {
            runCatching {
                service.showDialog(
                    AlertDialog.Builder(context)
                        .setTitle(title)
                        .setMessage(message)
                        .setPositiveButton(android.R.string.ok, null)
                        .create(),
                )
            }
        }
    }

    companion object {
        /**
         * Regex for combined key events.
         * group(1) captures either:
         *   - a plain prefix (optionally preceded by {Escape}) from the left branch,
         *   - or a standalone {xxx} block from the right branch.
         * The trailing .* consumes the rest of the input without affecting group(1).
         */
        private val TEXT_INPUT_PATTERN = """^((?:\{Escape\})?[^{}]+|\{[^{}]+\}).*$""".toRegex()

        private val PLACEHOLDER_PATTERN = Regex(".*(%([1-4]\\$)?s).*")
    }
}
