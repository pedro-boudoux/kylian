package com.kylian.dictation

import android.app.Application
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.PersistableBundle
import com.kylian.dictation.api.DictationBackend
import com.kylian.dictation.api.HistoryStore
import com.kylian.dictation.api.KylianApi
import com.kylian.dictation.api.VocabularyStore
import com.kylian.dictation.audio.MicrophoneCapture
import com.kylian.dictation.local.LocalDatabase
import com.kylian.dictation.local.LocalHistoryStore
import com.kylian.dictation.local.LocalVocabularyStore
import com.kylian.dictation.local.ModelManager
import com.kylian.dictation.local.NativeParakeet
import com.kylian.dictation.local.OnDeviceBackend
import com.kylian.dictation.local.ParakeetEngine
import com.kylian.dictation.session.DictationController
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

    /** Lives as long as the process, so a dictation survives the keyboard being closed. */
    val dictation by lazy {
        DictationController(
            scope = scope,
            captureDispatcher = Dispatchers.IO,
            capture = MicrophoneCapture(this),
            connect = ::backend,
            copyToClipboard = ::copyToClipboard,
        )
    }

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
}
