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
import com.kylian.dictation.cleanup.Surroundings
import com.kylian.dictation.local.NativeParakeet
import com.kylian.dictation.session.Delivery
import com.kylian.dictation.session.DictationState
import com.kylian.dictation.session.Failure
import com.kylian.dictation.session.Field
import com.kylian.dictation.session.FieldTyper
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

    /** The user is back while Android had paused Kylian in the middle of the last dictation. */
    private var startAfterLast = false

    override var focus: Any? = null
        private set
    private var typer: FieldTyper? = null
    override var keepsHistory = true
        private set

    override fun onCreate() {
        super.onCreate()
        startWhenShown = !app.preferences.keyboardSelected
        // The panel shows up a moment from now, and only then Kylian starts to listen.
        if (startWhenShown && app.preferences.settings.value.startOnSwitch) app.microphone.prepare()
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
        app.microphone.discard()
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
        // Even for a restart: that is how browsers report moving to another field on the page. But apps
        // also restart the field that Kylian is typing in, such as when a Send button appears.
        if (!restarting || typer?.isInPlace() != true) {
            focus = Any()
            typer = null
        }
        keepsHistory = attribute.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING == 0
        dictation.fieldChanged()
        val password = attribute.isPassword()
        val insideKylian = attribute.packageName == packageName
        panelContext.update { it.copy(passwordField = password, insideKylian = insideKylian) }
        if (password) dictation.stopListening()
    }

    override fun onFinishInput() {
        focus = null
        typer = null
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
            // Overlap the ~0.3 s native model load with microphone startup and the first words.
            app.parakeetEngine.warmUp()
        }
        val switchedHere = startWhenShown
        startWhenShown = false
        val unsent = (dictation.state.value as? DictationState.Failed)?.canRetry == true
        if (switchedHere && !unsent && app.preferences.settings.value.startOnSwitch) {
            if (dictation.state.value.isUnfinished) startAfterLast = true else startDictation()
        }
        if (!onDevice && !restarting) checkServer()
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        dictation.stopListening()
        // Never stay behind as the everyday keyboard once the user has moved on. A dictation that is
        // still being transcribed or written leaves when it is delivered.
        startAfterLast = false
        app.microphone.discard()
        if (!dictation.state.value.isUnfinished) leaveKeyboard()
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
            is DictationState.Delivered -> if (startAfterLast && isInputViewShown) {
                startAfterLast = false
                toast(state)
                dictation.acknowledge()
                startDictation()
            } else {
                if (state.composeProblem != null || state.delivery == Delivery.COPIED) {
                    // The panel says it, because Android drops the toasts of an app that may not notify.
                    if (isInputViewShown) delay(NOTICE_MS) else toast(state)
                }
                dictation.acknowledge()
                leaveKeyboard()
            }
            is DictationState.Failed -> {
                startAfterLast = false
                if (!isInputViewShown) leaveKeyboard()
            }
            else -> Unit
        }
    }

    private fun toast(state: DictationState.Delivered) =
        Toast.makeText(app, state.message(resources), Toast.LENGTH_LONG).show()

    private fun leaveKeyboard(): Boolean = switchToPreviousInputMethod()

    override val surroundings: Surroundings
        get() = Surroundings(
            before = currentInputConnection?.getTextBeforeCursor(SENTENCE_LENGTH, 0),
            wantsCapitals = currentInputEditorInfo.inputType and CAPITAL_FLAGS != 0,
        )

    override fun type(text: String) {
        typer()?.type(text)
    }

    override suspend fun insert(text: String): Boolean {
        val typer = typer() ?: return false
        try {
            // An app that starts the field anew because of this text, such as for a Send button, does not
            // answer until it is done with that.
            repeat(RESTART_CHECKS) {
                if (typer.finish(text)) return true
                delay(RESTART_CHECK_MS)
                // The user has moved to another field.
                if (this.typer !== typer) return false
            }
            return typer.finish(text)
        } finally {
            if (this.typer === typer) this.typer = null
        }
    }

    override fun takeBack() {
        typer?.takeBack()
        typer = null
    }

    private fun typer(): FieldTyper? {
        if (currentInputConnection == null || currentInputEditorInfo.isPassword()) return null
        return typer ?: FieldTyper(CurrentField()).also { typer = it }
    }

    /** Asks for the connection every time, because the app replaces it when it restarts the field. */
    private inner class CurrentField : Field {
        override val multiLine: Boolean
            get() {
                val inputType = currentInputEditorInfo.inputType
                return inputType and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT ||
                    inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
            }
        override val hasSelection get() = !currentInputConnection?.getSelectedText(0).isNullOrEmpty()

        override fun before(length: Int): CharSequence? = currentInputConnection?.getTextBeforeCursor(length, 0)
        override fun after(length: Int): CharSequence? = currentInputConnection?.getTextAfterCursor(length, 0)

        override fun type(text: String, remove: Int): Boolean {
            val connection = currentInputConnection ?: return false
            connection.beginBatchEdit()
            try {
                return (remove == 0 || connection.deleteSurroundingText(remove, 0)) &&
                    (text.isEmpty() || connection.commitText(text, 1))
            } finally {
                connection.endBatchEdit()
            }
        }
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
        const val NOTICE_MS = 2_500L

        /** Enough to see how the text in front of the cursor ends. */
        const val SENTENCE_LENGTH = 100
        const val CAPITAL_FLAGS = InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_CAP_WORDS or
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        const val RESTART_CHECKS = 5
        const val RESTART_CHECK_MS = 60L
    }
}
