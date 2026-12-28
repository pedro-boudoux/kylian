package com.kylian.dictation.local

import android.content.ComponentCallbacks2
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** One piece of recognized text with centisecond timestamps relative to the pass input. */
data class Token(
    val text: String,
    val startCs: Int,
    val endCs: Int,
    val probability: Float,
) {
    val isWordStart: Boolean get() = text.startsWith(' ')
}

class ModelNotReadyException : Exception("Speech model is not downloaded")
class NoSpeechException : Exception("No speech detected")
class EngineException(override val message: String, cause: Throwable? = null) : Exception(message, cause)

interface SpeechDecoder {
    fun warmUp()
    suspend fun decode(samples: ShortArray): List<Token>
}

/**
 * Owns one native Parakeet context in memory on a dedicated single-threaded executor.
 *
 * - Pre-warms asynchronously when the voice keyboard opens so the ~0.6 s load overlaps with speech.
 * - Cancelling a suspended [decode] immediately aborts the in-flight GGML pass via JNI.
 * - Releases the ~466 MiB context after [idleTimeoutMs] of inactivity or on Android memory trim.
 */
class ParakeetEngine(
    private val scope: CoroutineScope,
    private val selectedModelFile: () -> File?,
    private val bridge: ParakeetNativeBridge = NativeParakeet,
    private val threadCount: Int = defaultThreadCount(),
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kylian-parakeet").apply { isDaemon = true }
    },
) : SpeechDecoder {

    private val callIds = AtomicLong(1L)
    private val activeDecodes = AtomicInteger(0)
    private val unloadWhenIdle = AtomicBoolean(false)
    private val idleLock = Any()

    @Volatile private var loadedPath: String? = null
    @Volatile private var loadedHandle: Long = 0L
    private var idleUnloadJob: Job? = null

    val isCpuSupported: Boolean get() = bridge.isCpuSupported()

    override fun warmUp() {
        val file = selectedModelFile() ?: return
        if (!bridge.isCpuSupported()) return
        cancelIdleUnload()
        unloadWhenIdle.set(false)
        executor.execute {
            try {
                ensureLoadedOnExecutor(file)
                if (activeDecodes.get() == 0) scheduleIdleUnload()
            } catch (_: Throwable) {
                // Warm-up is opportunistic; a real dictation surfaces any load failure.
            }
        }
    }

    override suspend fun decode(samples: ShortArray): List<Token> {
        val file = selectedModelFile() ?: throw ModelNotReadyException()
        if (!bridge.isCpuSupported()) {
            throw EngineException("This phone’s processor isn’t supported for on-device dictation")
        }
        cancelIdleUnload()
        unloadWhenIdle.set(false)
        val callId = callIds.getAndIncrement()
        activeDecodes.incrementAndGet()

        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                val handle = loadedHandle
                if (handle != 0L) bridge.abort(handle, callId)
            }
            executor.execute {
                try {
                    if (!cont.isActive) return@execute
                    val handle = ensureLoadedOnExecutor(file)
                    if (!cont.isActive) return@execute
                    val raw = bridge.decode(handle, callId, samples, samples.size, threadCount)
                    if (raw == null || !cont.isActive) {
                        if (cont.isActive) cont.cancel(CancellationException("Decode aborted"))
                    } else {
                        cont.resume(raw.map(NativeToken::toToken))
                    }
                } catch (error: Throwable) {
                    if (cont.isActive) {
                        val mapped = when (error) {
                            is ModelNotReadyException, is EngineException -> error
                            else -> EngineException(error.message ?: "On-device transcription failed", error)
                        }
                        cont.resumeWithException(mapped)
                    }
                } finally {
                    if (activeDecodes.decrementAndGet() == 0) {
                        if (unloadWhenIdle.compareAndSet(true, false)) {
                            unloadAsync()
                        } else {
                            scheduleIdleUnload()
                        }
                    }
                }
            }
        }
    }

    /** Unloads immediately if idle, or defers until the active dictation finishes. */
    @Suppress("DEPRECATION") // Keep handling running-low levels on Android 14 alongside TRIM_MEMORY_BACKGROUND.
    fun onTrimMemory(level: Int) {
        val shouldTrim = level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (!shouldTrim) return
        if (activeDecodes.get() > 0) {
            unloadWhenIdle.set(true)
        } else {
            unloadAsync()
        }
    }

    /** Frees the loaded native context if it is using [file] (call off the main thread). */
    fun unloadIfLoaded(file: File) {
        if (loadedPath != file.absolutePath) return
        cancelIdleUnload()
        unloadWhenIdle.set(true)
        executor.submit {
            if (loadedPath == file.absolutePath) unloadOnExecutor()
        }.get()
    }

    fun unloadAsync() {
        cancelIdleUnload()
        executor.execute {
            if (activeDecodes.get() == 0) unloadOnExecutor() else unloadWhenIdle.set(true)
        }
    }

    private fun ensureLoadedOnExecutor(file: File): Long {
        val path = file.absolutePath
        if (loadedHandle != 0L && loadedPath == path) return loadedHandle
        unloadOnExecutor()
        if (!file.isFile) throw ModelNotReadyException()
        val handle = bridge.init(path)
        if (handle == 0L) throw EngineException("Couldn’t load the speech model")
        loadedPath = path
        loadedHandle = handle
        return handle
    }

    private fun unloadOnExecutor() {
        val handle = loadedHandle
        loadedHandle = 0L
        loadedPath = null
        if (handle != 0L) bridge.free(handle)
    }

    private fun scheduleIdleUnload() {
        if (idleTimeoutMs <= 0L) return
        synchronized(idleLock) {
            idleUnloadJob?.cancel()
            idleUnloadJob = scope.launch {
                delay(idleTimeoutMs)
                if (activeDecodes.get() == 0) unloadAsync()
            }
        }
    }

    private fun cancelIdleUnload() {
        synchronized(idleLock) {
            idleUnloadJob?.cancel()
            idleUnloadJob = null
        }
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 5L * 60 * 1_000

        /** Two big-core threads beat 4 and 6 on big.LITTLE Android phones by avoiding little-core stalls. */
        fun defaultThreadCount(): Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 2)
    }
}
