package com.kylian.dictation.ime

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Resources
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.ImageButton
import android.widget.ScrollView
import android.widget.TextView
import com.kylian.dictation.R
import com.kylian.dictation.api.DictationMode
import com.kylian.dictation.session.ComposeProblem
import com.kylian.dictation.session.Delivery
import com.kylian.dictation.session.DictationState
import com.kylian.dictation.session.Failure
import com.kylian.dictation.session.Meter

/** What the panel shows besides the dictation itself. */
data class PanelContext(
    val mode: DictationMode = DictationMode.STANDARD,
    val composeAvailable: Boolean = false,
    val passwordField: Boolean = false,
    val onDevice: Boolean = true,
    val ready: Boolean = true,
    val cpuSupported: Boolean = true,
    val serverReachable: Boolean = true,
    /** The text field belongs to Kylian itself, so a button that opens Kylian would do nothing. */
    val insideKylian: Boolean = false,
)

/** Where the text went, and why it is not what AI Compose was asked for. */
fun DictationState.Delivered.message(resources: Resources): CharSequence {
    val copied = delivery == Delivery.COPIED
    if (composeProblem == null) return resources.getText(if (copied) R.string.panel_copied else R.string.panel_inserted)
    return resources.getString(
        if (copied) R.string.compose_copied_instead else R.string.compose_typed_instead,
        resources.getString(composeProblem.reason),
    )
}

private val ComposeProblem.reason: Int
    get() = when (this) {
        ComposeProblem.UNREACHABLE -> R.string.compose_unreachable
        ComposeProblem.OUTDATED -> R.string.compose_outdated
        ComposeProblem.NO_MODEL -> R.string.compose_no_model
        ComposeProblem.TOO_SLOW -> R.string.compose_too_slow
        ComposeProblem.FAILED -> R.string.compose_failed
    }

/** The keyboard-sized voice panel. It only draws state and reports taps. */
class VoicePanel(context: Context, private val actions: Actions) {
    interface Actions {
        fun onMain()
        fun onLeave()
        fun onMode(mode: DictationMode)
        fun onBackspace()
        fun onSpace()
        fun onEnter()
        fun onOpenApp()
    }

    @SuppressLint("InflateParams") // The input method framework supplies the parent.
    val view: View = LayoutInflater.from(context).inflate(R.layout.panel, null)
    private val waveform: WaveformView = view.findViewById(R.id.waveform)
    private val message: TextView = view.findViewById(R.id.message)
    private val preview: TextView = view.findViewById(R.id.preview)
    private val previewScroll: ScrollView = view.findViewById(R.id.preview_scroll)
    private val timer: TextView = view.findViewById(R.id.timer)
    private val main: ImageButton = view.findViewById(R.id.main)
    private val leave: ImageButton = view.findViewById(R.id.leave)
    private val dictationChip: TextView = view.findViewById(R.id.mode_dictation)
    private val composeChip: TextView = view.findViewById(R.id.mode_compose)
    private val settings: View = view.findViewById(R.id.settings)

    init {
        main.onTap(actions::onMain)
        leave.onTap(actions::onLeave)
        dictationChip.onTap { actions.onMode(DictationMode.STANDARD) }
        composeChip.onTap { actions.onMode(DictationMode.AI_COMPOSE) }
        view.findViewById<View>(R.id.space).onTap(actions::onSpace)
        view.findViewById<View>(R.id.enter).onTap(actions::onEnter)
        settings.onTap(actions::onOpenApp)
        repeatWhileHeld(view.findViewById(R.id.backspace), actions::onBackspace)
        // The newest words are the interesting ones.
        preview.addOnLayoutChangeListener { _, _, _, _, bottom, _, _, _, _ ->
            previewScroll.scrollTo(0, (bottom - previewScroll.height).coerceAtLeast(0))
        }
        view.setOnApplyWindowInsetsListener { panel, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            panel.setPadding(bars.left, panel.paddingTop, bars.right, bars.bottom)
            insets
        }
    }

