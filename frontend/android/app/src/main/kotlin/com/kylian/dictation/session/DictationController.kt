package com.kylian.dictation.session

import com.kylian.dictation.api.ApiException
import com.kylian.dictation.api.DeliveryOutcome
import com.kylian.dictation.api.DictationBackend
import com.kylian.dictation.api.DictationMode
import com.kylian.dictation.api.DictationRequest
import com.kylian.dictation.api.DictationResult
import com.kylian.dictation.api.UnreachableException
import com.kylian.dictation.api.UnsupportedException
import com.kylian.dictation.api.Writer
import com.kylian.dictation.audio.AudioCapture
import com.kylian.dictation.cleanup.LiveCleanup
import com.kylian.dictation.cleanup.Surroundings
import com.kylian.dictation.local.EngineException
import com.kylian.dictation.local.ModelNotReadyException
import com.kylian.dictation.audio.CaptureControl
import com.kylian.dictation.audio.CaptureError
import com.kylian.dictation.audio.CaptureException
import com.kylian.dictation.audio.CaptureListener
import com.kylian.dictation.audio.PcmBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext

/**
 * Runs one dictation at a time: record, transcribe, deliver. It outlives the keyboard panel, so
 * hiding the keyboard or switching away never loses words that were already spoken.
 *
 * What this phone transcribes goes through a [LiveCleanup] before it is typed.
 *
 * AI Compose has another step when this phone transcribes: a [Writer], on this phone or on the user's
 * computer, gets the text of the request and writes the result. Whatever goes wrong there, the user
 * still gets the words they said.
 *
 * Every function must be called on [scope]'s thread (the main thread in the app).
 */
