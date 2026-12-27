package com.kylian.dictation.writer

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File

class WriterException(message: String) : Exception(message)

/**
 * The language model in memory, with [instructions] already read. They take seconds, so every request
 * goes back to the point right after them. After an exception, only [close] still works.
 *
 * Use it from one thread at a time.
 */
class NativeWriter(model: File, cache: File, tokens: Int, threads: Int, instructions: String) : Closeable {
    private fun interface Listener {
        /** Returns whether the model should go on. */
        fun onBytes(utf8: ByteArray): Boolean
    }

    private var handle = nativeOpen(model.path, cache.path, tokens, threads)

    init {
        if (handle == 0L) throw WriterException("Couldn't load the model")
        try {
            read(instructions)
            must(nativeMarkStart(handle), "mark the start")
        } catch (error: WriterException) {
            close()
            throw error
        }
    }

    /** Forgets every request and answer, but not the instructions. */
    fun startOver() = must(nativeBackToStart(handle), "start over")

    /**
     * Takes about half a second for every 128 tokens it starts on, and cannot be interrupted, so give
     * it a long text in parts.
     */
    fun read(text: String) = must(nativeRead(handle, text.toByteArray()), "read")

    /**
     * Writes until the text is finished. [onText] gets all of it so far, and ends it early by returning
     * false. The result is null for a text that was not finished.
     */
    fun write(onText: (String) -> Boolean): String? {
        val written = ByteArrayOutputStream()
        val finished = nativeWrite(handle) {
            written.write(it)
            onText(written.toByteArray().decodeToString())
        }
        return if (finished) written.toByteArray().decodeToString() else null
    }

    override fun close() {
        if (handle != 0L) nativeClose(handle)
        handle = 0L
    }

    private fun must(worked: Boolean, what: String) {
        if (!worked) throw WriterException("The model couldn't $what")
    }

    private external fun nativeOpen(model: String, cache: String, tokens: Int, threads: Int): Long
    private external fun nativeRead(handle: Long, utf8: ByteArray): Boolean
    private external fun nativeMarkStart(handle: Long): Boolean
    private external fun nativeBackToStart(handle: Long): Boolean
    private external fun nativeWrite(handle: Long, listener: Listener): Boolean
    private external fun nativeClose(handle: Long)

    private companion object {
        init {
            System.loadLibrary("kylian_writer")
        }
    }
}
