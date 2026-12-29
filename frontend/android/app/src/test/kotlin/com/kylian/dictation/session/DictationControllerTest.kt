package com.kylian.dictation.session

import com.kylian.dictation.api.ApiException
import com.kylian.dictation.api.DeliveryOutcome
import com.kylian.dictation.api.DictationBackend
import com.kylian.dictation.api.DictationMode
import com.kylian.dictation.api.DictationRequest
import com.kylian.dictation.api.DictationResult
import com.kylian.dictation.api.Health
import com.kylian.dictation.api.UnreachableException
import com.kylian.dictation.api.UnsupportedException
import com.kylian.dictation.api.Writer
import com.kylian.dictation.audio.AudioCapture
import com.kylian.dictation.audio.AudioFormat
import com.kylian.dictation.audio.CaptureControl
import com.kylian.dictation.audio.CaptureListener
import com.kylian.dictation.audio.PcmBuffer
import com.kylian.dictation.cleanup.CleanupModel
import com.kylian.dictation.cleanup.LiveCleanup
import com.kylian.dictation.cleanup.Surroundings
import com.kylian.dictation.cleanup.Tone
import com.kylian.dictation.local.EngineException
import com.kylian.dictation.local.ModelNotReadyException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DictationControllerTest {
    private val settings = DictationSettings(null)

    private class FakeTarget(override var focus: Any?, var accepts: Boolean = true) : TextTarget {
        override var keepsHistory = true
        override var surroundings = Surroundings(null)
        val inserted = mutableListOf<String>()

        /** What is in the field before the text is finished. */
        var typed = ""
        override fun type(text: String) { typed = text }
        override suspend fun insert(text: String) = accepts.also {
            if (it) inserted += text
            typed = ""
        }
        override fun takeBack() { typed = "" }
    }

    private class FakeBackend(override val onThisPhone: Boolean = false) : DictationBackend {
        val answers = ArrayDeque<suspend () -> DictationResult>()
        val requests = mutableListOf<DictationRequest>()
        val delivered = mutableListOf<Pair<String, DeliveryOutcome>>()
        val written = mutableListOf<String?>()
        val deleted = mutableListOf<String>()
        var attempts = 0
        var cancelled = 0

        override suspend fun health() = Health(emptyMap())
        /** Set to answer as soon as the user is done, without the rest of the recording. */
        var answersEarly = false
        var showPreview: (text: String, paused: Boolean) -> Unit = { _, _ -> }

        override suspend fun dictate(
            audio: PcmBuffer,
            onPreview: (text: String, paused: Boolean) -> Unit,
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
        override suspend fun reportDelivery(id: String, outcome: DeliveryOutcome, written: String?) {
            delivered += id to outcome
            this.written += written
        }
        override suspend fun deleteHistory(id: String) { deleted += id }
    }

    private class FakeWriter : Writer {
        var ready: suspend () -> Boolean = { true }
        var answer: suspend () -> String = { throw AssertionError("nothing to write") }
        val requests = mutableListOf<String>()
        var checks = 0
        var cancelled = 0
        override var writesAhead = false
        var showText: (String) -> Unit = {}

        override suspend fun canWrite(): Boolean {
            checks++
            return ready()
        }

        override suspend fun compose(request: String, onText: (String) -> Unit): String {
            requests += request
            showText = onText
            try {
                return answer()
            } catch (error: kotlinx.coroutines.CancellationException) {
                cancelled++
                throw error
            }
        }
    }

    private class FakeCleaner(var answer: suspend (String) -> String) : CleanupModel {
        override val writesAhead = true
        val passages = mutableListOf<String>()
        var prepared = 0
        var cancelled = 0

        override suspend fun prepareCleanup() { prepared++ }
        override suspend fun cleanUp(passage: String): String {
            passages += passage
            try {
                return answer(passage)
            } catch (error: kotlinx.coroutines.CancellationException) {
                cancelled++
                throw error
            }
        }
    }

    /** Hands over [spokenMs] of audio at once, then waits for the controller to stop it. */
    private class FakeCapture(var spokenMs: Long = 3_000, var peak: Int = 9_000) : AudioCapture {
        @Volatile var started = false
        @Volatile var stopped = false

        /** Keeps recording after Done until told to stop at once, like a very long tail. */
        var endlessTail = false
        override fun record(buffer: PcmBuffer, listener: CaptureListener, control: () -> CaptureControl): Int {
            started = true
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
        val writer = FakeWriter()
        val capture = FakeCapture()
        val clipboard = mutableListOf<String>()
        var cleaner: FakeCleaner? = null
        val target = FakeTarget(Any())
        val controller =
            DictationController(
                scope.backgroundScope, Dispatchers.IO, capture, { connected }, { writer },
                { LiveCleanup(scope.backgroundScope, Tone.FORMAL, capitals = true, removesFillers = cleaner != null, cleaner) { emptyList() } },
                clipboard::add,
            ).also { it.target = target }
        val state get() = controller.state.value

        fun listen(mode: DictationMode = DictationMode.STANDARD) = controller.start(mode, settings)

        /** From here on this phone transcribes, and hears [SPOKEN]. */
        fun usePhone() = FakeBackend(onThisPhone = true).also { phone ->
            phone.answers += { result(SPOKEN) }
            connected = phone
        }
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
    fun listensAndLoadsWhileTheKeyboardIsStillDrawingItself() = dictationTest { f ->
        val cleaner = FakeCleaner { it }.also { f.cleaner = it }
        f.usePhone()
        f.listen()
        // Nothing has run on the main thread since.
        assertEquals(1, cleaner.prepared)
        repeat(2_000) { if (!f.capture.started) Thread.sleep(1) }
        assertTrue(f.capture.started)
        f.controller.cancel()
    }

    @Test
    fun cleansUpWhatThisPhoneTranscribed() = dictationTest { f ->
        val cleaner = FakeCleaner { "Let's go on Sunday." }.also { f.cleaner = it }
        val phone = FakeBackend(onThisPhone = true).also { f.connected = it }
        phone.answers += { result("Let's go on Saturday. Actually, Sunday works better.") }
        f.listen()
        untilLive(f)
        phone.showPreview("Let's go on Saturday. Actually, Sunday works better.", true)
        runCurrent()
        assertEquals("Done in the pause", 1, cleaner.passages.size)
        assertEquals("", f.target.typed)
        f.controller.finish()
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) && phone.delivered.isNotEmpty() }
        assertEquals(listOf("Let's go on Sunday."), f.target.inserted)
        assertEquals("History gets both", listOf<String?>("Let's go on Sunday."), phone.written)
        assertEquals(1, cleaner.passages.size)
    }

    @Test
    fun goesOnWithTheSentenceInTheField() = dictationTest { f ->
        val phone = FakeBackend(onThisPhone = true).also { f.connected = it }
        phone.answers += { result("Because the bus is late.") }
        f.target.surroundings = Surroundings("I'll be there at six ")
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals(listOf("because the bus is late."), f.target.inserted)
    }

    @Test
    fun aLongDictationAppearsAtTheTapAndDisappearsWhenItFails() = dictationTest { f ->
        val start = "This is the first sentence of a long dictation. This is the second sentence of it."
        val text = "$start And here is the third one of them. The last words are still being heard."
        f.cleaner = FakeCleaner { it }
        val phone = FakeBackend(onThisPhone = true).also { f.connected = it }
        val heard = CompletableDeferred<DictationResult>()
        phone.answers += { heard.await() }
        phone.answers += { result(text) }
        f.listen()
        untilLive(f)
        phone.showPreview(text, false)
        runCurrent()
        f.controller.finish()
        assertEquals(start, f.target.typed)
        heard.completeExceptionally(EngineException("Out of memory"))
        eventually("failure") { f.state is DictationState.Failed }
        assertEquals("", f.target.typed)
        f.controller.retry()
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals(listOf(text), f.target.inserted)
    }

    @Test
    fun leavesWhatAComputerTranscribedAlone() = dictationTest { f ->
        val cleaner = FakeCleaner { "Something else entirely." }.also { f.cleaner = it }
        f.backend.answers += { result("Um, hello there, Sam.") }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals(listOf("Um, hello there, Sam."), f.target.inserted)
        assertEquals(0, cleaner.prepared)
    }

    @Test
    fun aiComposeTakesOverFromTheCleanup() = dictationTest { f ->
        val cleaner = FakeCleaner { awaitCancellation() }.also { f.cleaner = it }
        val phone = f.usePhone()
        f.writer.answer = { "Hey Sam, I'm running late." }
        f.listen()
        untilLive(f)
        phone.showPreview(SPOKEN, true)
        runCurrent()
        f.controller.changeMode(DictationMode.AI_COMPOSE)
        runCurrent()
        assertEquals("The model can only do one thing at a time", 1, cleaner.cancelled)
        f.controller.finish()
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals(listOf("Hey Sam, I'm running late."), f.target.inserted)
    }

    @Test
    fun cancellingTakesBackWhatWasCleanedUpSoFar() = dictationTest { f ->
        val first = "This is the first sentence, and it is long enough to stand on its own."
        val second = "This is the, this is my second one, which takes the model a lot longer to clean up."
        val cleaner = FakeCleaner { if (it == second) awaitCancellation() else it }.also { f.cleaner = it }
        val phone = FakeBackend(onThisPhone = true).also { f.connected = it }
        phone.answers += { result("$first $second") }
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("the first sentence") { f.target.typed == first }
        f.controller.cancel()
        runCurrent()
        assertEquals("", f.target.typed)
        assertEquals(1, cleaner.cancelled)
        assertTrue(f.target.inserted.isEmpty())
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
        f.backend.showPreview("Hello", true)
        assertEquals("Hello", f.controller.preview.value)
        f.controller.finish()
        assertEquals("Hello", f.controller.preview.value)
        eventually("delivery") { f.state is DictationState.Delivered }
        assertEquals("", f.controller.preview.value)

        f.controller.acknowledge()
        f.listen()
        untilLive(f)
        val cancelled = f.backend.showPreview
        cancelled("Never mind", false)
        f.controller.cancel()
        assertEquals("", f.controller.preview.value)
        cancelled("Too late", true)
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

    /** Dictates [SPOKEN] on the phone for AI Compose, up to the moment the computer starts writing. */
    private fun TestScope.composeOnPhone(f: Fixture): FakeBackend {
        val phone = f.usePhone()
        f.listen(DictationMode.AI_COMPOSE)
        untilLive(f)
        f.controller.finish()
        eventually("writing") { f.writer.requests.isNotEmpty() }
        return phone
    }

    @Test
    fun theComputerWritesWhatThisPhoneHeard() = dictationTest { f ->
        val answer = CompletableDeferred<String>()
        f.writer.answer = { answer.await() }
        val phone = composeOnPhone(f)
        assertEquals(DictationState.Composing(), f.state)
        assertEquals("The computer gets the request once", listOf(SPOKEN), f.writer.requests)
        f.listen()
        assertEquals("Nothing else starts meanwhile", DictationState.Composing(), f.state)

        answer.complete("  Hey Sam, running late!\n")
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) && phone.written.isNotEmpty() }
        assertEquals(listOf("Hey Sam, running late!"), f.target.inserted)
        assertEquals(listOf("job" to DeliveryOutcome.INSERTED), phone.delivered)
        assertEquals(listOf<String?>("Hey Sam, running late!"), phone.written)
        assertEquals("The recording stays on the phone", 0, f.backend.attempts)
    }

    @Test
    fun plainDictationOnThisPhoneNeverContactsTheComputer() = dictationTest { f ->
        val phone = f.usePhone()
        f.listen()
        untilLive(f)
        f.controller.finish()
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) && phone.written.isNotEmpty() }
        assertEquals(listOf(SPOKEN), f.target.inserted)
        assertEquals(listOf<String?>(null), phone.written)
        assertEquals(0, f.writer.checks)
        assertTrue(f.writer.requests.isEmpty())
    }

    @Test
    fun changingBackToDictationDoesNotWaitForTheComputer() = dictationTest { f ->
        f.usePhone()
        f.writer.ready = { awaitCancellation() }
        f.listen(DictationMode.AI_COMPOSE)
        untilLive(f)
        f.controller.changeMode(DictationMode.STANDARD)
        f.controller.finish()
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) }
        assertEquals(listOf(SPOKEN), f.target.inserted)
        assertTrue(f.writer.requests.isEmpty())
    }

    @Test
    fun saysWhileTheUserIsTalkingThatTheComputerCannotWrite() = dictationTest { f ->
        val phone = f.usePhone()
        f.writer.ready = { false }
        f.listen()
        untilLive(f)
        assertEquals(0, f.writer.checks)
        f.controller.changeMode(DictationMode.AI_COMPOSE)
        eventually("notice") { (f.state as? DictationState.Listening)?.composeProblem == ComposeProblem.NO_MODEL }
        f.controller.changeMode(DictationMode.STANDARD)
        f.controller.changeMode(DictationMode.AI_COMPOSE)
        f.controller.finish()
        eventually("delivery") { f.state is DictationState.Delivered && phone.written.isNotEmpty() }
        assertEquals(DictationState.Delivered(Delivery.INSERTED, ComposeProblem.NO_MODEL), f.state)
        assertEquals(listOf(SPOKEN), f.target.inserted)
        assertEquals("History has nothing written to show", listOf<String?>(null), phone.written)
        assertTrue("Nothing is sent to a computer that cannot write", f.writer.requests.isEmpty())
        assertEquals(1, f.writer.checks)
    }

    @Test
    fun usesTheSpokenWordsWheneverTheComputerFails() {
        val failures: List<Pair<ComposeProblem, suspend () -> String>> = listOf(
            ComposeProblem.UNREACHABLE to { throw UnreachableException() },
            ComposeProblem.OUTDATED to { throw UnsupportedException() },
            ComposeProblem.NO_MODEL to { throw ApiException("ai_engine_disabled", "Off") },
            ComposeProblem.NO_MODEL to { throw ApiException("rewrite_model_unavailable", "Not installed") },
            ComposeProblem.TOO_SLOW to { throw ApiException("rewrite_timeout", "Timed out") },
            ComposeProblem.FAILED to { throw ApiException("rewrite_failed", "Failed") },
            ComposeProblem.FAILED to { " \n" },
        )
        for ((problem, answer) in failures) {
            dictationTest { f ->
                f.writer.answer = answer
                composeOnPhone(f)
                eventually("delivery after $problem") { f.state is DictationState.Delivered }
                assertEquals(DictationState.Delivered(Delivery.INSERTED, problem), f.state)
                assertEquals(listOf(SPOKEN), f.target.inserted)
            }
        }
    }

    @Test
    fun theUserCanStopWaitingAndUseTheirOwnWords() = dictationTest { f ->
        f.writer.answer = { awaitCancellation() }
        val phone = composeOnPhone(f)
        // A second tap on the check mark right after the first one is not a decision.
        f.controller.useSpokenWords()
        runCurrent()
        assertEquals(DictationState.Composing(), f.state)
        eventually("offer") { f.state == DictationState.Composing(slow = true) }
        assertTrue(f.target.inserted.isEmpty())

        // An explicit tap goes to the field the user is in now, like trying again does.
        f.target.focus = Any()
        f.controller.useSpokenWords()
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) && phone.written.isNotEmpty() }
        assertEquals(listOf(SPOKEN), f.target.inserted)
        assertEquals(listOf<String?>(null), phone.written)
        eventually("the computer is left alone") { f.writer.cancelled == 1 }
    }

    @Test
    fun aComputerThatNeverAnswersCannotHoldTheWords() = dictationTest { f ->
        // Closing a connection can block too, so not even that may be waited for.
        f.writer.answer = { withContext(NonCancellable) { awaitCancellation() } }
        composeOnPhone(f)
        advanceTimeBy(DictationController.COMPOSE_LIMIT_MS - 1_000)
        assertEquals(DictationState.Composing(slow = true), f.state)
        advanceTimeBy(2_000)
        assertEquals(DictationState.Delivered(Delivery.INSERTED, ComposeProblem.TOO_SLOW), f.state)
        assertEquals(listOf(SPOKEN), f.target.inserted)
    }

    @Test
    fun cancellingWhileTheComputerWritesTypesNothing() = dictationTest { f ->
        val answer = CompletableDeferred<String>()
        f.writer.answer = { answer.await() }
        val phone = composeOnPhone(f)
        // The answer arrives at the very moment the user cancels.
        answer.complete("Too late.")
        f.controller.cancel()
        advanceTimeBy(DictationController.COMPOSE_LIMIT_MS * 2)
        assertEquals(DictationState.Idle, f.state)
        assertTrue(f.target.inserted.isEmpty() && f.clipboard.isEmpty())
        assertTrue("A cancelled request is not stored", phone.delivered.isEmpty())
    }

    @Test
    fun cancellingStopsTheComputer() = dictationTest { f ->
        f.writer.answer = { awaitCancellation() }
        composeOnPhone(f)
        f.controller.cancel()
        eventually("request dropped") { f.writer.cancelled == 1 }
        assertEquals(DictationState.Idle, f.state)
    }

    @Test
    fun writtenTextNeverFollowsTheUserToAnotherField() = dictationTest { f ->
        val answer = CompletableDeferred<String>()
        f.writer.answer = { answer.await() }
        composeOnPhone(f)
        // Whatever gets the focus next, such as a password field.
        f.target.focus = Any()
        f.controller.stopListening()
        answer.complete("For the first field.")
        eventually("clipboard fallback") { f.state == DictationState.Delivered(Delivery.COPIED) }
        assertTrue(f.target.inserted.isEmpty())
        assertEquals(listOf("For the first field."), f.clipboard)
    }

    /** Starts AI Compose with a writer on this phone, which may start before the user is done. */
    private fun TestScope.composeAhead(f: Fixture): FakeBackend {
        f.writer.writesAhead = true
        val phone = f.usePhone()
        f.listen(DictationMode.AI_COMPOSE)
        untilLive(f)
        return phone
    }

    @Test
    fun writesInAPauseSoTheTextIsThereWhenTheUserIsDone() = dictationTest { f ->
        f.writer.answer = { "Hey Sam!" }
        val phone = composeAhead(f)
        phone.showPreview(SPOKEN, true)
        runCurrent()
        assertEquals(listOf(SPOKEN), f.writer.requests)
        f.writer.showText("Hey Sam!")
        assertEquals(DictationState.Listening(DictationMode.AI_COMPOSE, live = true), f.state)
        assertEquals("Nothing is typed before the user is done", "", f.target.typed)

        // Parakeet can change its mind about a comma.
        phone.showPreview(SPOKEN.replace(".", ","), true)
        f.controller.finish()
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) }
        assertEquals(listOf("Hey Sam!"), f.target.inserted)
        assertEquals("It is written once", 1, f.writer.requests.size)
        assertEquals(0, f.writer.cancelled)
    }

    @Test
    fun startsOverWhenThereWasMoreToCome() = dictationTest { f ->
        f.writer.answer = { awaitCancellation() }
        val phone = composeAhead(f)
        phone.showPreview("Tell Sam", true)
        runCurrent()
        phone.showPreview("Tell Sam I'm", false)
        eventually("the first attempt stops") { f.writer.cancelled == 1 }
        assertEquals(listOf("Tell Sam"), f.writer.requests)
        f.writer.answer = { "Written." }
        f.controller.finish()
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) }
        assertEquals(listOf("Tell Sam", SPOKEN), f.writer.requests)
        assertEquals(listOf("Written."), f.target.inserted)
    }

    @Test
    fun aComputerNeverGetsAnUnfinishedRequest() = dictationTest { f ->
        val phone = composeAhead(f)
        f.writer.writesAhead = false
        phone.showPreview(SPOKEN, true)
        runCurrent()
        assertTrue(f.writer.requests.isEmpty())
        f.controller.cancel()
    }

    @Test
    fun plainDictationIsNotWrittenUntilTheUserPicksCompose() = dictationTest { f ->
        f.writer.writesAhead = true
        f.writer.answer = { awaitCancellation() }
        val phone = f.usePhone()
        f.listen()
        untilLive(f)
        phone.showPreview(SPOKEN, true)
        runCurrent()
        assertTrue(f.writer.requests.isEmpty())
        f.controller.changeMode(DictationMode.AI_COMPOSE)
        runCurrent()
        assertEquals(listOf(SPOKEN), f.writer.requests)
        f.controller.changeMode(DictationMode.STANDARD)
        eventually("writing stops") { f.writer.cancelled == 1 }
        f.controller.finish()
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) }
        assertEquals(listOf(SPOKEN), f.target.inserted)
    }

    @Test
    fun triesOnceMoreWhenWritingAheadFailed() = dictationTest { f ->
        f.writer.answer = { throw ApiException("compose_failed", "The model stopped") }
        val phone = composeAhead(f)
        phone.showPreview(SPOKEN, true)
        runCurrent()
        f.writer.answer = { "Written." }
        f.controller.finish()
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) }
        assertEquals(listOf("Written."), f.target.inserted)
    }

    @Test
    fun typesTheTextWhileItIsBeingWritten() = dictationTest { f ->
        val answer = CompletableDeferred<String>()
        f.writer.answer = { answer.await() }
        composeOnPhone(f)
        eventually("offer to stop waiting") { f.state == DictationState.Composing(slow = true) }
        f.writer.showText("Hey")
        runCurrent()
        assertEquals("Hey", f.target.typed)
        assertEquals("There is nothing to wait for any more", DictationState.Composing(), f.state)
        f.controller.useSpokenWords()
        // Longer than a silent writer gets, but it keeps going.
        repeat(3) {
            advanceTimeBy(DictationController.COMPOSE_LIMIT_MS - 1_000)
            f.writer.showText("Hey" + " you".repeat(it + 1))
        }
        runCurrent()
        assertEquals("Hey you you you", f.target.typed)
        assertEquals(DictationState.Composing(), f.state)
        answer.complete("Hey you!")
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) }
        assertEquals(listOf("Hey you!"), f.target.inserted)
    }

    @Test
    fun cancellingTakesBackWhatWasTyped() = dictationTest { f ->
        f.writer.answer = { awaitCancellation() }
        composeOnPhone(f)
        f.writer.showText("Hey")
        runCurrent()
        assertEquals("Hey", f.target.typed)
        f.controller.cancel()
        assertEquals("", f.target.typed)
        eventually("request dropped") { f.writer.cancelled == 1 }
        f.writer.showText("Hey you")
        runCurrent()
        assertEquals("", f.target.typed)
    }

    @Test
    fun aRequestFromAPrivateFieldIsNotStored() = dictationTest { f ->
        f.writer.answer = { "Written." }
        f.target.keepsHistory = false
        val phone = composeOnPhone(f)
        eventually("history dropped") { phone.deleted == listOf("job") }
        assertEquals(listOf("Written."), f.target.inserted)
        assertTrue(phone.delivered.isEmpty())
    }

    @Test
    fun tryingAgainAsksTheComputerAgain() = dictationTest { f ->
        val phone = f.usePhone()
        phone.answers.addFirst { throw ModelNotReadyException() }
        f.writer.ready = { throw UnreachableException() }
        f.writer.answer = { "Written." }
        f.listen(DictationMode.AI_COMPOSE)
        untilLive(f)
        f.controller.finish()
        eventually("model missing") { f.state == DictationState.Failed(Failure.ModelMissing, canRetry = true) }
        f.writer.ready = { true }
        f.controller.retry()
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) }
        assertEquals(listOf("Written."), f.target.inserted)
        assertEquals(2, f.writer.checks)
    }

    @Test
    fun aRequestResentToThisPhoneIsStillWrittenByTheComputer() = dictationTest { f ->
        val connection = CompletableDeferred<DictationResult>()
        f.backend.answers += { connection.await() }
        f.writer.answer = { "Written." }
        f.listen(DictationMode.AI_COMPOSE)
        untilLive(f)
        assertEquals("The computer does everything in its own mode", 0, f.writer.checks)
        f.controller.finish()
        eventually("upload") { f.backend.requests.isNotEmpty() }
        f.usePhone()
        connection.completeExceptionally(UnreachableException())
        eventually("delivery") { f.state == DictationState.Delivered(Delivery.INSERTED) }
        assertEquals(listOf(SPOKEN), f.writer.requests)
        assertEquals(listOf("Written."), f.target.inserted)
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

    private companion object {
        const val SPOKEN = "Tell Sam I'm running late."
    }
}
