package com.kylian.dictation.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 16 kHz mono 16-bit PCM: what the backend normalizes to, so nothing is lost to resampling. */
object AudioFormat {
    const val SAMPLE_RATE = 16_000
    const val BYTES_PER_SAMPLE = 2
    const val BYTES_PER_SECOND = SAMPLE_RATE * BYTES_PER_SAMPLE
    const val WAV_HEADER_BYTES = 44

    /** Audio is recorded and sent in slices of 40 ms, so the backend hears a pause as it happens. */
    const val SLICE_BYTES = BYTES_PER_SECOND * 40 / 1_000

    /**
     * A WAV header. While the recording is still running its length is unknown, so [dataBytes] is
     * null and the size fields hold the maximum, which decoders read as "until the stream ends".
     */
    fun wavHeader(dataBytes: Int?): ByteArray =
        ByteBuffer.allocate(WAV_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes?.plus(WAV_HEADER_BYTES - 8) ?: -1)
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(SAMPLE_RATE)
            putInt(BYTES_PER_SECOND)
            putShort(2)
            putShort(16)
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes ?: -1)
        }.array()
}
