package com.kylian.dictation.writer

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File

class WriterException(message: String) : Exception(message)

/**
 * The language model in memory. It can serve several [NativeWriter]s, which share its weights.
 *
 * Use it and its writers from one thread at a time. After an exception, only [close] still works.
 */
class NativeModel(file: File, cache: File, tokens: Int, threads: Int) : Closeable {
    private val writers = mutableListOf<NativeWriter>()
    private var handle = nativeOpen(file.path, cache.path, tokens, threads)

    init {
        if (handle == 0L) throw WriterException("Couldn't load the model")
    }

    /** Reads the [instructions], which takes seconds. Returns null when it is no longer [wanted]. */
    fun writer(instructions: List<String>, wanted: () -> Boolean): NativeWriter? {
        val session = nativeOpenSession(handle)
        if (session == 0L) throw WriterException("Couldn't start the model")
        val writer = NativeWriter(session).also(writers::add)
        for (part in instructions) {
            if (!wanted()) {
                writers -= writer
                writer.close()
                return null
            }
            writer.read(part)
        }
        writer.markStart()
        return writer
    }

    override fun close() {
        writers.forEach(NativeWriter::close)
        writers.clear()
        if (handle != 0L) nativeClose(handle)
        handle = 0L
    }

    private external fun nativeOpen(model: String, cache: String, tokens: Int, threads: Int): Long
    private external fun nativeOpenSession(handle: Long): Long
    private external fun nativeClose(handle: Long)

    private companion object {
        init {
            System.loadLibrary("kylian_writer")
        }
    }
}

/**
 * The model with its instructions already read. They take seconds, so every request goes back to the point
 * right after them. Its [NativeModel] closes it.
 */
class NativeWriter internal constructor(private var handle: Long) {
    private fun interface Listener {
        /** Returns whether the model should go on. */
        fun onBytes(utf8: ByteArray): Boolean
    }

    /** [startOver] goes back to here. */
    internal fun markStart() = must(nativeMarkStart(handle), "mark the start")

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

    internal fun close() {
        if (handle != 0L) nativeClose(handle)
        handle = 0L
    }

    private fun must(worked: Boolean, what: String) {
        if (!worked) throw WriterException("The model couldn't $what")
    }

    private external fun nativeRead(handle: Long, utf8: ByteArray): Boolean
    private external fun nativeMarkStart(handle: Long): Boolean
    private external fun nativeBackToStart(handle: Long): Boolean
    private external fun nativeWrite(handle: Long, listener: Listener): Boolean
    private external fun nativeClose(handle: Long)
}
