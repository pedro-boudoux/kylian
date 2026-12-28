package com.kylian.dictation.local

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel

/**
 * Reads the first [bytes] of a file, so that Android has them in memory for the model that is about to load.
 * After hours without a dictation it does not, and the models take their files in small pieces, which is much
 * slower than this.
 */
fun File.readAhead(bytes: Long = Long.MAX_VALUE) {
    try {
        inputStream().use {
            val wanted = minOf(bytes, length())
            if (it.channel.map(FileChannel.MapMode.READ_ONLY, 0, wanted).isLoaded) return
            val buffer = ByteArray(1 shl 20)
            var left = wanted
            while (left > 0) {
                val count = it.read(buffer)
                if (count < 0) break
                left -= count
            }
        }
    } catch (_: IOException) {
        // Whoever loads the model finds out what is wrong with it.
    }
}
