/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.core

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.FrameLayout
import android.widget.Toast
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.actions.ocr.OcrCard
import com.osfans.trime.actions.ocr.OcrCaptureBridge
import com.osfans.trime.core.KeyModifiers
import com.osfans.trime.core.KeyValue
import com.osfans.trime.core.RimeApi
import com.osfans.trime.core.RimeKeyMapping
import com.osfans.trime.core.RimeMessage
import com.osfans.trime.daemon.RimeDaemon
import com.osfans.trime.daemon.RimeSession
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.prefs.PreferenceDelegate
import com.osfans.trime.data.prefs.PreferenceDelegateProvider
import com.osfans.trime.data.theme.ColorManager
import com.osfans.trime.data.theme.ThemeManager
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.bar.ui.AutoTranslateBar
import com.osfans.trime.ime.candidates.rerank.ContextCandidateReranker
import com.osfans.trime.ime.composition.CandidatesView
import com.osfans.trime.ime.keyboard.InputFeedbackManager
import com.osfans.trime.ime.keyboard.KeyboardLayoutMode
import com.osfans.trime.ime.keyboard.KeyboardLayoutState
import com.osfans.trime.ime.voice.LocalVoiceSettings
import com.osfans.trime.ime.voice.OfflineTranslator
import com.osfans.trime.ime.voice.VoiceLifecycle
import com.osfans.trime.receiver.RimeIntentReceiver
import com.osfans.trime.util.any
import com.osfans.trime.util.findSectionFrom
import com.osfans.trime.util.forceShowSelf
import com.osfans.trime.util.monitorCursorAnchor
import com.osfans.trime.util.styledFloat
import com.osfans.trime.util.toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.launch
import splitties.systemservices.clipboardManager
import splitties.systemservices.inputMethodManager
import timber.log.Timber

/** [輸入法][InputMethodService]主程序  */

open class TrimeInputMethodService : LifecycleInputMethodService() {
    private lateinit var rime: RimeSession
    private val jobs = Channel<Job>(capacity = Channel.UNLIMITED)

    private val prefs = AppPrefs.defaultInstance()
    private lateinit var decorView: View
    private lateinit var contentView: FrameLayout
    private lateinit var lastKnownConfig: Configuration
    private var inputView: InputView? = null

    /** 当前输入视图；供 OcrWindow 等面板取用（读入只读，无副作用）。 */
    internal val currentInputView: InputView? get() = inputView
    private var candidatesView: CandidatesView? = null
    private val navBarManager = NavigationBarManager()
    private val inputDeviceManager = InputDeviceManager { useVirtualKeyboard, useCandidatesView ->
        postRimeJob {
            setCandidatePagingMode(useCandidatesView)
        }
        currentInputConnection?.monitorCursorAnchor(useCandidatesView)
        val scope = themeScope ?: return@InputDeviceManager
        window.window?.let {
            navBarManager.evaluate(it, useVirtualKeyboard, scope.colors)
        }
    }
    private val rimeIntentReceiver = RimeIntentReceiver()

    private var lastCommittedText: String = ""

    private var composingText: String = ""

    /** 输入视图曾收起（切 App / 离开输入框）的标记，用于识别「重入文本窗」。 */
    private var inputViewWasHidden = false

    private var cursorUpdateIndex = 0

    private val recreateInputViewPrefs: Array<PreferenceDelegate<*>> = arrayOf(
        prefs.keyboard.expandKeypressArea,
        prefs.keyboard.hideKeySymbol,
        prefs.keyboard.hideKeyHint,
        prefs.keyboard.hideInputBar,
        prefs.advanced.ignoreSystemGestureInsets,
    )

    private val themeScope: ThemeScope?
        get() = ColorManager.currentScope()

    @Keep
    private val recreateInputViewListener =
        PreferenceDelegate.OnChangeListener<Any> { _, _ ->
            themeScope?.let { replaceInputView(it) }
        }

    @Keep
    private val recreateCandidatesViewListener =
        PreferenceDelegateProvider.OnChangeListener {
            themeScope?.let { replaceCandidateView(it) }
        }

    @Keep
    private val onThemeChangeListener =
        ThemeManager.OnThemeChangeListener {
            themeScope?.let { replaceInputViews(it) }
        }

    @Keep
    private val onColorChangeListener =
        ColorManager.OnColorChangeListener {
            ContextCompat.getMainExecutor(this).execute {
                // A scheme-only change restyles the tree in place; theme
                // switches rebuild it through onThemeChangeListener.
                val scope = themeScope ?: return@execute
                inputView?.refreshColors()
                candidatesView?.refreshColors()
                window.window?.let {
                    navBarManager.evaluate(it, inputDeviceManager.useVirtualKeyboard, scope.colors)
                }
            }
        }

    /**
     * 「导航栏背景」开关本身只写 prefs，evaluate() 原本只在配色/主题变化时触发，
     * 单独改这个开关不会重绘导航栏。这里监听其变化后立即重新评估。
     */
    @Keep
    private val onNavbarBackgroundChange =
        PreferenceDelegate.OnChangeListener<Any> { _, _ ->
            ContextCompat.getMainExecutor(this).execute {
                val scope = themeScope ?: return@execute
                window.window?.let {
                    navBarManager.evaluate(it, inputDeviceManager.useVirtualKeyboard, scope.colors)
                }
            }
        }

    private fun postJob(
        scope: CoroutineScope,
        block: suspend () -> Unit,
    ): Job {
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        jobs.trySend(job)
        return job
    }

    /**
     * Post a rime operation to [jobs] to be executed
     *
     * Unlike `rime.runOnReady` or `rime.launchOnReady` where
     * subsequent operations can start if the prior operation is not finished (suspended),
     * [postRimeJob] ensures that operations are executed sequentially.
     */
    fun postRimeJob(block: suspend RimeApi.() -> Unit) = postJob(rime.lifecycleScope) { rime.runOnReady(block) }

    private suspend fun updateRimeOption(api: RimeApi) {
        try {
            api.setRuntimeOption("soft_cursor", prefs.keyboard.useSoftCursor.getValue()) // 軟光標
        } catch (e: Exception) {
            Timber.e(e)
        }
    }

