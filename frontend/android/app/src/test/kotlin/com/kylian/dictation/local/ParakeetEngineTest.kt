package com.kylian.dictation.local

import android.content.ComponentCallbacks2
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createTempDirectory

class ParakeetEngineTest {
    private class FakeBridge : ParakeetNativeBridge {
        var cpuSupported = true
        val inits = mutableListOf<String>()
        val freed = mutableListOf<Long>()
        val aborted = mutableListOf<Pair<Long, Long>>()
        var blockNextDecode: CountDownLatch? = null
        var decodeEntered: CountDownLatch? = null
        private val nextHandle = AtomicInteger(10)

        override fun isCpuSupported(): Boolean = cpuSupported

        override fun init(modelPath: String): Long {
            inits += modelPath
            return nextHandle.getAndIncrement().toLong()
        }

        override fun decode(
            handle: Long,
            callId: Long,
            samples: ShortArray,
            length: Int,
            threads: Int,
        ): Array<NativeToken>? {
            decodeEntered?.countDown()
            val latch = blockNextDecode
            if (latch != null) {
                latch.await(5, TimeUnit.SECONDS)
                if (aborted.any { it.first == handle && it.second == callId }) return null
            }
            return arrayOf(NativeToken("\u2581Hello".toByteArray(), 10, 40, 0.98f))
        }

        override fun abort(handle: Long, callId: Long) {
            aborted += handle to callId
            blockNextDecode?.countDown()
        }

        override fun free(handle: Long) {
            freed += handle
        }
    }

    @Test
    fun cancellationAbortsNativeCallAndTrimsMemorySafely() = runBlocking {
        val dir = createTempDirectory("kylian-engine-test").toFile()
        try {
            val model = File(dir, "model.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            val bridge = FakeBridge()
            val engine = ParakeetEngine(this, selectedModelFile = { model }, bridge = bridge, idleTimeoutMs = 0L)

            // Normal decode initializes once and converts SentencePiece ▁ to space.
            val tokens = engine.decode(ShortArray(320))
            assertEquals(" Hello", tokens.single().text)
            assertEquals(1, bridge.inits.size)

            // UI_HIDDEN must NOT unload the model (user just left settings to open another app).
            engine.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            delay(50)
            assertTrue(bridge.freed.isEmpty())

            // Start a blocking decode, request trim while busy, and cancel the decode.
            val entered = CountDownLatch(1)
            val block = CountDownLatch(1)
            bridge.decodeEntered = entered
            bridge.blockNextDecode = block
            val job = async(Dispatchers.Default) { engine.decode(ShortArray(320)) }
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            engine.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
            assertTrue("Must not free mid-decode", bridge.freed.isEmpty())

            job.cancelAndJoin()
            assertEquals(1, bridge.aborted.size)

            // Once idle, deferred trim frees the native handle cleanly.
            val done = CompletableDeferred<Unit>()
            repeat(50) {
                if (bridge.freed.size == 1) {
                    done.complete(Unit)
                    return@repeat
                }
                delay(20)
            }
            assertEquals(listOf(10L), bridge.freed)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun parsesArmCpuFeaturesForFp16AndDotProd() {
        val pixel = "Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 atomics fphp asimdhp cpuid asimdrdm lrcpc dcpop asimddp"
        val oldArmv80 = "Features\t: fp asimd evtstrm aes pmull sha1 sha2 crc32"
        assertTrue(NativeParakeet.supportsArmv82Fp16DotProd(pixel))
        assertFalse(NativeParakeet.supportsArmv82Fp16DotProd(oldArmv80))
    }
}
