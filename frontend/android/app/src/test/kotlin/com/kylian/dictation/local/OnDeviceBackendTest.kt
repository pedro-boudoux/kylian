package com.kylian.dictation.local

import com.kylian.dictation.api.ApiException
import com.kylian.dictation.api.DeliveryOutcome
import com.kylian.dictation.api.DictationMode
import com.kylian.dictation.api.DictationRequest
import com.kylian.dictation.audio.PcmBuffer
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class OnDeviceBackendTest {
    @Test
    fun streamsPcmAppliesDictionaryAndRecordsHistory() = runBlocking {
        val saved = mutableListOf<Triple<String, String, DeliveryOutcome>>()
        val heard = mutableListOf<Short>()
        val decoder = object : SpeechDecoder {
            override fun warmUp() {}
            override suspend fun decode(samples: ShortArray): List<Token> {
                heard += samples.toList()
                return listOf(Token(" Hello", 5, 30, 0.99f), Token(" Killian.", 35, 70, 0.99f))
            }
        }
        val backend = OnDeviceBackend(
            engine = decoder,
            isReady = { true },
            isCpuSupported = { true },
            vocabularySnapshot = { listOf("Kylian") },
            saveHistory = { raw, final, outcome -> saved += Triple(raw, final, outcome) },
        )

        val previews = mutableListOf<String>()
        val pcm = PcmBuffer()
        val task = async {
            backend.dictate(pcm, { text, _ -> previews += text }) { DictationRequest(DictationMode.STANDARD, null) }
        }
        // Feed odd-sized chunks to verify leftover byte stitching works cleanly.
        val raw = ByteBuffer.allocate(16_000).order(ByteOrder.LITTLE_ENDIAN)
        repeat(8_000) { raw.putShort(2_000) }
        val bytes = raw.array()
        pcm.append(bytes.copyOfRange(0, 3_333), 3_333)
        delay(20)
        pcm.append(bytes.copyOfRange(3_333, bytes.size), bytes.size - 3_333)
        pcm.close()

        val result = task.await()
        // 0x07D0 cut in half and put together wrongly would be a different number.
        assertEquals(List(8_000) { 2_000.toShort() }, heard)
        assertEquals("Hello Kylian.", result.finalText)
        // The dictionary applies to the preview too, so words do not change when the text is inserted.
        assertEquals("Hello Kylian.", previews.last())
        assertTrue("Nothing is stored before the text has been delivered", saved.isEmpty())
        backend.reportDelivery(result.id, DeliveryOutcome.INSERTED)
        backend.reportDelivery(result.id, DeliveryOutcome.INSERTED)
        assertEquals(listOf(Triple("Hello Killian.", "Hello Kylian.", DeliveryOutcome.INSERTED)), saved)
    }

    @Test
    fun throwsModelNotReadyWhenMissingAndNoSpeechWhenSilent() {
        val silentDecoder = object : SpeechDecoder {
            override fun warmUp() {}
            override suspend fun decode(samples: ShortArray): List<Token> = emptyList()
        }
        val missing = OnDeviceBackend(
            engine = silentDecoder,
            isReady = { false },
            isCpuSupported = { true },
            vocabularySnapshot = { emptyList() },
            saveHistory = { _, _, _ -> },
        )
        assertThrows(ModelNotReadyException::class.java) {
            runBlocking {
                val buf = PcmBuffer().apply { close() }
                missing.dictate(buf) { DictationRequest(DictationMode.STANDARD, null) }
            }
        }

        val ready = OnDeviceBackend(
            engine = silentDecoder,
            isReady = { true },
            isCpuSupported = { true },
            vocabularySnapshot = { emptyList() },
            saveHistory = { _, _, _ -> },
        )
        val err = assertThrows(ApiException::class.java) {
            runBlocking {
                val buf = PcmBuffer().apply {
                    append(ByteArray(3_200), 3_200)
                    close()
                }
                ready.dictate(buf) { DictationRequest(DictationMode.STANDARD, null) }
            }
        }
        assertEquals("no_speech_detected", err.code)
    }

    private fun speaking(saveHistory: suspend (String, String, DeliveryOutcome) -> Unit) = OnDeviceBackend(
        engine = object : SpeechDecoder {
            override fun warmUp() {}
            override suspend fun decode(samples: ShortArray) = listOf(Token(" Secret.", 5, 30, 0.99f))
        },
        isReady = { true },
        isCpuSupported = { true },
        vocabularySnapshot = { emptyList() },
        saveHistory = saveHistory,
    )

    private fun recording() = PcmBuffer().apply {
        append(ByteArray(16_000) { 9 }, 16_000)
        close()
    }

    @Test
    fun aPrivateOrReplacedDictationIsNeverStored() = runBlocking {
        val backend = speaking { _, _, _ -> throw AssertionError("stored") }
        val standard = DictationRequest(DictationMode.STANDARD, null)
        val private = backend.dictate(recording()) { standard }
        backend.deleteHistory(private.id)
        backend.reportDelivery(private.id, DeliveryOutcome.INSERTED)

        val cancelled = backend.dictate(recording()) { standard }
        backend.dictate(recording()) { standard }
        backend.reportDelivery(cancelled.id, DeliveryOutcome.INSERTED)
    }

    @Test
    fun fullStorageDoesNotLoseTheText() = runBlocking {
        val backend = speaking { _, _, _ -> throw ApiException("storage_failed", "Full") }
        val result = backend.dictate(recording()) { DictationRequest(DictationMode.STANDARD, null) }
        assertEquals("Secret.", result.finalText)
        backend.reportDelivery(result.id, DeliveryOutcome.INSERTED)
    }

    @Test
    fun historyKeepsWhatWasSaidNextToWhatTheComputerWrote() = runBlocking {
        val saved = mutableListOf<Triple<String, String, DeliveryOutcome>>()
        val backend = speaking { raw, final, outcome -> saved += Triple(raw, final, outcome) }
        val result = backend.dictate(recording()) { DictationRequest(DictationMode.AI_COMPOSE, null) }
        assertEquals("The session gets the spoken request to pass on", "Secret.", result.finalText)
        backend.reportDelivery(result.id, DeliveryOutcome.COPIED_TO_CLIPBOARD, "Dear Sam, it is a secret.")
        assertEquals(
            listOf(Triple("Secret.", "Dear Sam, it is a secret.", DeliveryOutcome.COPIED_TO_CLIPBOARD)),
            saved,
        )
    }
}
