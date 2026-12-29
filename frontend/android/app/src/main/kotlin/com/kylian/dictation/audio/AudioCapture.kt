package com.kylian.dictation.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

enum class CaptureError { PERMISSION_MISSING, UNAVAILABLE }

class CaptureException(val error: CaptureError) : Exception(error.name)

interface CaptureListener {
    /** The first audio has arrived, so nothing said from now on is lost. */
    fun onLive()

    /** Loudness of the latest slice, from 0 to 1. */
    fun onLevel(level: Float)
}

enum class CaptureControl {
    CONTINUE,

    /** The user said they are done: keep a short tail, so the last word is not clipped. */
    FINISH,

    /** Stop listening at once. */
    ABORT,
}

interface AudioCapture {
    /**
     * Records into [buffer] until [control] says otherwise. Blocks, so call it off the main thread.
     * Returns the loudest sample; 0 means the system delivered pure silence.
     */
    @Throws(CaptureException::class)
    fun record(buffer: PcmBuffer, listener: CaptureListener, control: () -> CaptureControl): Int
}

class MicrophoneCapture(private val context: Context) : AudioCapture {
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val prepared = AtomicReference<FutureTask<AudioRecord?>>()

    /**
     * Sets up a recorder for the next [record], without listening: Android only turns the microphone on when
     * that starts it.
     */
    fun prepare() {
        if (!isAllowed()) return
        discard()
        val task = FutureTask {
            try {
                openRecorder()
            } catch (_: CaptureException) {
                // Another try, when it counts, tells the user what is wrong.
                null
            }
        }
        prepared.set(task)
        thread(name = "kylian-microphone") { task.run() }
    }

    /** Gives up what [prepare] set up, if nothing has used it. */
    fun discard() {
        val unused = prepared.getAndSet(null) ?: return
        thread(name = "kylian-microphone") { unused.get()?.release() }
    }

    private fun isAllowed() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun record(buffer: PcmBuffer, listener: CaptureListener, control: () -> CaptureControl): Int {
        if (!isAllowed()) throw CaptureException(CaptureError.PERMISSION_MISSING)
        // Pausing music keeps it out of the microphone. Dictation still works if this is refused.
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .build()
        // At the same time as the microphone opens, because Android takes a while to answer.
        val request = thread(name = "kylian-audio-focus") { audioManager.requestAudioFocus(focus) }
        try {
            return readMicrophone(buffer, listener, control)
        } finally {
            request.join()
            audioManager.abandonAudioFocusRequest(focus)
        }
    }

    private fun readMicrophone(buffer: PcmBuffer, listener: CaptureListener, control: () -> CaptureControl): Int {
        val recorder = prepared.getAndSet(null)?.get() ?: openRecorder()
        try {
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw CaptureException(CaptureError.UNAVAILABLE)
            }
            val slice = ByteArray(SLICE_BYTES)
            var peak = 0
            var live = false
            var tailBytes = 0
            while (tailBytes < TAIL_BYTES) {
                // Asked before reading, so only audio from after the tap counts as the tail.
                val now = control()
                if (now == CaptureControl.ABORT) break
                val count = recorder.read(slice, 0, slice.size)
                if (count < 0) throw CaptureException(CaptureError.UNAVAILABLE)
                buffer.append(slice, count)
                val loudness = Loudness.of(slice, count)
                peak = maxOf(peak, loudness.peak)
                if (!live) {
                    live = true
                    listener.onLive()
                }
                listener.onLevel(loudness.level)
                if (now == CaptureControl.FINISH) tailBytes += count
            }
            return peak
        } catch (_: IllegalStateException) {
            throw CaptureException(CaptureError.UNAVAILABLE)
        } finally {
            recorder.release()
        }
    }

    private fun openRecorder(): AudioRecord {
        val minimum = AudioRecord.getMinBufferSize(
            AudioFormat.SAMPLE_RATE,
            android.media.AudioFormat.CHANNEL_IN_MONO,
            android.media.AudioFormat.ENCODING_PCM_16BIT,
        )
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                AudioFormat.SAMPLE_RATE,
                android.media.AudioFormat.CHANNEL_IN_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minimum, AudioFormat.BYTES_PER_SECOND / 2),
            )
        } catch (_: SecurityException) {
            throw CaptureException(CaptureError.PERMISSION_MISSING)
        } catch (_: IllegalArgumentException) {
            throw CaptureException(CaptureError.UNAVAILABLE)
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            throw CaptureException(CaptureError.UNAVAILABLE)
        }
        return recorder
    }

    private companion object {
        const val SLICE_BYTES = AudioFormat.SLICE_BYTES
        const val TAIL_BYTES = AudioFormat.BYTES_PER_SECOND * 80 / 1_000
    }
}

data class Loudness(val peak: Int, val level: Float) {
    companion object {
        private const val FLOOR_DB = -55f
        private const val CEILING_DB = -15f

        fun of(pcm: ByteArray, count: Int): Loudness {
            val samples = ByteBuffer.wrap(pcm, 0, count).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            var peak = 0
            var squares = 0.0
            val total = samples.remaining()
            if (total == 0) return Loudness(0, 0f)
            while (samples.hasRemaining()) {
                val sample = samples.get().toInt()
                peak = maxOf(peak, abs(sample))
                squares += sample.toDouble() * sample
            }
            val rms = sqrt(squares / total) / 32_768.0
            val db = if (rms > 0) (20 * log10(rms)).toFloat() else FLOOR_DB
            return Loudness(peak, ((db - FLOOR_DB) / (CEILING_DB - FLOOR_DB)).coerceIn(0f, 1f))
        }
    }
}
