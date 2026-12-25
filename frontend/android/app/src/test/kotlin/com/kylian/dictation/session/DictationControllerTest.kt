package com.kylian.dictation.session

import com.kylian.dictation.api.ApiException
import com.kylian.dictation.api.DeliveryOutcome
import com.kylian.dictation.api.DictationBackend
import com.kylian.dictation.api.DictationMode
import com.kylian.dictation.api.DictationRequest
import com.kylian.dictation.api.DictationResult
import com.kylian.dictation.api.Health
import com.kylian.dictation.api.UnreachableException
import com.kylian.dictation.audio.AudioCapture
import com.kylian.dictation.audio.AudioFormat
import com.kylian.dictation.audio.CaptureControl
import com.kylian.dictation.audio.CaptureListener
import com.kylian.dictation.audio.PcmBuffer
import com.kylian.dictation.local.EngineException
import com.kylian.dictation.local.ModelNotReadyException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DictationControllerTest {
    private val settings = DictationSettings("default", null)

    private class FakeTarget(override var focus: Any?, var accepts: Boolean = true) : TextTarget {
        override var keepsHistory = true
        val inserted = mutableListOf<String>()
        override fun insert(text: String) = accepts.also { if (it) inserted += text }
    }

    private class FakeBackend(override val onThisPhone: Boolean = false) : DictationBackend {
        val answers = ArrayDeque<suspend () -> DictationResult>()
        val requests = mutableListOf<DictationRequest>()
        val delivered = mutableListOf<Pair<String, DeliveryOutcome>>()
        val deleted = mutableListOf<String>()
        var attempts = 0
        var cancelled = 0

        override suspend fun health() = Health(emptyMap())
        /** Set to answer as soon as the user is done, without the rest of the recording. */
        var answersEarly = false
        var showPreview: (String) -> Unit = {}

        override suspend fun dictate(
            audio: PcmBuffer,
            onPreview: (String) -> Unit,
            request: () -> DictationRequest,
        ): DictationResult {
            attempts++
            showPreview = onPreview
            try {
                if (answersEarly) audio.userDone.await() else while (!audio.isClosed) delay(10)
                requests += request()
                return answers.removeFirst()()
            } catch (error: kotlinx.coroutines.CancellationException) {
                cancelled++
                throw error
            }
        }
        override suspend fun reportDelivery(id: String, outcome: DeliveryOutcome) { delivered += id to outcome }
        override suspend fun deleteHistory(id: String) { deleted += id }
    }

    /** Hands over [spokenMs] of audio at once, then waits for the controller to stop it. */
    private class FakeCapture(var spokenMs: Long = 3_000, var peak: Int = 9_000) : AudioCapture {
        @Volatile var stopped = false

        /** Keeps recording after Done until told to stop at once, like a very long tail. */
        var endlessTail = false
        override fun record(buffer: PcmBuffer, listener: CaptureListener, control: () -> CaptureControl): Int {
            val bytes = (spokenMs * AudioFormat.BYTES_PER_SECOND / 1_000).toInt()
            buffer.append(ByteArray(bytes), bytes)
            listener.onLive()
            while (control() == CaptureControl.CONTINUE) Thread.sleep(1)
            while (endlessTail && control() != CaptureControl.ABORT) Thread.sleep(1)
            stopped = true
            return peak
        }
    }

    private fun result(text: String, composeFailed: Boolean = false) = DictationResult("job", text, composeFailed)

    private inner class Fixture(scope: TestScope) {
        val backend = FakeBackend()
        var connected = backend
        val capture = FakeCapture()
        val clipboard = mutableListOf<String>()
        val target = FakeTarget(Any())
        val controller = DictationController(scope.backgroundScope, Dispatchers.IO, capture, { connected }, clipboard::add)
            .also { it.target = target }
        val state get() = controller.state.value

        fun listen(mode: DictationMode = DictationMode.STANDARD) = controller.start(mode, settings)
    }

    private fun dictationTest(body: suspend TestScope.(Fixture) -> Unit) = runTest { body(Fixture(this)) }

    /** Recording runs on a real thread, so poll for it while driving the virtual clock. */
    private fun TestScope.eventually(description: String, condition: () -> Boolean) {
        repeat(2_000) {
            runCurrent()
            if (condition()) return
            advanceTimeBy(10)
            Thread.sleep(1)
        }
        throw AssertionError("Never happened: $description")
    }

    private fun TestScope.untilLive(fixture: Fixture) =
        eventually("microphone goes live") { (fixture.state as? DictationState.Listening)?.live == true }

    @Test
    fun insertsWhatWasSaidAndReportsIt() = dictationTest { f ->
        f.backend.answers += { result("Hello there.") }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) && f.backend.delivered.isNotEmpty() }
        assertEquals(listOf("Hello there."), f.target.inserted)
        assertEquals(listOf("job" to DeliveryOutcome.INSERTED), f.backend.delivered)
        assertEquals(1, f.backend.attempts)
        assertTrue(f.clipboard.isEmpty())
    }

    @Test
    fun deliversWithoutWaitingForTheTailOfTheRecording() = dictationTest { f ->
        f.backend.answersEarly = true
        f.backend.answers += { result("Already there.") }
        f.capture.endlessTail = true
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) }
        assertEquals(listOf("Already there."), f.target.inserted)
        eventually("the microphone stops") { f.capture.stopped }
    }

    @Test
    fun showsTheTextSoFarOnlyWhileItsDictationIsRunning() = dictationTest { f ->
        f.backend.answers += { result("Hello there.") }
        f.listen()
        untilLive(f)
        f.backend.showPreview("Hello")
        assertEquals("Hello", f.controller.preview.value)
        f.controller.finish()
        assertEquals("Hello", f.controller.preview.value)
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals("", f.controller.preview.value)

        f.controller.acknowledge()
        f.listen()
        untilLive(f)
        val cancelled = f.backend.showPreview
        cancelled("Never mind")
        f.controller.cancel()
        assertEquals("", f.controller.preview.value)
        cancelled("Too late")
        assertEquals("", f.controller.preview.value)
    }

    @Test
    fun neverTypesIntoADifferentFieldThanTheOneDictatedFor() = dictationTest { f ->
        val answer = CompletableDeferred<DictationResult>()
        f.backend.answers += { answer.await() }
        f.listen()
        untilLive(f)
        f.controller.finish()
        f.target.focus = Any()
        answer.complete(result("Private words."))
        eventually("clipboard fallback") { f.state == DictationState.Delivered(Delivery.COPIED) }
        assertTrue(f.target.inserted.isEmpty())
        assertEquals(listOf("Private words."), f.clipboard)
    }

    @Test
    fun resendsTheWholeRecordingWhenTheConnectionDropsMidSentence() = dictationTest { f ->
        f.backend.answers += { throw UnreachableException() }
        f.backend.answers += { result("Still here.") }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals(listOf("Still here."), f.target.inserted)
        assertEquals(2, f.backend.attempts)
    }

    @Test
    fun keepsTheRecordingForRetryWhenTheServerIsGone() = dictationTest { f ->
        repeat(2) { f.backend.answers += { throw UnreachableException() } }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("failure") { f.state == DictationState.Failed(Failure.Unreachable, canRetry = true) }
        f.backend.answers += { result("Finally.") }
        f.controller.retry()
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals(listOf("Finally."), f.target.inserted)
    }

    @Test
    fun retryUsesTheBackendChosenSince() = dictationTest { f ->
        repeat(2) { f.backend.answers += { throw UnreachableException() } }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("failure") { f.state == DictationState.Failed(Failure.Unreachable, canRetry = true) }
        val computer = f.backend.attempts
        f.connected = FakeBackend().also { it.answers += { result("Stayed on the phone.") } }
        f.controller.retry()
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals(listOf("Stayed on the phone."), f.target.inserted)
        assertEquals("Nothing more goes to the computer", computer, f.backend.attempts)
    }

    @Test
    fun anAutomaticResendFollowsASwitchToThePhone() = dictationTest { f ->
        val connection = CompletableDeferred<DictationResult>()
        f.backend.answers += { connection.await() }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("upload") { f.backend.requests.isNotEmpty() }
        f.connected = FakeBackend(onThisPhone = true).also { it.answers += { result("Stayed on the phone.") } }
        connection.completeExceptionally(UnreachableException())
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals(listOf("Stayed on the phone."), f.target.inserted)
        assertEquals(1, f.backend.attempts)
    }

    @Test
    fun anAutomaticResendNeverGoesToAnotherComputer() = dictationTest { f ->
        val connection = CompletableDeferred<DictationResult>()
        f.backend.answers += { connection.await() }
        f.backend.answers += { result("Same computer.") }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("upload") { f.backend.requests.isNotEmpty() }
        val other = FakeBackend()
        f.connected = other
        connection.completeExceptionally(UnreachableException())
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals(listOf("Same computer."), f.target.inserted)
        assertEquals(0, other.attempts)
    }

    @Test
    fun keepsTheRecordingWhileTheModelIsDownloaded() = dictationTest { f ->
        repeat(2) { f.backend.answers += { throw UnreachableException() } }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("failure") { f.state is DictationState.Failed }
        f.connected = FakeBackend().also {
            it.answers += { throw ModelNotReadyException() }
            it.answers += { result("Worth the wait.") }
        }
        f.controller.retry()
        eventually("model missing") { f.state == DictationState.Failed(Failure.ModelMissing, canRetry = true) }
        f.controller.retry()
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals(listOf("Worth the wait."), f.target.inserted)
    }

    @Test
    fun offersAResendWhenAnAnswerNeverComes() = dictationTest { f ->
        f.backend.answers += { awaitCancellation() }
        f.backend.answers += { result("Second try.") }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("slow notice") { (f.state as? DictationState.Transcribing)?.slow == true }
        f.controller.retry()
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals(listOf("Second try."), f.target.inserted)
        assertEquals(1, f.backend.cancelled)
    }

    @Test
    fun cancelStopsTheMicrophoneAndTheUpload() = dictationTest { f ->
        f.listen()
        untilLive(f)
        f.controller.cancel()
        eventually("everything stops") { f.capture.stopped && f.backend.cancelled == 1 }
        assertEquals(DictationState.Idle, f.state)
        assertTrue(f.target.inserted.isEmpty() && f.clipboard.isEmpty())
    }

    @Test
    fun hidingThePanelStopsTheMicrophoneButKeepsRealSpeech() = dictationTest { f ->
        f.backend.answers += { result("Do not lose me.") }
        f.listen()
        untilLive(f)
        f.controller.stopListening()
        f.controller.target = null
        eventually("clipboard fallback") { f.state == DictationState.Delivered(Delivery.COPIED) }
        assertTrue(f.capture.stopped)
        assertEquals(listOf("Do not lose me."), f.clipboard)
    }

    @Test
    fun anAutomaticStopNeverFollowsTheUserToANewField() = dictationTest { f ->
        f.backend.answers += { result("Meant for the first field.") }
        f.listen()
        untilLive(f)
        // Tapping a password field: focus moves first, then the keyboard stops listening.
        f.target.focus = Any()
        f.controller.stopListening()
        eventually("clipboard fallback") { f.state == DictationState.Delivered(Delivery.COPIED) }
        assertTrue(f.target.inserted.isEmpty())
    }

    @Test
    fun switchingToComposeWhileSpeakingAppliesToTheWholeRecording() = dictationTest { f ->
        f.backend.answers += { result("- milk") }
        f.listen()
        untilLive(f)
        f.controller.changeMode(DictationMode.AI_COMPOSE)
        assertEquals(DictationState.Listening(DictationMode.AI_COMPOSE, live = true), f.state)
        f.controller.finish()
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals(DictationMode.AI_COMPOSE, f.backend.requests.single().mode)
    }

    @Test
    fun switchingPastTheKeyboardSendsNothing() = dictationTest { f ->
        f.capture.spokenMs = 400
        f.listen()
        untilLive(f)
        f.controller.stopListening()
        eventually("upload dropped") { f.backend.cancelled == 1 }
        assertEquals(DictationState.Idle, f.state)
    }

    @Test
    fun neverInsertsASpokenInstructionWhenComposeFails() = dictationTest { f ->
        f.backend.answers += { result("", composeFailed = true) }
        f.listen(DictationMode.AI_COMPOSE)
        untilLive(f)
        f.controller.finish()
        eventually("failure") { f.state == DictationState.Failed(Failure.ComposeFailed, canRetry = true) }
        assertTrue(f.target.inserted.isEmpty() && f.clipboard.isEmpty())
    }

    @Test
    fun leavesNoHistoryForFieldsThatAskNotToBeRemembered() = dictationTest { f ->
        f.backend.answers += { result("Secret.") }
        f.listen()
        untilLive(f)
        // Passing through a private field is enough.
        f.target.keepsHistory = false
        f.controller.fieldChanged()
        f.target.keepsHistory = true
        f.controller.finish()
        eventually("history removed") { f.backend.deleted == listOf("job") }
        assertTrue(f.backend.delivered.isEmpty())

        f.target.keepsHistory = false
        f.backend.answers += { result("", composeFailed = true) }
        f.listen(DictationMode.AI_COMPOSE)
        untilLive(f)
        f.controller.finish()
        eventually("failed request removed too") { f.backend.deleted.size == 2 }
    }

    @Test
    fun explainsAMutedMicrophoneInsteadOfSendingSilence() = dictationTest { f ->
        f.capture.peak = 0
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("failure") { f.state == DictationState.Failed(Failure.MicrophoneMuted, canRetry = false) }
        eventually("upload dropped") { f.backend.cancelled == 1 }
    }

    @Test
    fun stopsBeforeTheBackendsLengthLimitAndKeepsEverything() = dictationTest { f ->
        f.capture.spokenMs = DictationController.MAX_RECORDING_MS
        f.backend.answers += { result("Ten minutes later.") }
        f.listen()
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals(listOf("Ten minutes later."), f.target.inserted)
    }

    @Test
    fun serverErrorsCanBeRetriedButSilenceCannot() = dictationTest { f ->
        f.backend.answers += { throw ApiException("transcription_failed", "Transcription failed") }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("failure") { f.state is DictationState.Failed }
        assertTrue((f.state as DictationState.Failed).canRetry)

        f.controller.cancel()
        f.backend.answers += { throw ApiException("no_speech_detected", "No speech") }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("failure") { f.state is DictationState.Failed }
        assertFalse((f.state as DictationState.Failed).canRetry)
    }

    @Test
    fun onDeviceErrorsDistinguishMissingModelFromRetryableEngineFailures() = dictationTest { f ->
        f.backend.answers += { throw ModelNotReadyException() }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("model missing") { f.state == DictationState.Failed(Failure.ModelMissing, canRetry = true) }
        f.controller.cancel()

        f.backend.answers += { throw EngineException("Couldn’t load the speech model") }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("engine failure") {
            f.state == DictationState.Failed(Failure.Engine("Couldn’t load the speech model"), canRetry = true)
        }
    }
}
