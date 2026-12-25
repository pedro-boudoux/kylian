package com.kylian.dictation.audio

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.SequenceInputStream
import javax.sound.sampled.AudioSystem
import kotlin.concurrent.thread

class AudioTest {
    @Test
    fun aReaderSeesEverythingTheRecorderWrites() {
        val buffer = PcmBuffer()
        val spoken = ByteArray(1_000_000) { (it % 251).toByte() }
        val writer = thread {
            spoken.toList().chunked(1_280).forEach { buffer.append(it.toByteArray(), it.size) }
            buffer.close()
        }
        val heard = java.io.ByteArrayOutputStream()
        val chunk = ByteArray(6_400)
        while (true) {
            val count = buffer.read(heard.size(), chunk)
            if (count < 0) break
            heard.write(chunk, 0, count)
        }
        writer.join()
        assertArrayEquals(spoken, heard.toByteArray())
    }

    @Test
    fun aFinishedRecordingIsAValidWavFile() {
        val pcm = ByteArray(AudioFormat.BYTES_PER_SECOND)
        val wav = SequenceInputStream(ByteArrayInputStream(AudioFormat.wavHeader(pcm.size)), ByteArrayInputStream(pcm))
        val stream = AudioSystem.getAudioInputStream(wav.buffered())
        assertEquals(16_000f, stream.format.sampleRate)
        assertEquals(16_000L, stream.frameLength)
    }

    @Test
    fun loudnessTellsSilenceFromSpeech() {
        assertEquals(Loudness(0, 0f), Loudness.of(ByteArray(640), 640))
        val loud = ByteArray(640) { if (it % 2 == 1) 0x20 else 0 }
        assertTrue(Loudness.of(loud, 640).level > 0.9f)
    }

    @Test
    fun doneCountsTheSliceTheMicrophoneIsStillFilling() = runTest {
        val buffer = PcmBuffer()
        buffer.append(ByteArray(AudioFormat.SLICE_BYTES), AudioFormat.SLICE_BYTES)
        buffer.markUserDone()
        buffer.append(ByteArray(AudioFormat.SLICE_BYTES), AudioFormat.SLICE_BYTES)
        assertEquals(buffer.size / AudioFormat.BYTES_PER_SAMPLE, buffer.userDone.await())
    }
}
