package com.kylian.dictation.session

import com.kylian.dictation.api.DictationMode
import com.kylian.dictation.cleanup.Surroundings

sealed interface DictationState {
    data object Idle : DictationState

    /**
     * [live] turns true with the first audio, which is when the user can safely start talking.
     * [composeProblem] says, before the user is done, that AI Compose is going to type their words as spoken.
     */
    data class Listening(
        val mode: DictationMode,
        val live: Boolean = false,
        val composeProblem: ComposeProblem? = null,
    ) : DictationState

    /** [slow] offers a resend, for connections that died without telling either side. */
    data class Transcribing(val mode: DictationMode, val slow: Boolean = false) : DictationState

    /**
     * This phone has the spoken request, and a language model is writing. [slow] offers to use the
     * words as they were spoken instead of waiting longer. It ends when the text starts to appear.
     */
    data class Composing(val slow: Boolean = false) : DictationState

    /** [composeProblem] is why the text is what the user said, and not what they asked for. */
    data class Delivered(val delivery: Delivery, val composeProblem: ComposeProblem? = null) : DictationState

    data class Failed(val failure: Failure, val canRetry: Boolean) : DictationState

    /** The user is done, but the text is not. */
    val isUnfinished get() = this is Transcribing || this is Composing
}

/** What the panel animates while listening: loudness from 0 to 1, and time recorded so far. */
data class Meter(val level: Float = 0f, val elapsedMs: Long = 0)

enum class Delivery { INSERTED, COPIED }

/** Why nothing wrote a request that was transcribed on this phone. */
enum class ComposeProblem { UNREACHABLE, OUTDATED, NO_MODEL, TOO_SLOW, FAILED }

sealed interface Failure {
    data object MicrophonePermission : Failure
    data object MicrophoneUnavailable : Failure

    /** The system handed over pure silence: usually the microphone privacy toggle. */
    data object MicrophoneMuted : Failure
    data object NoSpeech : Failure
    data object ModelMissing : Failure
    data object Unreachable : Failure

    /** The speech was understood, but the AI step produced nothing to insert. */
    data object ComposeFailed : Failure
    data class Engine(val message: String) : Failure
    data class Server(val message: String) : Failure
}

/** The text field that currently has input focus. */
interface TextTarget {
    /**
     * A new object whenever a field gains focus, and null without one. Apps reuse the same field IDs
     * across conversations, so only the focus itself says where a dictation belongs.
     */
    val focus: Any?

    /** False for fields that asked keyboards not to remember what is typed. */
    val keepsHistory: Boolean

    /** What decides whether dictated text starts with a capital there. */
    val surroundings: Surroundings

    /** Types what is new in a [text] that is still being written, in fields where it can be taken back. */
    fun type(text: String) = Unit

    /** Completes what [type] started, or replaces it if [text] turned out to be different. */
    suspend fun insert(text: String): Boolean

    /** Removes what [type] typed. */
    fun takeBack() = Unit
}

data class DictationSettings(val language: String?)
