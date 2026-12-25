package com.kylian.dictation.local

import android.os.Build
import java.io.File

/** Raw token emitted across JNI. Raw UTF-8 bytes avoid ART Modified-UTF-8 crashes on rare subwords. */
class NativeToken(
    val textUtf8: ByteArray,
    val startCs: Int,
    val endCs: Int,
    val probability: Float,
) {
    fun toToken(): Token = Token(
        text = textUtf8.decodeToString().replace('\u2581', ' '),
        startCs = startCs.coerceAtLeast(0),
        endCs = endCs.coerceAtLeast(startCs.coerceAtLeast(0)),
        probability = probability,
    )
}

interface ParakeetNativeBridge {
    fun isCpuSupported(): Boolean
    fun init(modelPath: String): Long
    fun decode(handle: Long, callId: Long, samples: ShortArray, length: Int, threads: Int): Array<NativeToken>?
    fun abort(handle: Long, callId: Long)
    fun free(handle: Long)
}

/**
 * JNI wrapper around `libkylian_parakeet.so`. Native code is loaded lazily so tests on the JVM and
 * remote-only sessions never touch native libraries.
 */
object NativeParakeet : ParakeetNativeBridge {
    @Volatile private var loaded = false

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (!loaded) {
                System.loadLibrary("kylian_parakeet")
                loaded = true
            }
        }
    }

    override fun isCpuSupported(): Boolean {
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        if (abi == "x86_64") return true
        if (abi != "arm64-v8a") return false
        val cpuInfo = try {
            File("/proc/cpuinfo").readText()
        } catch (_: Exception) {
            // If /proc/cpuinfo is unreadable, assume Android 14+ arm64 meets the ARMv8.2 baseline.
            return true
        }
        return supportsArmv82Fp16DotProd(cpuInfo)
    }

    override fun init(modelPath: String): Long {
        ensureLoaded()
        return nativeInit(modelPath)
    }

    override fun decode(handle: Long, callId: Long, samples: ShortArray, length: Int, threads: Int): Array<NativeToken>? {
        ensureLoaded()
        return nativeDecode(handle, callId, samples, length, threads)
    }

    override fun abort(handle: Long, callId: Long) {
        if (!loaded) return
        nativeAbort(handle, callId)
    }

    override fun free(handle: Long) {
        if (!loaded) return
        nativeFree(handle)
    }

    private external fun nativeInit(modelPath: String): Long
    private external fun nativeDecode(
        handle: Long,
        callId: Long,
        samples: ShortArray,
        length: Int,
        threads: Int,
    ): Array<NativeToken>?
    private external fun nativeAbort(handle: Long, callId: Long)
    private external fun nativeFree(handle: Long)

    internal fun supportsArmv82Fp16DotProd(cpuInfo: String): Boolean {
        val featuresLine = cpuInfo.lineSequence()
            .firstOrNull { it.startsWith("Features", ignoreCase = true) }
            ?: return true
        val flags = featuresLine.substringAfter(':', "").trim().split(Regex("\\s+")).toSet()
        if (flags.isEmpty()) return true
        val hasDotProd = "asimddp" in flags
        val hasFp16 = "asimdhp" in flags || "fphp" in flags
        return hasDotProd && hasFp16
    }
}
