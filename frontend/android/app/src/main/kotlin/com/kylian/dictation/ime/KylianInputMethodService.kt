package com.kylian.dictation.ime

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.text.InputType
import android.view.ContextThemeWrapper
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import com.kylian.dictation.KylianApp
import com.kylian.dictation.R
import com.kylian.dictation.api.ApiException
import com.kylian.dictation.api.DictationMode
import com.kylian.dictation.api.UnreachableException
import com.kylian.dictation.local.NativeParakeet
import com.kylian.dictation.session.Delivery
import com.kylian.dictation.session.DictationState
import com.kylian.dictation.session.Failure
import com.kylian.dictation.session.TextJoiner
import com.kylian.dictation.session.TextTarget
import com.kylian.dictation.ui.MainActivity
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Kylian's voice keyboard. Being an input method is what lets it type into any app with only the
 * microphone permission: no accessibility service and no drawing over other apps.
 *
 * Switching to it starts a dictation, and finishing one switches back to the previous keyboard.
 */
class KylianInputMethodService : InputMethodService(), VoicePanel.Actions, TextTarget {
    private val app get() = application as KylianApp
    private val dictation get() = app.dictation
    private val scope = MainScope()
    private val panelContext = MutableStateFlow(PanelContext())
    private var panel: VoicePanel? = null
    private var startWhenShown = false

    override var focus: Any? = null
        private set
    override var keepsHistory = true
        private set

    override fun onCreate() {
        super.onCreate()
        startWhenShown = !app.preferences.keyboardSelected
        app.preferences.keyboardSelected = true
        dictation.target = this
        scope.launch {
            combine(dictation.state, panelContext, dictation.preview, ::Triple).collect { (state, context, preview) ->
                panel?.render(state, context, preview)
            }
        }
        scope.launch { dictation.state.collectLatest(::onStateChanged) }
        scope.launch {
            dictation.meter.collect { if (dictation.state.value is DictationState.Listening) panel?.showMeter(it) }
        }
    }

    override fun onDestroy() {
        dictation.stopListening()
        dictation.acknowledge()
        if (dictation.target === this) dictation.target = null
        app.preferences.keyboardSelected = false
        scope.cancel()
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        val created = VoicePanel(ContextThemeWrapper(this, R.style.Theme_Kylian_Panel), this)
        panel = created
        created.render(dictation.state.value, panelContext.value, dictation.preview.value)
        return created.view
    }

