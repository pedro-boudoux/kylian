package com.kylian.dictation.audio

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * One recording, held in memory only. The recorder appends while an upload reads, and a failed
 * upload can be sent again from the start. Audio never touches the phone's storage.
 */
class PcmBuffer {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var data = ByteArray(INITIAL_CAPACITY)
    private var length = 0
    private var closed = false
    private val mutableUserDone = CompletableDeferred<Int>()

    /**
     * Completes when the user taps Done, with the number of samples that were spoken by then. That
     * includes the slice the microphone is still filling. A short tail follows.
     */
    val userDone: Deferred<Int> get() = mutableUserDone

    val size: Int get() = lock.withLock { length }
    val isClosed: Boolean get() = lock.withLock { closed }
    val durationMs: Long get() = size * 1_000L / AudioFormat.BYTES_PER_SECOND

    fun append(bytes: ByteArray, count: Int) = lock.withLock {
        if (closed || count <= 0) return@withLock
        if (length + count > data.size) {
            data = data.copyOf(maxOf(data.size * 2, length + count))
        }
        bytes.copyInto(data, length, 0, count)
        length += count
        changed.signalAll()
    }

    fun markUserDone() {
        mutableUserDone.complete((size + AudioFormat.SLICE_BYTES) / AudioFormat.BYTES_PER_SAMPLE)
    }

    /** Marks the recording complete and releases waiting readers. */
    fun close() = lock.withLock {
        closed = true
        changed.signalAll()
    }

    /** Blocks until there is audio past [offset]. Returns -1 once the recording is fully read. */
    fun read(offset: Int, into: ByteArray): Int = lock.withLock {
        while (offset >= length && !closed) changed.await()
        if (offset >= length) return@withLock -1
        val count = minOf(into.size, length - offset)
        data.copyInto(into, 0, offset, offset + count)
        count
    }

    private companion object {
        const val INITIAL_CAPACITY = 10 * AudioFormat.BYTES_PER_SECOND
    }
}
