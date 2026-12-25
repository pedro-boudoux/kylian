package com.kylian.dictation.session

import com.kylian.dictation.api.DictationMode

sealed interface DictationState {
    data object Idle : DictationState

    /** [live] turns true with the first audio, which is when the user can safely start talking. */
    data class Listening(val mode: DictationMode, val live: Boolean = false) : DictationState

    /** [slow] offers a resend, for connections that died without telling either side. */
    data class Transcribing(val mode: DictationMode, val slow: Boolean = false) : DictationState

    data class Delivered(val delivery: Delivery) : DictationState

    data class Failed(val failure: Failure, val canRetry: Boolean) : DictationState
}

/** What the panel animates while listening: loudness from 0 to 1, and time recorded so far. */
data class Meter(val level: Float = 0f, val elapsedMs: Long = 0)

enum class Delivery { INSERTED, COPIED }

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
    fun insert(text: String): Boolean
}

data class DictationSettings(val profile: String, val language: String?)
