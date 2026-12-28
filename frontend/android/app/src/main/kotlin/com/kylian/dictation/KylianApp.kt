package com.kylian.dictation

import android.app.ActivityManager
import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import com.kylian.dictation.api.ApiException
import com.kylian.dictation.api.DictationBackend
import com.kylian.dictation.api.HistoryStore
import com.kylian.dictation.api.KylianApi
import com.kylian.dictation.api.VocabularyStore
import com.kylian.dictation.api.Writer
import com.kylian.dictation.audio.MicrophoneCapture
import com.kylian.dictation.cleanup.LiveCleanup
import com.kylian.dictation.local.LocalDatabase
import com.kylian.dictation.local.LocalHistoryStore
import com.kylian.dictation.local.LocalVocabularyStore
import com.kylian.dictation.local.ModelManager
import com.kylian.dictation.local.NativeParakeet
import com.kylian.dictation.local.OnDeviceBackend
import com.kylian.dictation.local.ParakeetEngine
import com.kylian.dictation.local.ParakeetModel
import com.kylian.dictation.local.WriterModel
import com.kylian.dictation.session.DictationController
import com.kylian.dictation.writer.PhoneWriter
import com.kylian.dictation.writer.WriterFiles
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import java.io.File

class KylianApp : Application() {
    /** For work that must finish even if the screen that started it is gone. */
    val scope = MainScope()
    val preferences by lazy { Preferences(this) }

    val localDatabase by lazy { LocalDatabase(this) }
    val localVocabulary by lazy { LocalVocabularyStore(localDatabase) }
    val localHistory by lazy { LocalHistoryStore(localDatabase) }

    @Volatile private var engineCreated = false

    val modelManager: ModelManager by lazy {
        ModelManager(
            modelsDir = File(noBackupFilesDir, "models"),
            scope = scope,
            onBeforeDelete = { model ->
                if (engineCreated) parakeetEngine.unloadIfLoaded(modelManager.fileFor(model))
            },
        )
    }

    val parakeetEngine: ParakeetEngine by lazy {
        engineCreated = true
        ParakeetEngine(
            scope = scope,
            selectedModelFile = { modelManager.installedFile(preferences.settings.value.localModel) },
        )
    }

    private var writerCreated = false
    private val phoneWriter by lazy {
        writerCreated = true
        PhoneWriter(this, scope)
    }

    /** Separate from [modelManager], so both downloads can run at the same time. */
    val writerManager: ModelManager by lazy {
        ModelManager(
            modelsDir = WriterFiles.directory(this),
            scope = scope,
            models = listOf(WriterModel),
            onBeforeDelete = { WriterFiles.cache(this).deleteRecursively() },
        )
    }

    val downloads: List<DownloadJob.Download> by lazy {
        ParakeetModel.entries.map { DownloadJob.Download(it, modelManager) } +
            DownloadJob.Download(WriterModel, writerManager)
    }

    /** The model needs more memory than smaller phones can spare next to the app being typed in. */
    val canRunWriter: Boolean by lazy {
        val memory = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        memory.advertisedMem >= WRITER_MIN_MEMORY && NativeParakeet.isCpuSupported()
    }

    val writesOnThisPhone: Boolean get() = canRunWriter && writerManager.isInstalled(WriterModel)

    /** What writes AI Compose requests that this phone transcribed. This phone goes first: nothing leaves it. */
    private val writer: Writer get() = if (writesOnThisPhone) phoneWriter else api
    val canCompose: Boolean get() = writesOnThisPhone || preferences.settings.value.serverUrl != null

    private fun startCleanup(): LiveCleanup {
        val settings = preferences.settings.value
        return LiveCleanup(
            scope = scope,
            tone = settings.tone,
            capitals = settings.capitals,
            removesFillers = settings.cleanUp,
            model = if (settings.cleanUp && writesOnThisPhone) phoneWriter else null,
            vocabulary = localVocabulary::snapshot,
        )
    }

    /** Loads the model for the next dictation, while nobody is waiting for it. */
    suspend fun prepareWriter() {
        if (!isOnDevice || !writesOnThisPhone) return
        try {
            if (preferences.settings.value.cleanUp) phoneWriter.prepareCleanup() else phoneWriter.canWrite()
        } catch (_: ApiException) {
            // The dictation tries again.
        }
    }

    fun deleteWriter() {
        if (writerCreated) phoneWriter.release()
        writerManager.deleteModel(WriterModel)
    }

    val localBackend by lazy {
        OnDeviceBackend(
            engine = parakeetEngine,
            isReady = { modelManager.isInstalled(preferences.settings.value.localModel) },
            isCpuSupported = { parakeetEngine.isCpuSupported },
            vocabularySnapshot = localVocabulary::snapshot,
            saveHistory = localHistory::record,
        )
    }

    val api get() = KylianApi(preferences.settings.value.serverUrl)
    val isOnDevice: Boolean get() = preferences.settings.value.engineMode == EngineMode.ON_DEVICE

    val isReadyToDictate: Boolean
        get() = if (isOnDevice) {
            NativeParakeet.isCpuSupported() && modelManager.isInstalled(preferences.settings.value.localModel)
        } else {
            preferences.settings.value.serverUrl != null
        }

    fun releaseOnDeviceEngine() {
        if (engineCreated) parakeetEngine.unloadAsync()
    }

    val backend: DictationBackend get() = if (isOnDevice) localBackend else api
    val vocabularyStore: VocabularyStore get() = if (isOnDevice) localVocabulary else api
    val historyStore: HistoryStore get() = if (isOnDevice) localHistory else api

    val microphone by lazy { MicrophoneCapture(this) }

    /** Lives as long as the process, so a dictation survives the keyboard being closed. */
    val dictation by lazy {
        DictationController(
            scope = scope,
            captureDispatcher = Dispatchers.IO,
            capture = microphone,
            connect = ::backend,
            connectWriter = ::writer,
            startCleanup = ::startCleanup,
            copyToClipboard = ::copyToClipboard,
        )
    }

    /**
     * Android calls this whenever the keyboard closes, not only when memory is short. Parakeet is back within
     * a second, but the writing model is not, so that one stays. It has its own process, and Android ends
     * that when it needs the memory.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (engineCreated) parakeetEngine.onTrimMemory(level)
    }

    fun copyToClipboard(text: String) {
        val clip = ClipData.newPlainText(getString(R.string.app_name), text)
        // Dictated text can be private, so keep it out of the system's clipboard preview.
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }

    private companion object {
        /** Phones sold with 8 GB. */
        const val WRITER_MIN_MEMORY = 7_500_000_000L
    }
}
