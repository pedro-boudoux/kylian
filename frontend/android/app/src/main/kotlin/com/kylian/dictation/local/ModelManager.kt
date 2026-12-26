package com.kylian.dictation.local

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

enum class DownloadError {
    NETWORK,
    NO_SPACE,
    VERIFICATION_FAILED,
}

sealed interface ModelDownloadState {
    data object Idle : ModelDownloadState
    data class Downloading(val modelId: String, val downloadedBytes: Long, val totalBytes: Long) : ModelDownloadState
    data class Verifying(val modelId: String) : ModelDownloadState
    data class Failed(val modelId: String, val error: DownloadError) : ModelDownloadState
}

/**
 * Downloads, SHA-256 verifies, and deletes on-device [models] inside the app's no-backup storage, one
 * at a time. Partial downloads stay in a `.part` file and resume cleanly if interrupted.
 */
class ModelManager(
    private val modelsDir: File,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val models: List<DownloadableModel> = ParakeetModel.entries,
    private val onBeforeDelete: (DownloadableModel) -> Unit = {},
    private val allowLoopbackHttp: Boolean = false,
    private val availableBytes: (File) -> Long = { dir ->
        dir.mkdirs()
        dir.usableSpace
    },
    private val openConnection: (String) -> HttpURLConnection = { url ->
        URL(url).openConnection() as HttpURLConnection
    },
    private val sha256: suspend (File) -> String = ::sha256Of,
) {
    private val fsMutex = Mutex()
    private val jobLock = Any()
    private val mutableDownload = MutableStateFlow<ModelDownloadState>(ModelDownloadState.Idle)
    private val mutableInstalled = MutableStateFlow(scanInstalled())

    val downloadState: StateFlow<ModelDownloadState> = mutableDownload.asStateFlow()
    val installedIds: StateFlow<Set<String>> = mutableInstalled.asStateFlow()

    @Volatile private var activeJob: Job? = null
    @Volatile private var activeModelId: String? = null

    fun fileFor(model: DownloadableModel): File = File(modelsDir, model.fileName)

    fun installedFile(model: DownloadableModel): File? =
        fileFor(model).takeIf { it.isFile && it.length() == model.sizeBytes }

    fun isInstalled(model: DownloadableModel): Boolean = installedFile(model) != null

    fun refreshInstalled() {
        mutableInstalled.value = scanInstalled()
    }

    fun startDownload(model: DownloadableModel) {
        if (isInstalled(model)) {
            refreshInstalled()
            mutableDownload.value = ModelDownloadState.Idle
            return
        }
        val current = activeJob
        if (current != null && current.isActive && activeModelId == model.id) return
        synchronized(jobLock) { current?.cancel() }
        activeModelId = model.id
        val initialBytes = partFile(model).takeIf(File::isFile)?.length()?.coerceAtMost(model.sizeBytes) ?: 0L
        mutableDownload.value = ModelDownloadState.Downloading(model.id, initialBytes, model.sizeBytes)
        activeJob = scope.launch(ioDispatcher) {
            val job = currentCoroutineContext()
            try {
                fsMutex.withLock { if (!isInstalled(model)) downloadAndVerify(model) }
                refreshInstalled()
                publish(job, ModelDownloadState.Idle)
            } catch (error: DownloadFailedException) {
                publish(job, ModelDownloadState.Failed(model.id, error.reason))
            } catch (_: IOException) {
                publish(job, ModelDownloadState.Failed(model.id, DownloadError.NETWORK))
            }
        }
    }

    /** A cancelled download has nothing more to say about what is on the screen. */
    private fun publish(job: CoroutineContext, state: ModelDownloadState) = synchronized(jobLock) {
        if (job.isActive) mutableDownload.value = state
    }

    fun cancelDownload() {
        val job = activeJob
        activeJob = null
        activeModelId = null
        synchronized(jobLock) {
            job?.cancel()
            mutableDownload.value = ModelDownloadState.Idle
        }
    }

    fun deleteModel(model: DownloadableModel) {
        if (activeModelId == model.id) cancelDownload()
        scope.launch(ioDispatcher) {
            fsMutex.withLock {
                onBeforeDelete(model)
                fileFor(model).delete()
                partFile(model).delete()
                refreshInstalled()
            }
        }
    }

    private fun partFile(model: DownloadableModel): File = File(modelsDir, "${model.fileName}.part")

    private fun scanInstalled(): Set<String> =
        models.filter(::isInstalled).map(DownloadableModel::id).toSet()

    private suspend fun downloadAndVerify(model: DownloadableModel) {
        modelsDir.mkdirs()
        val part = partFile(model)
        var existing = if (part.isFile) part.length() else 0L
        if (existing > model.sizeBytes) {
            part.delete()
            existing = 0L
        }

        val needed = (model.installedBytes - existing).coerceAtLeast(0L) + SPACE_MARGIN_BYTES
        if (availableBytes(modelsDir) < needed) {
            throw DownloadFailedException(DownloadError.NO_SPACE)
        }

        if (existing < model.sizeBytes) {
            streamToPart(model, part, existing)
        }

        val job = currentCoroutineContext()
        publish(job, ModelDownloadState.Verifying(model.id))
        val actualHash = sha256(part)
        if (!actualHash.equals(model.sha256, ignoreCase = true) || part.length() != model.sizeBytes) {
            part.delete()
            throw DownloadFailedException(DownloadError.VERIFICATION_FAILED)
        }

        // Either Cancel comes first and nothing is installed, or the model is there before it.
        synchronized(jobLock) {
            job.ensureActive()
            install(part, fileFor(model))
        }
    }

    private fun install(part: File, dest: File) {
        if (dest.exists() && !dest.delete()) {
            throw DownloadFailedException(DownloadError.NETWORK)
        }
        if (!part.renameTo(dest)) {
            part.copyTo(dest, overwrite = true)
            part.delete()
        }
    }

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    private suspend fun streamToPart(model: DownloadableModel, part: File, existing: Long) = coroutineScope {
        val job = currentCoroutineContext()
        val activeConn = AtomicReference<HttpURLConnection?>(null)
        val closer = launch(ioDispatcher, start = CoroutineStart.ATOMIC) {
            try {
                awaitCancellation()
            } finally {
                activeConn.getAndSet(null)?.disconnect()
            }
        }
        try {
            runInterruptible(ioDispatcher) {
                val connection = openFollowingRedirects(model.downloadUrl, existing, activeConn)
                val status = connection.responseCode
                if (status == HTTP_RANGE_NOT_SATISFIABLE) {
                    part.delete()
                    throw DownloadFailedException(DownloadError.NETWORK)
                }
                val append = existing > 0L && status == HttpURLConnection.HTTP_PARTIAL
                if (status != HttpURLConnection.HTTP_OK && !append) {
                    throw DownloadFailedException(DownloadError.NETWORK)
                }
                var downloaded = if (append) existing else 0L
                val total = model.sizeBytes
                publish(job, ModelDownloadState.Downloading(model.id, downloaded, total))

                connection.inputStream.use { input ->
                    FileOutputStream(part, append).use { output ->
                        val buffer = ByteArray(BUFFER_BYTES)
                        var lastPublished = 0L
                        while (true) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedException()
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (downloaded + read > model.sizeBytes) {
                                part.delete()
                                throw DownloadFailedException(DownloadError.VERIFICATION_FAILED)
                            }
                            output.write(buffer, 0, read)
                            downloaded += read
                            if (downloaded - lastPublished >= PROGRESS_STEP_BYTES || downloaded == total) {
                                lastPublished = downloaded
                                publish(job, ModelDownloadState.Downloading(model.id, downloaded, total))
                            }
                        }
                        output.fd.sync()
                    }
                }
            }
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            throw error
        } finally {
            closer.cancel()
        }
    }

    private fun openFollowingRedirects(
        initialUrl: String,
        rangeStart: Long,
        activeConn: AtomicReference<HttpURLConnection?>,
    ): HttpURLConnection {
        var current = initialUrl
        repeat(MAX_REDIRECTS + 1) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            checkAllowedUrl(current)
            val connection = openConnection(current).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                instanceFollowRedirects = false
                if (rangeStart > 0L) setRequestProperty("Range", "bytes=$rangeStart-")
            }
            activeConn.set(connection)
            val code = connection.responseCode
            if (code in REDIRECT_CODES) {
                val location = connection.getHeaderField("Location")
                activeConn.compareAndSet(connection, null)
                connection.disconnect()
                if (location.isNullOrBlank()) throw DownloadFailedException(DownloadError.NETWORK)
                current = URL(URL(current), location).toString()
            } else {
                return connection
            }
        }
        throw DownloadFailedException(DownloadError.NETWORK)
    }

    private fun checkAllowedUrl(urlString: String) {
        val parsed = URL(urlString)
        val https = parsed.protocol.equals("https", ignoreCase = true)
        val testLoopback = allowLoopbackHttp &&
            parsed.protocol.equals("http", ignoreCase = true) &&
            (parsed.host == "127.0.0.1" || parsed.host == "localhost")
        if (!https && !testLoopback) {
            throw DownloadFailedException(DownloadError.NETWORK)
        }
    }

    private class DownloadFailedException(val reason: DownloadError) : IOException(reason.name)

    private companion object {
        const val BUFFER_BYTES = 64 * 1024
        const val PROGRESS_STEP_BYTES = 512 * 1024L
        const val SPACE_MARGIN_BYTES = 32L * 1024 * 1024
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
        const val MAX_REDIRECTS = 5
        const val HTTP_RANGE_NOT_SATISFIABLE = 416
        val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}

private suspend fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    FileInputStream(file).use { input ->
        while (true) {
            currentCoroutineContext().ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