    fun render(state: DictationState, context: PanelContext, text: String) {
        val resources = view.resources
        message.text = messageFor(state, context)
        // The words themselves show that Kylian is listening, but not that something needs a tap, or
        // that a request is going to be typed the way it is being said.
        val showText = text.isNotEmpty() && !context.passwordField && state.composeProblem() == null &&
            (state is DictationState.Listening || (state is DictationState.Transcribing && !state.slow))
        if (preview.text.toString() != text) preview.text = text
        previewScroll.visibility = if (showText) View.VISIBLE else View.INVISIBLE
        message.visibility = if (showText) View.INVISIBLE else View.VISIBLE
        settings.visibility = if (context.insideKylian) View.GONE else View.VISIBLE

        val unsent = state is DictationState.Failed && state.canRetry
        val busy = state is DictationState.Listening || state is DictationState.Transcribing ||
            state is DictationState.Composing || unsent
        leave.setImageResource(if (busy) R.drawable.ic_close else R.drawable.ic_keyboard)
        leave.contentDescription =
            resources.getText(if (busy) R.string.cancel_dictation else R.string.back_to_keyboard)

        val resend = unsent || (state is DictationState.Transcribing && state.slow)
        val (icon, label) = when {
            state is DictationState.Listening -> R.drawable.ic_check to R.string.finish_dictation
            state is DictationState.Composing -> R.drawable.ic_check to R.string.use_spoken_words
            resend -> R.drawable.ic_retry to R.string.send_again
            else -> R.drawable.ic_mic to R.string.start_dictation
        }
        main.setImageResource(icon)
        main.contentDescription = resources.getText(label)
        val waiting = (state is DictationState.Transcribing && !state.slow) ||
            (state is DictationState.Composing && !state.slow)
        main.isEnabled = !context.passwordField && !waiting
        main.alpha = if (main.isEnabled) 1f else 0.4f

        val mode = when (state) {
            is DictationState.Listening -> state.mode
            is DictationState.Transcribing -> state.mode
            is DictationState.Composing -> DictationMode.AI_COMPOSE
            else -> context.mode
        }
        dictationChip.isSelected = mode == DictationMode.STANDARD
        composeChip.isSelected = mode == DictationMode.AI_COMPOSE
        // A recording waiting to be sent again keeps the mode it was made with.
        val chips = if (context.composeAvailable && !unsent) View.VISIBLE else View.INVISIBLE
        dictationChip.visibility = chips
        composeChip.visibility = chips
        val fixed = state is DictationState.Transcribing || state is DictationState.Composing
        dictationChip.isEnabled = !fixed
        composeChip.isEnabled = !fixed

        waveform.style = when (state) {
            is DictationState.Listening -> WaveformView.Style.LEVELS
            is DictationState.Transcribing, is DictationState.Composing -> WaveformView.Style.PULSE
            else -> WaveformView.Style.QUIET
        }
        if (state !is DictationState.Listening) timer.text = ""
    }

    fun showMeter(meter: Meter) {
        waveform.push(meter.level)
        val seconds = meter.elapsedMs / 1_000
        val text = "%d:%02d".format(seconds / 60, seconds % 60)
        if (timer.text != text) timer.text = text
    }

    private fun messageFor(state: DictationState, context: PanelContext): CharSequence {
        val resources = view.resources
        val failure = (state as? DictationState.Failed)?.failure
        if (failure is Failure.Server) {
            return resources.getString(R.string.failure_server, failure.message.trimEnd('.'))
        }
        if (failure is Failure.Engine) {
            return resources.getString(R.string.failure_server, failure.message.trimEnd('.'))
        }
        state.composeProblem()?.let {
            return resources.getString(R.string.panel_compose_problem, resources.getString(it.reason))
        }
        if (state is DictationState.Delivered) return state.message(resources)
        return resources.getText(
            when (state) {
                DictationState.Idle -> when {
                    context.passwordField -> R.string.panel_password
                    context.onDevice && !context.cpuSupported -> R.string.panel_cpu_unsupported
                    !context.ready && context.onDevice -> R.string.panel_no_model
                    !context.ready -> R.string.panel_no_server
                    else -> R.string.panel_idle
                }
                is DictationState.Listening -> when {
                    !state.live -> R.string.panel_starting
                    !context.onDevice && !context.serverReachable -> R.string.panel_offline
                    state.mode == DictationMode.AI_COMPOSE -> R.string.panel_listening_compose
                    else -> R.string.panel_listening
                }
                is DictationState.Transcribing -> when {
                    state.slow -> R.string.panel_slow
                    state.mode == DictationMode.AI_COMPOSE -> R.string.panel_composing
                    else -> R.string.panel_transcribing
                }
                is DictationState.Composing ->
                    if (state.slow) R.string.panel_composing_slow else R.string.panel_composing
                is DictationState.Failed -> when (state.failure) {
                    Failure.MicrophonePermission -> R.string.failure_permission
                    Failure.MicrophoneUnavailable -> R.string.failure_microphone
                    Failure.MicrophoneMuted -> R.string.failure_muted
                    Failure.NoSpeech -> R.string.failure_no_speech
                    Failure.ModelMissing -> if (context.ready) R.string.failure_kept else R.string.failure_no_model
                    Failure.Unreachable, is Failure.Server, is Failure.Engine -> R.string.failure_unreachable
                    Failure.ComposeFailed -> R.string.failure_compose
                }
            },
        )
    }

    /** What will keep the recording in progress from becoming more than the words as spoken. */
    private fun DictationState.composeProblem(): ComposeProblem? =
        (this as? DictationState.Listening)?.takeIf { it.mode == DictationMode.AI_COMPOSE }?.composeProblem

    private fun View.onTap(action: () -> Unit) = setOnClickListener {
        it.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        action()
    }

    @SuppressLint("ClickableViewAccessibility") // Taps go through performClick; holding only repeats them.
    private fun repeatWhileHeld(button: View, action: () -> Unit) {
        button.onTap(action)
        val repeat = object : Runnable {
            override fun run() {
                action()
                button.postDelayed(this, REPEAT_MS)
            }
        }
        button.setOnLongClickListener {
            button.post(repeat)
            true
        }
        button.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                button.removeCallbacks(repeat)
            }
            false
        }
    }

    private companion object {
        const val REPEAT_MS = 60L
    }
}