    private fun registerReceiver() {
        val intentFilter =
            IntentFilter().apply {
                addAction(RimeIntentReceiver.ACTION_DEPLOY)
                addAction(RimeIntentReceiver.ACTION_SYNC_USER_DATA)
            }
        ContextCompat.registerReceiver(
            this,
            rimeIntentReceiver,
            intentFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onCreate() {
        com.osfans.trime.ime.voice.StrictOfflineGuard.attach(this)
        rime = RimeDaemon.createSession(javaClass.name)
        lifecycleScope.launch {
            jobs.consumeEach { it.join() }
        }
        lifecycleScope.launch {
            rime.run { messageFlow }.collect {
                handleRimeMessage(it)
            }
        }
        recreateInputViewPrefs.forEach {
            it.registerOnChangeListener(recreateInputViewListener)
        }
        prefs.candidates.registerOnChangeListener(recreateCandidatesViewListener)
        // 主题与配色不再等 rime ready：ThemeLoader 优先从 YAML 源文件加载（不依赖引擎），
        // 这样首次 onCreateInputView 就能拿到 scope，切换输入法回来时键盘不必等 native
        // 部署完成。仅当源文件损坏、回退到 librime 部署产物失败时才推迟到 ready 重试。
        val themeReady = runCatching { ThemeManager.init(resources.configuration) }.isSuccess
        ThemeManager.addOnChangedListener(onThemeChangeListener)
        ColorManager.addOnChangedListener(onColorChangeListener)
        ThemeManager.prefs.navbarBackground.registerOnChangeListener(onNavbarBackgroundChange)
        if (!themeReady) {
            lifecycleScope.launch {
                rime.runOnReady {
                    runCatching { ThemeManager.init(resources.configuration) }
                        .onFailure { Timber.e(it, "theme init failed even after rime ready") }
                }
            }
        }
        InputFeedbackManager.init(this)
        ContextCandidateReranker.attach(this)
        registerReceiver()
        super.onCreate()
        Timber.d("onCreate")
        // 全屏拍照识字页的结果桥接：Activity 关闭后键盘回来时在这里提交文字。
        OcrCaptureBridge.bind(this)
        decorView = window.window!!.decorView
        contentView = decorView.findViewById(android.R.id.content)
        lastKnownConfig = Configuration(resources.configuration)
    }

    private fun handleRimeMessage(it: RimeMessage<*>) {
        when (it) {
            is RimeMessage.CommitTextMessage -> {
                if (!it.data.text.isNullOrEmpty()) {
                    commitText(it.data.text)
                }
            }

            is RimeMessage.InlinePreeditMessage -> {
                updateComposingText(it.data)
            }

            is RimeMessage.KeyMessage ->
                it.data.let msg@{
                    // 卡片激活时退格键改删卡片里的字，而不是去改 App 里已上屏的文本。
                    if (OcrCard.isActive && !OcrCard.bypass) {
                        if (it.value.value == RimeKeyMapping.RimeKey_BackSpace ||
                            it.value.keyCode == KeyEvent.KEYCODE_DEL
                        ) {
                            OcrCard.backspace()
                            return
                        }
                    }
                    // 翻译栏激活时退格键改删翻译栏里的原文并刷新译文，不去改 App 里已上屏的译文；
                    // 正在拼拼音（composingText 非空）时仍交由 Rime 正常删编码。
                    if (AutoTranslateBar.isActive && composingText.isEmpty() &&
                        (it.value.value == RimeKeyMapping.RimeKey_BackSpace ||
                            it.value.keyCode == KeyEvent.KEYCODE_DEL) &&
                        AutoTranslateBar.backspace()
                    ) {
                        return
                    }
                    if (it.isVirtual) {
                        when (it.value.value) {
                            RimeKeyMapping.RimeKey_Return ->
                                if (it.modifiers.isReturnChord()) {
                                    sendDownUpKeyEvent(
                                        it.value.keyCode,
                                        it.modifiers.metaState or meta(
                                            alt = it.modifiers.alt,
                                            shift = it.modifiers.shift,
                                            ctrl = it.modifiers.ctrl,
                                            meta = it.modifiers.meta,
                                        ),
                                    )
                                } else {
                                    handleReturnKey()
                                }

                            else -> {
                                val keyCode = it.value.keyCode
                                if (keyCode != KeyEvent.KEYCODE_UNKNOWN) {
                                    // recognized keyCode
                                    sendDownUpKeyEvent(
                                        keyCode,
                                        it.modifiers.metaState or meta(
                                            alt = it.modifiers.alt,
                                            shift = it.modifiers.shift,
                                            ctrl = it.modifiers.ctrl,
                                            meta = it.modifiers.meta,
                                        ),
                                    )
                                    if (it.modifiers.ctrl && keyCode == KeyEvent.KEYCODE_C) clearTextSelection()
                                } else {
                                    if (it.value.value > 0) {
                                        runCatching {
                                            commitText(Character.toString(it.value.value))
                                        }.getOrElse { t -> Timber.w(t, "Unhandled Virtual KeyEvent: $it") }
                                    } else {
                                        Timber.w("Unhandled Virtual KeyEvent: $it")
                                    }
                                }
                            }
                        }
                    } else {
                        val keyCode = it.value.keyCode
                        if (keyCode != KeyEvent.KEYCODE_UNKNOWN) {
                            // recognized keyCode
                            val eventTime = SystemClock.uptimeMillis()
                            if (it.modifiers.release) {
                                sendUpKeyEvent(eventTime, keyCode, it.modifiers.metaState)
                            } else {
                                sendDownKeyEvent(eventTime, keyCode, it.modifiers.metaState)
                            }
                        } else {
                            if (!it.modifiers.release && it.value.value > 0) {
                                runCatching {
                                    commitText(Character.toString(it.value.value))
                                }.getOrElse { t -> Timber.w(t, "Unhandled Rime KeyEvent: $it") }
                            } else {
                                Timber.w("Unhandled Rime KeyEvent: $it")
                            }
                        }
                    }
                }

            is RimeMessage.DeployMessage -> {
                if (it.data == RimeMessage.DeployMessage.State.Success) {
                    // The deployment may have refreshed the current theme's artifact.
                    val themeId = ThemeManager.prefs.selectedTheme.getValue()
                    lifecycleScope.launch { ThemeManager.selectTheme(themeId) }
                }
            }

            else -> {}
        }
    }

    private fun replaceInputView(scope: ThemeScope): InputView {
        // 旧输入视图即将被替换：先 detach 翻译栏，避免 isActive / service 跨视图残留。
        AutoTranslateBar.detach()
        val newInputView = InputView(this, rime, scope)
        setInputView(newInputView)
        inputDeviceManager.setInputView(newInputView)
        inputView = newInputView
        return newInputView
    }

    private fun replaceCandidateView(scope: ThemeScope): CandidatesView {
        val newCandidatesView = CandidatesView(this, rime, scope)
        candidatesView?.let { contentView.removeView(it) }
        contentView.addView(newCandidatesView)
        inputDeviceManager.setCandidatesView(newCandidatesView)
        candidatesView = newCandidatesView
        if (decorLocationUpdated) {
            candidatesView?.updateCursorAnchor(anchorPosition, contentSize)
        } else {
            candidatesView?.updateCursorAnchor(contentSize)
        }
        return newCandidatesView
    }

    private fun replaceInputViews(scope: ThemeScope) {
        navBarManager.evaluate(window.window!!, inputDeviceManager.useVirtualKeyboard, scope.colors)
        replaceInputView(scope)
        replaceCandidateView(scope)
        inputView?.updateEnterKeyLabel(currentInputEditorInfo)
        // 切主题 / 重建视图时若翻译开关仍开，恢复翻译栏。
        if (inputView?.isShown == true) restoreAutoTranslateBarIfEnabled()
    }

    override fun onDestroy() {
        VoiceLifecycle.onDestroy()
        InputFeedbackManager.destroy()
        ContextCandidateReranker.destroy()
        inputView = null
        recreateInputViewPrefs.forEach {
            it.unregisterOnChangeListener(recreateInputViewListener)
        }
        prefs.candidates.unregisterOnChangeListener(recreateCandidatesViewListener)
        ThemeManager.removeOnChangedListener(onThemeChangeListener)
        ColorManager.removeOnChangedListener(onColorChangeListener)
        ThemeManager.prefs.navbarBackground.unregisterOnChangeListener(onNavbarBackgroundChange)
        super.onDestroy()
        unregisterReceiver(rimeIntentReceiver)
        RimeDaemon.destroySession(javaClass.name)
    }

    /** 供手写面板底部的「换行」键复用：与键盘回车键完全同一套编辑器动作判定。 */
    fun handleReturnKey() {
        val info = currentInputEditorInfo
        val action = EditorEnterAction.resolve(info.inputType, info.imeOptions, info.actionId, info.actionLabel)
        if (action == null) {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        } else {
            currentInputConnection.performEditorAction(action)
        }
    }

    /**
     * https://github.com/fcitx5-android/fcitx5-android/blob/fe3a618c8fd18842305d2f8ec2880fcc67ec1679/app/src/main/java/org/fcitx/fcitx5/android/input/FcitxInputMethodService.kt#L523-#L547
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        postRimeJob { clearComposition() }
        val keyboardUiModeMask = ActivityInfo.CONFIG_KEYBOARD or
            ActivityInfo.CONFIG_KEYBOARD_HIDDEN or
            ActivityInfo.CONFIG_UI_MODE
        val diff = lastKnownConfig.diff(newConfig)
        Timber.d("onConfigurationChanged diff=$diff")
        if (diff and keyboardUiModeMask != diff) {
            super.onConfigurationChanged(newConfig)
        }
        lastKnownConfig.setTo(newConfig)
    }

    private val contentSize = floatArrayOf(0f, 0f)
    private val decorLocation = floatArrayOf(0f, 0f)
    private val decorLocationInt = intArrayOf(0, 0)
    private var decorLocationUpdated = false

    private fun updateDecorLocation() {
        contentSize[0] = contentView.width.toFloat()
        contentSize[1] =
            if (inputDeviceManager.useVirtualKeyboard) {
                inputViewLocation[1].toFloat()
            } else {
                contentView.height.toFloat()
            }
        decorView.getLocationOnScreen(decorLocationInt)
        decorLocation[0] = decorLocationInt[0].toFloat()
        decorLocation[1] = decorLocationInt[1].toFloat()
        // contentSize and decorLocation can be completely wrong,
        // when measuring right after the very first onStartInputView() of an IMS' lifecycle
        if (contentSize[0] > 0 && contentSize[1] > 0) {
            decorLocationUpdated = true
        }
    }

    private val anchorPosition = RectF()

    override fun onUpdateCursorAnchorInfo(info: CursorAnchorInfo) {
        val bounds = info.getCharacterBounds(0)
        // update anchorPosition
        if (bounds == null) {
            // composing is disabled in target app or trime settings
            // use the position of the insertion marker instead
            anchorPosition.top = info.insertionMarkerTop
            anchorPosition.left = info.insertionMarkerHorizontal
            anchorPosition.bottom = info.insertionMarkerBottom
            anchorPosition.right = info.insertionMarkerHorizontal
        } else {
            // for different writing system (e.g. right to left languages),
            // we have to calculate the correct RectF
            val horizontal = if (candidatesView?.layoutDirection == View.LAYOUT_DIRECTION_RTL) bounds.right else bounds.left
            anchorPosition.top = bounds.top
            anchorPosition.left = horizontal
            anchorPosition.bottom = bounds.bottom
            anchorPosition.right = horizontal
        }
        if (!decorLocationUpdated) {
            updateDecorLocation()
        }
        if (anchorPosition.any(Float::isNaN)) {
            candidatesView?.updateCursorAnchor(contentSize)
            return
        }
        info.matrix.mapRect(anchorPosition)
        val (dX, dY) = decorLocation
        anchorPosition.offset(-dX, -dY)
        candidatesView?.updateCursorAnchor(anchorPosition, contentSize)
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(
            oldSelStart,
            oldSelEnd,
            newSelStart,
            newSelEnd,
            candidatesStart,
            candidatesEnd,
        )
        cursorUpdateIndex += 1
        handleCursorUpdate(newSelStart, newSelEnd, candidatesStart, candidatesEnd, cursorUpdateIndex)
        inputView?.updateSelection(newSelStart, newSelEnd)
    }

    private fun handleCursorUpdate(
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
        updateIndex: Int,
    ) {
        if (newSelStart != newSelEnd) return
        if (candidatesStart == candidatesEnd) return
        if (newSelStart in candidatesStart..candidatesEnd) {
            val position = newSelStart - candidatesStart
            if (position != composingText.length) {
                postRimeJob {
                    if (updateIndex != cursorUpdateIndex) return@postRimeJob
                    Timber.d("handleCursorUpdate: move rime cursor to $position")
                    moveCursorPos(position)
                }
            }
        } else {
            Timber.d("handleCursorUpdate: clear composition")
            postRimeJob {
                clearComposition()
            }
        }
    }

    private val inputViewLocation = intArrayOf(0, 0)
    private val floatingBounds = Rect()
    private var transparentBackdrop = false
    private var savedBackdrop: Drawable? = null

    /**
     * 咩版式悬浮键盘的窗口底色（v51）。
     *
     * IME 窗口是 MATCH_PARENT 全屏的，悬浮时卡片之外必须能透出后面的应用，
     * 所以把窗口底色清成透明；退出悬浮时**精确还原**原先的 drawable（可能是 null），
     * 不能按主题重新取一份 —— 否则普通模式下不透明的 windowBackground 会盖住上半屏。
     */
    fun setInputWindowBackdropTransparent(transparent: Boolean, force: Boolean = false) {
        if (!force && transparentBackdrop == transparent) return
        val win = window?.window ?: return
        if (transparent) {
            savedBackdrop = win.peekDecorView()?.background
            win.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            transparentBackdrop = true
        } else {
            win.setBackgroundDrawable(savedBackdrop)
            transparentBackdrop = false
        }
    }

    /** 模式或几何变化后刷新窗口底色与可触摸区域；decorView.requestLayout 会触发 onComputeInsets。 */
    fun applyFloatingWindowMode() {
        val floating = KeyboardLayoutState.mode() == KeyboardLayoutMode.FLOATING
        setInputWindowBackdropTransparent(floating)
        if (::decorView.isInitialized) decorView.requestLayout()
    }

    override fun onComputeInsets(outInsets: Insets) {
        val floating =
            inputDeviceManager.useVirtualKeyboard &&
                inputView?.getFloatingKeyboardBoundsInWindow(floatingBounds) == true
        if (floating) {
            // 悬浮卡片浮在应用内容之上：不顶起输入框，只有卡片（含编码栏与角条）接收触摸，
            // 其余区域穿透给下面的应用，这样键盘拖到屏幕中间时聊天内容仍可见、可点。
            outInsets.apply {
                contentTopInsets = decorView.height
                visibleTopInsets = decorView.height
                touchableInsets = Insets.TOUCHABLE_INSETS_REGION
                touchableRegion.set(floatingBounds)
                inputView?.addResizeHandlesToTouchableRegion(touchableRegion)
            }
            return
        }
        if (inputDeviceManager.useVirtualKeyboard) {
            val iv = inputView
            iv?.keyboardView?.getLocationInWindow(inputViewLocation)
            outInsets.apply {
                contentTopInsets = inputViewLocation[1]
                visibleTopInsets = inputViewLocation[1]
                // 卡片/翻译栏激活时把「键盘 ∪ 卡片/翻译栏」并进可触摸区域，否则上方的点击会穿透到 App。
                if (OcrCard.isActive || AutoTranslateBar.isActive) {
                    touchableInsets = Insets.TOUCHABLE_INSETS_REGION
                    touchableRegion.set(
                        Rect(
                            inputViewLocation[0],
                            inputViewLocation[1],
                            inputViewLocation[0] + (iv?.keyboardView?.width ?: 0),
                            inputViewLocation[1] + (iv?.keyboardView?.height ?: 0),
                        ),
                    )
                    iv?.getOcrCardTouchRegion(touchableRegion)
                    iv?.getAutoTranslateTouchRegion(touchableRegion)
                } else {
                    touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
                }
            }
        } else {
            val n = decorView.findViewById<View>(android.R.id.navigationBarBackground)?.height ?: 0
            val h = decorView.height - n
            outInsets.apply {
                contentTopInsets = h
                visibleTopInsets = h
                touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
            }
        }
    }

    // always show InputView since we delegate CandidatesView's visibility to it
    @SuppressLint("MissingSuperCall")
    override fun onEvaluateInputViewShown() = true

    fun superEvaluateInputViewShown() = super.onEvaluateInputViewShown()

    override fun onCreateInputView(): View? {
        val scope = themeScope
        if (scope == null) {
            Timber.w("ThemeScope is not ready yet; deferring input view creation")
            return null
        }
        replaceInputViews(scope)
        // We will call `setInputView` by ourselves. This is fine.
        return null
    }

    override fun setInputView(view: View) {
        super.setInputView(view)
        val inputArea = contentView.findViewById<FrameLayout>(android.R.id.inputArea)
        inputArea.updateLayoutParams<ViewGroup.LayoutParams> {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        }
        view.updateLayoutParams<ViewGroup.LayoutParams> {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        }
    }

    override fun onConfigureWindow(
        win: Window,
        isFullscreen: Boolean,
        isCandidatesOnly: Boolean,
    ) {
        win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    override fun onStartInput(
        attribute: EditorInfo,
        restarting: Boolean,
    ) {
        composingText = ""
        // 输入框获得焦点时就开始预热，比键盘真正弹出早几百毫秒到几秒；
        // 600MB 级流式模型首次建会话较慢，这段提前量决定「按住就能出字」。
        // post 到消息队列尾部：让 onCreateInputView / 键盘首帧绘制先完成，
        // 再启动 TTS / 翻译 / ASR 的模型 IO，避免换键盘时和视图构建抢资源。
        decorView.post { VoiceLifecycle.onKeyboardShown(this) }
        val isNullType = attribute.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_NULL
        postRimeJob {
            if (restarting) {
                // when input restarts in the same editor, clear previous composition
                clearComposition()
            }
            setNullInputType(isNullType)
        }
    }

    private val inlineSuggestions by prefs.general.inlineSuggestions

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest? {
        if (!inlineSuggestions || !inputDeviceManager.useVirtualKeyboard) return null
        val colors = themeScope?.colors ?: return null
        return InlineSuggestions.createRequest(this, colors)
    }

    @SuppressLint("NewApi")
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        if (!inputDeviceManager.useVirtualKeyboard) return false
        return inputView?.handleInlineSuggestions(response) == true
    }

    override fun onStartInputView(
        attribute: EditorInfo,
        restarting: Boolean,
    ) {
        // 预热统一在 onStartInput 里做（更早、已延后到首帧后），这里不再重复触发。
        InputFeedbackManager.startInput()
        postRimeJob {
            updateRimeOption(this)
        }
        // 重入文本窗（从其他 App / OCR 页面回来、切到新输入框、键盘视图曾收起）时，
        // 重载一次输入视图：与用户手动「换一次键盘样式」走同一条 replaceInputViews，
        // 一并清掉 OcrCard / AutoTranslateBar 残留接管与失效的 InputConnection，
        // 修复「候选不能上屏」。同一输入框内打字导致的 restarting 不重建，避免卡顿。
        val scope = themeScope
        val reentered = !restarting || inputViewWasHidden
        inputViewWasHidden = false
        if (reentered) {
            OcrCard.deactivate()
            AutoTranslateBar.detach()
            if (scope != null) replaceInputViews(scope)
        }
        val (useVirtualKeyboard, useCandidatesView) =
            inputDeviceManager.evaluateOnStartInputView(attribute, this)
        if (useVirtualKeyboard) {
            inputView?.startInput(attribute, restarting)
        }
        if (useCandidatesView) {
            if (currentInputConnection?.monitorCursorAnchor() != true) {
                if (!decorLocationUpdated) {
                    updateDecorLocation()
                }
                // anchor CandidatesView to bottom-left corner in case InputConnection does not
                // support monitoring CursorAnchorInfo
                candidatesView?.updateCursorAnchor(contentSize)
            }
        }
        // 全屏拍照识字「上屏」：Activity 已经 finish，键盘回来时把挂起的文字提交出去。
        OcrCaptureBridge.takePending()?.let { text ->
            android.os.Handler(android.os.Looper.getMainLooper()).post { commitText(text) }
        }
        // 全屏拍照识字「识别完回键盘出卡片」：Activity 识别成功后已 finish，
        // 键盘回来时把挂起的识别文字显示成 v146 那种可编辑深灰确认卡片。
        // post 到下一帧，确保 inputView.startInput 与窗口挂载都已完成。
        OcrCaptureBridge.takePendingCard()?.let { text ->
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                inputView?.showOcrCard(text)
                    ?: Timber.w("ocr: showOcrCard skipped, inputView null")
            }
        }
        // 退出键盘不会关掉翻译开关；重开键盘时自动恢复翻译栏 1 处输入框，
        // 避免「栏没了但开关还开、打字被拦截却不进栏」的状态脱节。
        if (useVirtualKeyboard) restoreAutoTranslateBarIfEnabled()
    }

    /** 翻译开关仍开时恢复翻译栏；post 到 OCR 卡片处理之后，保证与 OCR 卡互斥。 */
    private fun restoreAutoTranslateBarIfEnabled() {
        if (!LocalVoiceSettings.isAutoTranslateEnabled(this)) return
        decorView.post {
            if (LocalVoiceSettings.isAutoTranslateEnabled(this) &&
                !AutoTranslateBar.isActive && !OcrCard.isActive
            ) {
                inputView?.showAutoTranslateBar("")
            }
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        Timber.d("onFinishInputView: finishingInput=$finishingInput")
        inputViewWasHidden = true
        VoiceLifecycle.onKeyboardHidden(this)
        decorLocationUpdated = false
        inputView?.dismissCandidateActionMenu()
        inputView?.hideAutoTranslateBar()
        candidatesView?.dismissCandidateActionMenu()
        inputDeviceManager.onFinishInputView()
        currentInputConnection?.apply {
            finishComposingText()
            monitorCursorAnchor(false)
        }
        composingText = ""
        postRimeJob {
            clearComposition()
        }
        InputFeedbackManager.finishInput()
    }

    /**
     * 当前输入法是否处于繁体输出状态，供本地语音「跟随输入法简/繁开关」档位读取。
     *
     * 旧实现只认 simplification / traditional 两种 option，且要求它们出现在当前方案的
     * switches 里。但预设的 luna_pinyin_simp 用的是 zh_simp、luna_pinyin_fluency 根本没有
     * switches，主题里的简/繁键还可能 toggle 任意名字的 option —— 于是恒返回 false，
     * 「跟随」档永远输出简体。判定顺序改为：
     *  1) 键盘简/繁键实际切换的 option（由 handleSwitchCharset 记录，最贴合用户看到的开关）；
     *  2) 当前方案**确实声明过**的常见简/繁 option；
     *  3) native status 的 isTraditional 兜底。
     * librime 对未定义 option 恒返回 false，所以第 2 步只采信声明过的开关，
     * 也不能写 `!isSimplified`（未定义时同样是 false，会把简体误判成繁体）。
     */
    val isTraditionalMode: Boolean
        get() = runCatching {
            if (!::rime.isInitialized) return@runCatching false
            val remembered = LocalVoiceSettings.charsetOption(this)
            val rememberedTraditionalWhenOn = LocalVoiceSettings.charsetTraditionalWhenOn(this)
            rime.run {
                if (remembered.isNotBlank()) {
                    val value = getRuntimeOption(remembered)
                    return@run if (rememberedTraditionalWhenOn) value else !value
                }
                val declared = schemaCached.switches
                    .flatMap { listOf(it.name) + it.options }
                    .filter { it.isNotBlank() }
                    .toSet()
                // option 名 → 该 option 为 true 时是否输出繁体
                val known = listOf(
                    "traditional" to true,
                    "zh_hant" to true,
                    "zh_hant_tw" to true,
                    "zh_hant_hk" to true,
                    "zh_trad" to true,
                    "hant" to true,
                    "s2t" to true,
                    "simplification" to false,
                    "zh_simp" to false,
                    "zh_hans" to false,
                    "simplified" to false,
                    "hans" to false,
                )
                for ((name, traditionalWhenOn) in known) {
                    if (name !in declared) continue
                    val value = getRuntimeOption(name)
                    return@run if (traditionalWhenOn) value else !value
                }
                statusCached.isTraditional
            }
        }.getOrDefault(false)

    /**
     * 语音/翻译结果上屏：说点啥 v4.6.0 把听写结果写入统一做了重试，这里对齐。
     * 输入法刚唤起或目标 App 切换输入框时 InputConnection 可能短暂为 null，
     * 直接 commit 会丢字；重试仍失败时把结果放进剪贴板，避免整句丢失。
     */
    private val voiceCommitHandler = Handler(Looper.getMainLooper())

    /** 流式中间结果是否正以 composing 形式留在目标输入框里。 */
    private var voiceComposingActive = false

    /** 本次语音会话已 commitText 落定的稳定前缀（流式稳定前缀上屏）。 */
    private var voiceCommittedPrefix = ""

    /** 第一段实体前缀写入前的光标绝对偏移；-1 = 未记录，用于按区间撤销已落定文字。 */
    private var voiceAnchorStart = -1

    /**
     * 语音热词：取光标前一段文字作为上下文提示（全程本地，仅 Binder 调用，不读磁盘）。
     * 由 LocalVoiceController 在「上下文提示」开关打开时调用。
     */
    fun voiceContextText(): String = runCatching {
        currentInputConnection?.getTextBeforeCursor(120, 0)?.toString().orEmpty()
    }.getOrDefault("")

    /**
     * 流式语音边说边出字。稳定前缀模式下 [tail] 只是「可改尾部」：
     * 连续数帧不变的前缀用 [commitDelta] 增量 commitText 落定，不再整句反复擦写。
     * 不复用 Rime 的 composingText 字段，避免和拼音 preedit 互相覆盖。
     *
     * @return 是否真的写进了输入框。失败时调用方必须回滚 stabilizer，否则两边状态失步。
     */
    fun updateVoiceComposing(tail: String, commitDelta: String = ""): Boolean {
        val ic = currentInputConnection ?: return false
        val previousPrefix = voiceCommittedPrefix
        return runCatching {
            ic.beginBatchEdit()
            try {
                if (commitDelta.isNotEmpty()) {
                    // commitText 会替换当前 composing 区，先把上一帧的尾部清空，
                    // 否则待落定前缀会插进旧 tail 里造成重复。普通帧只做一次 setComposingText。
                    if (voiceComposingActive) ic.setComposingText("", 1)
                    // 记录会话锚点：第一段实体文字写入前的光标绝对偏移。之后即便用户移动
                    // 光标，取消 / 定稿也能按这个区间精确撤销，而不是只比对光标前文字。
                    if (voiceAnchorStart < 0 || voiceCommittedPrefix.isEmpty()) {
                        voiceAnchorStart = runCatching {
                            ic.getExtractedText(ExtractedTextRequest(), 0)?.selectionStart ?: -1
                        }.getOrDefault(-1)
                    }
                    ic.commitText(commitDelta, 1)
                    voiceCommittedPrefix += commitDelta
                }
                ic.setComposingText(tail, 1)
            } finally {
                ic.endBatchEdit()
            }
            voiceComposingActive = tail.isNotEmpty()
            true
        }.onFailure {
            Timber.w(it, "voice composing update failed")
            // 本帧可能已经把 commitDelta 写成实体文字，内部状态必须回到帧前；
            // 上层同步回滚 stabilizer，下一帧会重新按 LSP 落定，不会永久缺字。
            val delta = voiceCommittedPrefix.removePrefix(previousPrefix)
            if (delta.isNotEmpty()) {
                runCatching {
                    val before = ic.getTextBeforeCursor(delta.length, 0)?.toString().orEmpty()
                    if (before == delta) ic.deleteSurroundingText(delta.length, 0)
                }
            }
            voiceCommittedPrefix = previousPrefix
            if (voiceCommittedPrefix.isEmpty()) voiceAnchorStart = -1
        }.getOrDefault(false)
    }

    /**
     * 撤销已落定的实体前缀。优先按会话锚点定位区间并核对内容，用户中途移动光标也能删；
     * 锚点取不到或区间内容已被改动时退回「光标前正好是前缀」的保守判定，绝不误删用户文字。
     */
    private fun removeCommittedPrefix(ic: android.view.inputmethod.InputConnection, prefix: String) {
        if (prefix.isEmpty()) {
            voiceAnchorStart = -1
            return
        }
        val start = voiceAnchorStart
        if (start >= 0) {
            val full = runCatching { ic.getExtractedText(ExtractedTextRequest(), 0)?.text }
                .getOrNull()
            val end = start + prefix.length
            if (full != null && end <= full.length &&
                full.subSequence(start, end).toString() == prefix
            ) {
                runCatching {
                    ic.setSelection(end, end)
                    ic.deleteSurroundingText(prefix.length, 0)
                }.onFailure { Timber.w(it, "voice committed prefix remove failed") }
                voiceAnchorStart = -1
                return
            }
        }
        val before = runCatching { ic.getTextBeforeCursor(prefix.length, 0)?.toString().orEmpty() }
            .getOrDefault("")
        if (before == prefix) ic.deleteSurroundingText(prefix.length, 0)
        voiceAnchorStart = -1
    }

    /** 取消 / 识别失败时撤销尚未确认的中间文字，不在文本框里留半句话。 */
    fun cancelVoiceComposing() {
        val hadComposing = voiceComposingActive
        val prefix = voiceCommittedPrefix
        if (!hadComposing && prefix.isEmpty()) {
            voiceAnchorStart = -1
            return
        }
        voiceComposingActive = false
        voiceCommittedPrefix = ""
        runCatching {
            val ic = currentInputConnection
            if (ic != null) {
                ic.beginBatchEdit()
                try {
                    if (hadComposing) ic.setComposingText("", 1)
                    // 已落定的前缀是实体文字，取消时也要撤掉。
                    removeCommittedPrefix(ic, prefix)
                } finally {
                    ic.endBatchEdit()
                }
            } else {
                voiceAnchorStart = -1
            }
        }.onFailure {
            Timber.w(it, "voice composing cancel failed")
            voiceAnchorStart = -1
        }
    }

    fun commitVoiceText(
        text: String,
        onFailed: ((String) -> Unit)? = null,
    ) {
        val prefix = voiceCommittedPrefix
        fun attempt(remaining: Int) {
            val ok = runCatching {
                val ic = currentInputConnection
                if (ic == null) {
                    false
                } else if (prefix.isEmpty()) {
                    // 普通模式（或稳定化被禁用）：commitText 会替换整句 composing。
                    // 语音结果自带「语音输入后翻译」选项，不再触发「输入后自动翻译」。
                    commitText(text, autoTranslate = false)
                    true
                } else {
                    // 稳定前缀模式：前缀已是实体文字，只把 composing 尾部换成最终尾部并收尾，
                    // 不能再用 commitText 写整句，否则前缀会重复一遍。
                    val mismatch = !text.startsWith(prefix)
                    val tail = if (mismatch) text else text.substring(prefix.length)
                    ic.beginBatchEdit()
                    if (voiceComposingActive) ic.setComposingText("", 1)
                    if (mismatch) {
                        // 引擎罕见地回改了已落定前缀：按会话锚点删掉整段旧前缀，
                        // 再写完整最终结果。用户中途动过光标也能删掉。
                        removeCommittedPrefix(ic, prefix)
                    } else {
                        voiceAnchorStart = -1
                    }
                    ic.setComposingText(tail, 1)
                    ic.finishComposingText()
                    ic.endBatchEdit()
                    voiceComposingActive = false
                    voiceCommittedPrefix = ""
                    composingText = ""
                    lastCommittedText = text
                    true
                }
            }.onFailure { Timber.w(it, "voice commit failed") }.getOrDefault(false)
            if (ok) return
            // 稳定模式的写操作不是幂等的，重试会重复插入尾部；一次失败就直接走剪贴板兜底。
            if (remaining > 0 && prefix.isEmpty()) {
                voiceCommitHandler.postDelayed({ attempt(remaining - 1) }, 80L)
            } else {
                // 不能在撤销之前清状态：实体前缀 + composing 半句还留在输入框里，
                // 提前清会让 cancelVoiceComposing() 直接 return，污染下一次输入。
                cancelVoiceComposing()
                runCatching {
                    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .setPrimaryClip(ClipData.newPlainText("语音识别结果", text))
                }
                onFailed?.invoke("上屏失败，结果已复制到剪贴板")
            }
        }
        attempt(3)
    }

    fun commitText(text: String, autoTranslate: Boolean = true) {
        // 卡片激活且**真正可见**时，文字改道进卡片、不发给 App；「上屏」那一刻由 OcrCard 置
        // bypass 放行。若卡片已不可见却仍是「激活」态（残留），说明状态卡住了，清掉接管并
        // 正常放行——否则会吞掉所有上屏（打字、常用语、剪贴板、翻译全走这里）。
        if (OcrCard.isActive && !OcrCard.bypass) {
            if (OcrCard.isActuallyVisible) {
                OcrCard.append(text)
                return
            }
            OcrCard.deactivate()
        }

        val ic = currentInputConnection ?: return

        // 翻译模式（仿搜狗）：键盘上屏的原文不进目标输入框，而是进翻译栏；
        // 译文由 AutoTranslateBar 实时直接写入目标输入框。自动开关刚打开时，
        // 由第一个含中/英文字的上屏触发进入翻译栏。
        if (autoTranslate && !OcrCard.isActive &&
            (AutoTranslateBar.isActive ||
                (LocalVoiceSettings.isAutoTranslateEnabled(this) && hasTranslatableLetters(text)))
        ) {
            // 开关仍开但翻译栏尚未恢复（退出键盘时 detach 清空过 service/视图）：
            // 先重新绑定并弹出翻译栏；若仍无法就绪，绝不吞字，落到下面正常上屏。
            if (!AutoTranslateBar.isActive) {
                inputView?.showAutoTranslateBar("")
            }
            if (AutoTranslateBar.isActive) {
                // 组合编码显示在翻译栏 1 处，不在目标输入框 2 处产生 composing / 上屏原文。
                composingText = ""
                lastCommittedText = text
                voiceComposingActive = false
                voiceCommittedPrefix = ""
                voiceAnchorStart = -1
                AutoTranslateBar.onSourceCommitted(text)
                return
            }
        }

        // when composing text equals commit content, finish composing text as-is
        if (composingText.isNotEmpty() && composingText == text) {
            ic.finishComposingText()
        } else {
            ic.commitText(text, 1)
        }
        lastCommittedText = text
        composingText = ""
        // 最终结果已经替换掉流式中间文字，会话收尾时不要再撤销它。
        voiceComposingActive = false
        voiceCommittedPrefix = ""
        voiceAnchorStart = -1
        InputFeedbackManager.textCommitSpeak(text)
        ContextCandidateReranker.onCommitted(text)
    }

    // ---------------------------------------------------------------- 输入后自动翻译

    private fun hasTranslatableLetters(text: String): Boolean {
        if (text.isBlank() || text.length > 500) return false
        return text.any {
            it in '\u4e00'..'\u9fff' || it in '\u3400'..'\u4dbf' ||
                it in 'a'..'z' || it in 'A'..'Z'
        }
    }

    /** 快捷工具「输入翻译」手动入口：打开翻译栏，之后在栏里打字即实时翻译上屏。 */
    fun startAutoTranslateMode() {
        if (!OfflineTranslator.isAvailable()) {
            toast("当前设备不支持离线翻译（需 Android 9+ / arm64）", Toast.LENGTH_SHORT)
            return
        }
        val view = inputView
        if (view == null) {
            toast("输入视图未就绪", Toast.LENGTH_SHORT)
            return
        }
        if (AutoTranslateBar.isActive) {
            toast("已在翻译栏，请直接输入", Toast.LENGTH_SHORT)
            return
        }
        LocalVoiceSettings.setAutoTranslateEnabled(this, true)
        view.showAutoTranslateBar("")
        toast("请在翻译栏输入，译文将直接上屏", Toast.LENGTH_SHORT)
    }

    /**
     * Constructs a meta state integer flag which can be used for setting the `metaState` field when sending a KeyEvent
     * to the input connection. If this method is called without a meta modifier set to true, the default value `0` is
     * returned.
     *
     * @param ctrl Set to true to enable the CTRL meta modifier. Defaults to false.
     * @param alt Set to true to enable the ALT meta modifier. Defaults to false.
     * @param shift Set to true to enable the SHIFT meta modifier. Defaults to false.
     *
     * @return An integer containing all meta flags passed and formatted for use in a [KeyEvent].
     */
    fun meta(
        alt: Boolean = false,
        ctrl: Boolean = false,
        shift: Boolean = false,
        meta: Boolean = false,
        sym: Boolean = false,
    ): Int {
        var metaState = 0
        if (alt) metaState = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        if (ctrl) metaState = metaState or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (shift) metaState = metaState or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        if (meta) metaState = metaState or KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
        if (sym) metaState = metaState or KeyEvent.META_SYM_ON
        return metaState
    }

    private fun sendDownKeyEvent(
        eventTime: Long,
        keyEventCode: Int,
        metaState: Int = 0,
    ): Boolean {
        val ic = currentInputConnection ?: return false
        return ic.sendKeyEvent(
            KeyEvent(
                eventTime,
                eventTime,
                KeyEvent.ACTION_DOWN,
                keyEventCode,
                0,
                metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
                InputDevice.SOURCE_KEYBOARD,
            ),
        )
    }

    private fun sendUpKeyEvent(
        eventTime: Long,
        keyEventCode: Int,
        metaState: Int = 0,
    ): Boolean {
        val ic = currentInputConnection ?: return false
        return ic.sendKeyEvent(
            KeyEvent(
                eventTime,
                SystemClock.uptimeMillis(),
                KeyEvent.ACTION_UP,
                keyEventCode,
                0,
                metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
                InputDevice.SOURCE_KEYBOARD,
            ),
        )
    }

    /**
     * Same as [InputMethodService.sendDownUpKeyEvents] but also allows to set meta state.
     *
     * @param keyEventCode The key code to send, use a key code defined in Android's [KeyEvent].
     * @param metaState Flags indicating which meta keys are currently pressed.
     *
     * @return True on success, false if an error occurred or the input connection is invalid.
     */
    fun sendDownUpKeyEvent(
        keyEventCode: Int,
        metaState: Int = meta(),
    ): Boolean {
        val eventTime = SystemClock.uptimeMillis()
        if (metaState and KeyEvent.META_ALT_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_ALT_LEFT)
        }
        if (metaState and KeyEvent.META_CTRL_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_CTRL_LEFT)
        }
        if (metaState and KeyEvent.META_SHIFT_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_SHIFT_LEFT)
        }
        if (metaState and KeyEvent.META_META_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_META_LEFT)
        }
        if (metaState and KeyEvent.META_SYM_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_SYM)
        }
        sendDownKeyEvent(eventTime, keyEventCode, metaState)
        sendUpKeyEvent(eventTime, keyEventCode, metaState)
        if (metaState and KeyEvent.META_SYM_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_SYM)
        }
        if (metaState and KeyEvent.META_META_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_META_LEFT)
        }
        if (metaState and KeyEvent.META_SHIFT_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_SHIFT_LEFT)
        }
        if (metaState and KeyEvent.META_CTRL_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_CTRL_LEFT)
        }
        if (metaState and KeyEvent.META_ALT_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_ALT_LEFT)
        }
        return true
    }

    private fun forwardKeyEvent(event: KeyEvent): Boolean {
        val keyVal = KeyValue.fromKeyEvent(event)
        if (keyVal.value != RimeKeyMapping.RimeKey_VoidSymbol) {
            val modifiers = KeyModifiers.fromKeyEvent(event)
            postRimeJob {
                processKey(keyVal, modifiers, isVirtual = false)
            }
            return true
        }
        Timber.d("Skipped KeyEvent: $event")
        return false
    }

    override fun onKeyDown(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        if (inputDeviceManager.evaluateOnKeyDown(event, this)) {
            decorLocationUpdated = false
            forceShowSelf()
        }
        return forwardKeyEvent(event) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean = forwardKeyEvent(event) || super.onKeyUp(keyCode, event)

    // Added in API level 14, deprecated in 29
    // it's needed because editors still use it even on API 36
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onViewClicked(focusChanged: Boolean) {
        super.onViewClicked(focusChanged)
        inputDeviceManager.evaluateOnViewClicked(this)
    }

    @RequiresApi(34)
    override fun onUpdateEditorToolType(toolType: Int) {
        super.onUpdateEditorToolType(toolType)
        inputDeviceManager.evaluateOnUpdateEditorToolType(toolType, this)
    }

    fun switchToPrevIme() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                switchToPreviousInputMethod()
            } else {
                @Suppress("DEPRECATION")
                inputMethodManager.switchToLastInputMethod(window.window!!.attributes.token)
            }
        } catch (e: Exception) {
            Timber.e(e, "Unable to switch to the previous IME.")
            inputMethodManager.showInputMethodPicker()
        }
    }

    fun switchToNextIme() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                switchToNextInputMethod(false)
            } else {
                @Suppress("DEPRECATION")
                inputMethodManager.switchToNextInputMethod(window.window!!.attributes.token, false)
            }
        } catch (e: Exception) {
            Timber.e(e, "Unable to switch to the next IME.")
            inputMethodManager.showInputMethodPicker()
        }
    }

    fun shareText(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val ic = currentInputConnection ?: return false
            val cs = ic.getSelectedText(0)
            if (cs == null) ic.performContextMenuAction(android.R.id.selectAll)
            return ic.performContextMenuAction(android.R.id.shareText)
        }
        return false
    }

    /** 編輯操作 */
    fun hookKeyboard(
        code: Int,
        mask: Int,
    ): Boolean {
        val ic = currentInputConnection ?: return false
        // 没按下 Ctrl 键
        if (mask != KeyEvent.META_CTRL_ON) {
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (prefs.keyboard.hookCtrlZY.getValue()) {
                when (code) {
                    KeyEvent.KEYCODE_Y -> return ic.performContextMenuAction(android.R.id.redo)
                    KeyEvent.KEYCODE_Z -> return ic.performContextMenuAction(android.R.id.undo)
                }
            }
        }

        when (code) {
            KeyEvent.KEYCODE_A -> {
                // 全选
                return if (prefs.keyboard.hookCtrlA.getValue()) {
                    ic.performContextMenuAction(android.R.id.selectAll)
                } else {
                    false
                }
            }

            KeyEvent.KEYCODE_X -> {
                // 剪切
                if (prefs.keyboard.hookCtrlCV.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et != null) {
                        if (et.selectionStart != et.selectionEnd) return ic.performContextMenuAction(android.R.id.cut)
                    }
                }
                Timber.w("hookKeyboard cut fail")
                return false
            }

            KeyEvent.KEYCODE_C -> {
                // 复制
                if (prefs.keyboard.hookCtrlCV.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et != null) {
                        if (et.selectionStart != et.selectionEnd) {
                            ic.performContextMenuAction(android.R.id.copy).also { result ->
                                if (result) {
                                    clearTextSelection()
                                }
                                return result
                            }
                        }
                    }
                }
                Timber.w("hookKeyboard copy fail")
                return false
            }

            KeyEvent.KEYCODE_V -> {
                // 粘贴
                if (prefs.keyboard.hookCtrlCV.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et == null) {
                        Timber.d("hookKeyboard paste, et == null, try commitText")
                        val clipboardText = clipboardManager.primaryClip?.getItemAt(0)?.coerceToText(this)
                        if (ic.commitText(clipboardText, 1)) {
                            return true
                        }
                    } else if (ic.performContextMenuAction(android.R.id.paste)) {
                        return true
                    }
                    Timber.w("hookKeyboard paste fail")
                }
                return false
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (prefs.keyboard.hookCtrlLR.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et != null) {
                        val moveTo = et.text.findSectionFrom(et.startOffset + et.selectionEnd)
                        ic.setSelection(moveTo, moveTo)
                        return true
                    }
                }
            }

            KeyEvent.KEYCODE_DPAD_LEFT ->
                if (prefs.keyboard.hookCtrlLR.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et != null) {
                        val moveTo = et.text.findSectionFrom(et.startOffset + et.selectionStart, true)
                        ic.setSelection(moveTo, moveTo)
                        return true
                    }
                }
        }
        return false
    }

    fun clearTextSelection() {
        val ic = currentInputConnection ?: return
        val etr = ExtractedTextRequest().apply { token = 0 }
        val et = currentInputConnection.getExtractedText(etr, 0)
        et?.let {
            if (it.selectionStart != it.selectionEnd) {
                ic.setSelection(it.selectionEnd, it.selectionEnd)
            }
        }
    }

    internal fun updateComposingText(text: String) {
        // 翻译栏激活时，拼音 / 五笔编码显示在翻译栏 1 处，目标输入框 2 处只保留译文。
        if (AutoTranslateBar.isActive) {
            AutoTranslateBar.onComposingText(text)
            composingText = text
            return
        }
        val ic = currentInputConnection ?: return
        ic.beginBatchEdit()
        if (composingText.isNotEmpty() || text.isNotEmpty()) {
            if (!ic.getSelectedText(0).isNullOrEmpty()) {
                ic.deleteSurroundingText(1, 0)
            }
            ic.setComposingText(text, 1)
            if (text.isEmpty()) {
                ic.finishComposingText()
            }
        }
        composingText = text
        ic.endBatchEdit()
    }

    fun getActiveText(type: Int): String {
        val rimeComposition = rime.run { compositionCached }
        val selected = currentInputConnection?.getSelectedText(0)?.toString()
        val commitPreview = rimeComposition.commitTextPreview
        val preedit = rimeComposition.preedit ?: ""
        val beforeCursor = getTextAroundCursor(1024, before = true) ?: ""
        val afterCursor = getTextAroundCursor(before = false) ?: ""
        val lastCommitted = lastCommittedText

        return sequenceOf(
            when (type) {
                2 -> preedit
                3 -> selected
                4 -> beforeCursor
                1 -> lastCommitted
                else -> null
            },
            commitPreview,
            selected,
            lastCommitted,
            beforeCursor,
            afterCursor,
        )
            .firstOrNull { it?.isNotEmpty() == true } ?: ""
    }

    private fun getTextAroundCursor(
        initialStep: Int = 1024,
        before: Boolean,
    ): String? {
        val ic = currentInputConnection ?: return null
        var step = initialStep
        while (true) {
            val text = (if (before) ic.getTextBeforeCursor(step, 0) else ic.getTextAfterCursor(step, 0)) ?: return ""
            if (text.length < step) return text.toString()
            step *= 2
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    private var showingDialog: Dialog? = null

    fun showDialog(dialog: Dialog) {
        showingDialog?.dismiss()
        dialog.window?.also {
            it.attributes.apply {
                token = decorView.windowToken
                type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
            }
            it.addFlags(
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            )
            it.setDimAmount(styledFloat(android.R.attr.backgroundDimAmount))
        }
        dialog.setOnDismissListener {
            showingDialog = null
        }
        dialog.show()
        showingDialog = dialog
    }
}

/**
 * A virtual Return carrying shift, control, alt, or meta is a key chord and is
 * forwarded with the modifier keys. Caps Lock or Num Lock alone is not.
 */
internal fun KeyModifiers.isReturnChord(): Boolean = shift || ctrl || alt || meta