    override fun onConfigureWindow(window: Window, isFullscreen: Boolean, isCandidatesOnly: Boolean) {
        super.onConfigureWindow(window, isFullscreen, isCandidatesOnly)
        // Dark navigation icons on the light panel, and the other way round.
        val light = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (resources.configuration.isNightModeActive) 0 else light, light)
    }

    override fun onEvaluateFullscreenMode() = false

    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // Even for a restart: that is how browsers report moving to another field on the page.
        focus = Any()
        keepsHistory = attribute.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING == 0
        dictation.fieldChanged()
        val password = attribute.isPassword()
        val insideKylian = attribute.packageName == packageName
        panelContext.update { it.copy(passwordField = password, insideKylian = insideKylian) }
        if (password) dictation.stopListening()
    }

    override fun onFinishInput() {
        focus = null
        super.onFinishInput()
    }

    override fun onStartInputView(info: EditorInfo, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        val onDevice = app.isOnDevice
        if (onDevice) app.modelManager.refreshInstalled()
        val cpuSupported = !onDevice || NativeParakeet.isCpuSupported()
        val ready = app.isReadyToDictate
        // On this phone, a model or a saved address is enough to offer AI Compose. The computer is not
        // contacted before the user picks it, because plain dictation must not depend on a network.
        val composeOnDevice = app.canCompose
        panelContext.update {
            it.copy(
                onDevice = onDevice,
                ready = ready,
                cpuSupported = cpuSupported,
                serverReachable = if (onDevice) true else it.serverReachable,
                composeAvailable = if (onDevice) composeOnDevice else it.composeAvailable && !it.onDevice,
                mode = if (onDevice && !composeOnDevice) DictationMode.STANDARD else it.mode,
            )
        }
        if (onDevice && ready) {
            // Overlap the ~0.6 s native model load with microphone startup and the first words.
            app.parakeetEngine.warmUp()
        }
        val switchedHere = startWhenShown
        startWhenShown = false
        val unsent = (dictation.state.value as? DictationState.Failed)?.canRetry == true
        if (switchedHere && !unsent && app.preferences.settings.value.startOnSwitch) startDictation()
        if (!onDevice && !restarting) checkServer()
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        dictation.stopListening()
        // Never stay behind as the everyday keyboard once the user has moved on. A dictation that is
        // still being transcribed or written leaves when it is delivered.
        val state = dictation.state.value
        if (state !is DictationState.Transcribing && state !is DictationState.Composing) leaveKeyboard()
    }

    private fun startDictation() {
        val context = panelContext.value
        if (context.passwordField || !context.ready) return
        dictation.start(context.mode, app.preferences.settings.value.dictation)
    }

    private fun checkServer() {
        val context = panelContext.value
        if (context.onDevice || !context.ready) return
        scope.launch {
            val health = try {
                app.api.health()
            } catch (_: UnreachableException) {
                null
            } catch (_: ApiException) {
                null
            }
            panelContext.update {
                if (it.onDevice) return@update it
                val canCompose = health?.canCompose ?: false
                it.copy(
                    serverReachable = health != null,
                    composeAvailable = canCompose,
                    mode = if (canCompose) it.mode else DictationMode.STANDARD,
                )
            }
        }
    }

    /** Starts over with every new state, so anything the user does cuts a notice short. */
    private suspend fun onStateChanged(state: DictationState) {
        when (state) {
            is DictationState.Delivered -> {
                if (state.composeProblem != null || state.delivery == Delivery.COPIED) {
                    // The panel says it, because Android drops the toasts of an app that may not notify.
                    if (isInputViewShown) delay(NOTICE_MS) else toast(state)
                }
                dictation.acknowledge()
                leaveKeyboard()
            }
            is DictationState.Failed -> if (!isInputViewShown) leaveKeyboard()
            else -> Unit
        }
    }

    private fun toast(state: DictationState.Delivered) =
        Toast.makeText(app, state.message(resources), Toast.LENGTH_LONG).show()

    private fun leaveKeyboard(): Boolean = switchToPreviousInputMethod()

    override fun insert(text: String): Boolean {
        val connection = currentInputConnection ?: return false
        if (currentInputEditorInfo.isPassword()) return false
        val inputType = currentInputEditorInfo.inputType
        val singleLine = inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_CLASS_TEXT &&
            inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE == 0
        val before = connection.getTextBeforeCursor(1, 0)
        val joined = TextJoiner.join(
            before,
            text,
            connection.getTextAfterCursor(1, 0),
            multiLine = !singleLine,
        )
        if (!connection.commitText(joined, 1)) return false
        // Reading back also waits until the app has handled the insertion, before the keyboard changes.
        return TextJoiner.wasInserted(joined, before, connection.getTextBeforeCursor(READ_BACK_LENGTH, 0))
    }

    override fun onMain() {
        when (val state = dictation.state.value) {
            is DictationState.Listening -> dictation.finish()
            is DictationState.Transcribing -> dictation.retry()
            is DictationState.Composing -> dictation.useSpokenWords()
            is DictationState.Failed -> when {
                state.failure == Failure.ModelMissing && !panelContext.value.ready -> onOpenApp()
                state.failure == Failure.MicrophonePermission &&
                    checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED -> onOpenApp()
                state.canRetry -> dictation.retry()
                else -> startDictation()
            }
            DictationState.Idle, is DictationState.Delivered ->
                if (panelContext.value.ready) startDictation() else onOpenApp()
        }
    }

    override fun onLeave() {
        dictation.cancel()
        // With no other keyboard to go back to, simply close the panel.
        if (!leaveKeyboard()) requestHideSelf(0)
    }

    override fun onMode(mode: DictationMode) {
        panelContext.update { it.copy(mode = mode) }
        dictation.changeMode(mode)
    }

    override fun onBackspace() = sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)

    override fun onSpace() {
        currentInputConnection?.commitText(" ", 1)
    }

    override fun onEnter() = sendKeyChar('\n')

    override fun onOpenApp() {
        startActivity(
            Intent(MainActivity.ACTION_SETUP, null, this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private fun EditorInfo.isPassword(): Boolean {
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT ->
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    private companion object {
        const val READ_BACK_LENGTH = 100
        const val NOTICE_MS = 2_500L
    }
}