class DictationController(
    private val scope: CoroutineScope,
    private val captureDispatcher: CoroutineDispatcher,
    private val capture: AudioCapture,
    private val connect: () -> DictationBackend,
    private val connectWriter: () -> Writer,
    private val startCleanup: () -> LiveCleanup,
    private val copyToClipboard: (String) -> Unit,
) {
    /** Trying again uses the [backend] chosen by then: the user may have switched to this phone. */
    private class Session(
        var backend: DictationBackend,
        var writer: Writer,
        @Volatile var request: DictationRequest,
    ) {
        /** Finds out what keeps [writer] from writing, or null. Only AI Compose on this phone asks. */
        var writerCheck: Deferred<ComposeProblem?>? = null

        /** Only for plain dictation that this phone transcribes. */
        var cleanup: LiveCleanup? = null

        /** What was in the field before anything was typed. */
        var surroundings: Surroundings? = null

        /** Can be from before the user was done. */
        var writing: Writing? = null

        /** Nothing was said since the latest preview. */
        var paused = false
        val spokenWordsWanted = CompletableDeferred<Unit>()

        /** Where the text will go. */
        var focus: Any? = null
            private set
        var keepHistory = true
            private set
        val audio = PcmBuffer()

        @Volatile var control = CaptureControl.CONTINUE
        var job: Job? = null

        fun aimAt(target: TextTarget?) {
            focus = target?.focus
            noteField(target)
        }

        /** A recording that touched a private field stays private, wherever it ends up. */
        fun noteField(target: TextTarget?) {
            keepHistory = keepHistory && target?.keepsHistory != false
        }
    }

    /** What is delivered instead of the transcript. From AI Compose, it can be the spoken words and the [problem]. */
    private class Composition(val text: String, val problem: ComposeProblem? = null)

    /** One attempt of a [Writer] at a request. */
    private class Writing(val spoken: String) {
        val textSoFar = MutableStateFlow("")
        lateinit var result: Deferred<Composition>
    }

    private val mutableState = MutableStateFlow<DictationState>(DictationState.Idle)
    private val mutableMeter = MutableStateFlow(Meter())
    private val mutablePreview = MutableStateFlow("")

    @Volatile private var session: Session? = null

    val state: StateFlow<DictationState> = mutableState.asStateFlow()
    val meter: StateFlow<Meter> = mutableMeter.asStateFlow()

    /** The text of the current dictation so far. Its last words can still change. */
    val preview: StateFlow<String> = mutablePreview.asStateFlow()

    var target: TextTarget? = null

    fun start(mode: DictationMode, settings: DictationSettings) {
        when (state.value) {
            is DictationState.Listening, is DictationState.Transcribing, is DictationState.Composing -> return
            else -> Unit
        }
        val request = DictationRequest(mode, settings.language)
        val next = Session(connect(), connectWriter(), request).also { it.aimAt(target) }
        session = next
        mutableMeter.value = Meter()
        mutablePreview.value = ""
        mutableState.value = DictationState.Listening(mode)
        // At once, and not when the keyboard has drawn itself: people start to talk as soon as they have tapped.
        next.job = scope.launch(start = CoroutineStart.UNDISPATCHED) { recordAndDeliver(next) }
        checkWriter(next)
        checkCleanup(next)
    }

    /** The user moved to another field while the panel is open. */
    fun fieldChanged() {
        if (state.value is DictationState.Listening) session?.noteField(target)
    }

    /** Takes effect for the whole recording, including what was already said. */
    fun changeMode(mode: DictationMode) {
        val listening = state.value as? DictationState.Listening ?: return
        val current = session ?: return
        current.request = current.request.copy(mode = mode)
        if (mode != DictationMode.AI_COMPOSE) stopWriting(current)
        mutableState.value = listening.copy(mode = mode)
        checkWriter(current)
        checkCleanup(current)
        workAhead(current, preview.value)
    }

    /** Stops recording and sends the text to the field that is focused now. */
    fun finish() {
        val current = session ?: return
        if (state.value !is DictationState.Listening) return
        current.aimAt(target)
        endRecording(current, CaptureControl.FINISH)
    }

    /**
     * The panel went away, or the user moved to a field Kylian must not hear, without Done or
     * Cancel. The microphone stops at once: Kylian never records unseen. A brief switch past the
     * keyboard is dropped. Real speech is kept, but only for the field it was started in.
     */
    fun stopListening() {
        val current = session ?: return
        when {
            // Done was tapped a moment ago: skip the rest of the tail.
            state.value !is DictationState.Listening -> current.control = CaptureControl.ABORT
            current.audio.durationMs < ACCIDENTAL_MS -> cancel()
            else -> endRecording(current, CaptureControl.ABORT)
        }
    }

    /** The user would rather have their own words now, in the field that is focused now, than wait. */
    fun useSpokenWords() {
        val current = session ?: return
        if ((state.value as? DictationState.Composing)?.slow != true) return
        current.aimAt(target)
        current.spokenWordsWanted.complete(Unit)
    }

    /** Drops the dictation, including any upload in progress. */
    fun cancel() {
        val current = session
        session = null
        mutablePreview.value = ""
        mutableState.value = DictationState.Idle
        if (current == null) return
        fieldOf(current)?.takeBack()
        stopWriting(current)
        stopCleanup(current)
        current.control = CaptureControl.ABORT
        current.job?.cancel()
        current.writerCheck?.cancel()
        current.audio.close()
    }

    /** Sends the same recording again, to the field that is focused now. */
    fun retry() {
        val current = session ?: return
        val now = state.value
        val allowed = (now is DictationState.Failed && now.canRetry) || (now is DictationState.Transcribing && now.slow)
        if (!allowed || !current.audio.isClosed) return
        current.job?.cancel()
        current.backend = connect()
        current.writer = connectWriter()
        current.writerCheck?.cancel()
        current.writerCheck = null
        stopWriting(current)
        stopCleanup(current)
        fieldOf(current)?.takeBack()
        current.surroundings = null
        current.aimAt(target)
        mutableState.value = DictationState.Transcribing(current.request.mode)
        current.job = scope.launch { transcribeAndDeliver(current) { send(current) } }
        checkWriter(current)
        checkCleanup(current)
    }

    /** Clears a finished dictation. */
    fun acknowledge() {
        if (state.value is DictationState.Delivered) mutableState.value = DictationState.Idle
    }

    private fun endRecording(current: Session, control: CaptureControl) {
        current.control = control
        current.audio.markUserDone()
        // A recording that was cut off can still turn out to belong on the clipboard.
        val field = if (control == CaptureControl.FINISH) fieldOf(current) else null
        current.surroundings = field?.surroundings
        current.cleanup?.hurry(current.surroundings) { field?.type(it) }
        mutableState.value = DictationState.Transcribing(current.request.mode)
    }

    /** Asked while the user is still talking, so a writer that cannot write costs no time afterwards. */
    private fun checkWriter(current: Session) {
        if (current.request.mode != DictationMode.AI_COMPOSE || !current.backend.onThisPhone) return
        if (current.writerCheck != null) return
        current.writerCheck = scope.async {
            val problem = try {
                if (current.writer.canWrite()) null else ComposeProblem.NO_MODEL
            } catch (_: UnreachableException) {
                ComposeProblem.UNREACHABLE
            } catch (_: ApiException) {
                ComposeProblem.UNREACHABLE
            }
            if (session === current) {
                mutableState.update { if (it is DictationState.Listening) it.copy(composeProblem = problem) else it }
            }
            problem
        }
    }

    /** Started while the user is still talking, so the model has that time to load. */
    private fun checkCleanup(current: Session) {
        if (current.request.mode != DictationMode.STANDARD || !current.backend.onThisPhone) {
            stopCleanup(current)
        } else if (current.cleanup == null) {
            current.cleanup = startCleanup()
        }
    }

    private fun stopCleanup(current: Session) {
        current.cleanup?.stop()
        current.cleanup = null
    }

    private suspend fun send(current: Session) = current.backend.dictate(
        current.audio,
        onPreview = { text, paused ->
            if (session === current) {
                mutablePreview.value = text
                current.paused = paused
                workAhead(current, text)
            }
        },
    ) { current.request }

    /** Nobody sees any of it before they are done. */
    private fun workAhead(current: Session, spoken: String) {
        writeAhead(current, spoken)
        current.cleanup?.heard(spoken, current.paused)
    }

    /**
     * Most people stop talking a while before they tap Done. Writing starts in that pause, and starts over
     * if there was more to come.
     */
    private fun writeAhead(current: Session, spoken: String) {
        if (current.writing?.let { TextJoiner.sameWords(it.spoken, spoken) } == false) stopWriting(current)
        val wanted = current.paused && current.request.mode == DictationMode.AI_COMPOSE && current.backend.onThisPhone
        if (wanted && current.writing == null && current.writer.writesAhead) startWriting(current, spoken)
    }

    private fun startWriting(current: Session, spoken: String): Writing {
        stopWriting(current)
        return Writing(spoken).also {
            // Not a child of the dictation: a connection that is slow to close must not hold up the words.
            it.result = scope.async { write(current, it) }
            current.writing = it
        }
    }

    private fun stopWriting(current: Session) {
        current.writing?.result?.cancel()
        current.writing = null
    }

    /** The field where the text belongs, if it still has the focus. */
    private fun fieldOf(current: Session) = target?.takeIf { it.focus != null && it.focus === current.focus }

    private suspend fun recordAndDeliver(current: Session) = supervisorScope {
        val recorded = async(start = CoroutineStart.UNDISPATCHED) {
            try {
                withContext(captureDispatcher) {
                    capture.record(current.audio, listenerFor(current)) {
                        if (current.audio.durationMs >= MAX_RECORDING_MS) CaptureControl.ABORT else current.control
                    }
                }
            } finally {
                current.audio.close()
            }
        }
        // Uploading alongside the recording means only the transcription is left to wait for.
        val streamed = async { send(current) }
        select {
            recorded.onJoin {}
            streamed.onJoin {}
        }
        if (streamed.isCompleted && !streamed.isCancelled) {
            // The text can be ready before the tail of the recording is, and then the tail is not needed.
            current.control = CaptureControl.ABORT
            transcribeAndDeliver(current) { streamed.await() }
            return@supervisorScope
        }
        val peak = try {
            recorded.await()
        } catch (error: CaptureException) {
            streamed.cancel()
            fail(
                when (error.error) {
                    CaptureError.PERMISSION_MISSING -> Failure.MicrophonePermission
                    CaptureError.UNAVAILABLE -> Failure.MicrophoneUnavailable
                },
                canRetry = false,
            )
            return@supervisorScope
        }
        // Still listening means the length limit ended the recording, not the user.
        if (state.value is DictationState.Listening) endRecording(current, CaptureControl.ABORT)
        if (peak == 0) {
            streamed.cancel()
            fail(Failure.MicrophoneMuted, canRetry = false)
            return@supervisorScope
        }
        transcribeAndDeliver(current) { awaitOrResend(current, streamed) }
    }

    /** A connection that dropped while the user was speaking gets one complete resend. */
    private suspend fun awaitOrResend(current: Session, streamed: Deferred<DictationResult>): DictationResult = try {
        streamed.await()
    } catch (_: UnreachableException) {
        // Without a tap, a recording may go from a computer to this phone, but never to another computer.
        connect().let { if (it.onThisPhone) current.backend = it }
        checkWriter(current)
        checkCleanup(current)
        send(current)
    }

    private suspend fun transcribeAndDeliver(current: Session, transcribe: suspend () -> DictationResult) {
        val slowTimer = scope.launch {
            delay(SLOW_MS + current.audio.durationMs)
            mutableState.update { if (it is DictationState.Transcribing) it.copy(slow = true) else it }
        }
        val result = try {
            transcribe()
        } catch (_: ModelNotReadyException) {
            fail(Failure.ModelMissing, canRetry = true)
            return
        } catch (error: EngineException) {
            fail(Failure.Engine(error.message), canRetry = true)
            return
        } catch (error: ApiException) {
            if (error.code == "no_speech_detected") {
                fail(Failure.NoSpeech, canRetry = false)
            } else {
                fail(Failure.Server(error.message), canRetry = true)
            }
            return
        } catch (_: UnreachableException) {
            fail(Failure.Unreachable, canRetry = true)
            return
        } finally {
            slowTimer.cancel()
        }
        if (current.backend.onThisPhone && current.request.mode == DictationMode.AI_COMPOSE) {
            deliver(current, result, compose(current, result.finalText))
        } else if (result.composeFailed || result.finalText.isBlank()) {
            // Never insert the raw request instead: it is an instruction, not text the user wants.
            if (!current.keepHistory) forget(current, result)
            fail(Failure.ComposeFailed, canRetry = true)
        } else {
            // Typed right away where it is certain, because the last sentence can take a moment.
            val surroundings = current.surroundings ?: fieldOf(current)?.surroundings
            val text = current.cleanup?.finish(result.finalText, surroundings) { fieldOf(current)?.type(it) }
            deliver(current, result, text?.let(::Composition))
        }
    }

    /**
     * Types what the writer makes of [spoken] while it is being written. Waits for it, but not forever, and
     * not longer than the user wants to.
     */
    @OptIn(ExperimentalCoroutinesApi::class) // For mapLatest.
    private suspend fun compose(current: Session, spoken: String): Composition = coroutineScope {
        mutableState.value = DictationState.Composing()
        val writing = current.writing?.takeIf { TextJoiner.sameWords(it.spoken, spoken) && !it.hasFailed() }
            ?: startWriting(current, spoken)
        val typing = launch {
            writing.textSoFar.filter(String::isNotEmpty).collect { text ->
                mutableState.update { if (it is DictationState.Composing) it.copy(slow = false) else it }
                fieldOf(current)?.type(text)
            }
        }
        val slowTimer = launch {
            delay(COMPOSE_SLOW_MS)
            if (writing.textSoFar.value.isEmpty()) {
                mutableState.update { if (it is DictationState.Composing) it.copy(slow = true) else it }
            }
        }
        val stuck = async { writing.textSoFar.mapLatest { delay(COMPOSE_LIMIT_MS) }.first() }
        try {
            select {
                writing.result.onAwait { it }
                current.spokenWordsWanted.onAwait { Composition(spoken) }
                stuck.onAwait { Composition(spoken, ComposeProblem.TOO_SLOW) }
            }
        } finally {
            typing.cancel()
            slowTimer.cancel()
            stuck.cancel()
            stopWriting(current)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class) // For getCompleted.
    private fun Writing.hasFailed() = result.isCancelled || (result.isCompleted && result.getCompleted().problem != null)

    private suspend fun write(current: Session, writing: Writing): Composition {
        val spoken = writing.spoken
        current.writerCheck?.await()?.let { return Composition(spoken, it) }
        val problem = try {
            val text = current.writer.compose(spoken) { writing.textSoFar.value = it }.trim()
            if (text.isNotEmpty()) return Composition(text)
            ComposeProblem.FAILED
        } catch (_: UnsupportedException) {
            ComposeProblem.OUTDATED
        } catch (_: UnreachableException) {
            ComposeProblem.UNREACHABLE
        } catch (error: ApiException) {
            when (error.code) {
                "ai_engine_disabled", "ollama_unavailable", "rewrite_model_unavailable" -> ComposeProblem.NO_MODEL
                "rewrite_timeout" -> ComposeProblem.TOO_SLOW
                else -> ComposeProblem.FAILED
            }
        }
        return Composition(spoken, problem)
    }

    private suspend fun deliver(current: Session, result: DictationResult, composition: Composition? = null) {
        val text = composition?.text ?: result.finalText
        val delivery = if (fieldOf(current)?.insert(text) == true) {
            Delivery.INSERTED
        } else {
            copyToClipboard(text)
            Delivery.COPIED
        }
        stopWriting(current)
        stopCleanup(current)
        session = null
        mutablePreview.value = ""
        mutableState.value = DictationState.Delivered(delivery, composition?.problem)
        if (current.keepHistory) {
            val outcome = when (delivery) {
                Delivery.INSERTED -> DeliveryOutcome.INSERTED
                Delivery.COPIED -> DeliveryOutcome.COPIED_TO_CLIPBOARD
            }
            val written = text.takeIf { it != result.finalText }
            scope.launch { bookkeeping { current.backend.reportDelivery(result.id, outcome, written) } }
        } else {
            forget(current, result)
        }
    }

    private fun forget(current: Session, result: DictationResult) {
        scope.launch { bookkeeping { current.backend.deleteHistory(result.id) } }
    }

    /** The user already has the text or an explanation, so failures here stay quiet. */
    private suspend fun bookkeeping(update: suspend () -> Unit) {
        try {
            update()
        } catch (_: ApiException) {
        } catch (_: UnreachableException) {
        }
    }

    private fun listenerFor(current: Session) = object : CaptureListener {
        override fun onLive() {
            scope.launch {
                if (session === current) {
                    mutableState.update { if (it is DictationState.Listening) it.copy(live = true) else it }
                }
            }
        }

        override fun onLevel(level: Float) {
            if (session === current) mutableMeter.value = Meter(level, current.audio.durationMs)
        }
    }

    /** An attempt that was cancelled or replaced must not speak for the one that followed it. */
    private suspend fun fail(failure: Failure, canRetry: Boolean) {
        currentCoroutineContext().ensureActive()
        session?.let {
            stopWriting(it)
            stopCleanup(it)
            fieldOf(it)?.takeBack()
        }
        if (!canRetry) session = null
        mutableState.value = DictationState.Failed(failure, canRetry)
    }

    companion object {
        const val ACCIDENTAL_MS = 1_000L

        /** The backend refuses more than ten minutes, so stop just short and keep everything said. */
        const val MAX_RECORDING_MS = 595_000L
        const val SLOW_MS = 8_000L

        /** Long enough for a quick computer to finish, so the offer only shows when there is a real wait. */
        const val COMPOSE_SLOW_MS = 4_000L

        /** Without any new text. A model that is not loaded yet can take most of a minute to start. */
        const val COMPOSE_LIMIT_MS = 60_000L
    }
}
