package com.kylian.dictation

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.kylian.dictation.cleanup.Tone
import com.kylian.dictation.local.ParakeetModel
import com.kylian.dictation.session.DictationSettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class EngineMode(val wire: String) {
    ON_DEVICE("on_device"),
    REMOTE("remote"),
}

data class Settings(
    val engineMode: EngineMode,
    val localModelId: String,
    val serverUrl: String?,
    val language: String?,
    val startOnSwitch: Boolean,
    val cleanUp: Boolean,
    val tone: Tone,
    /** The tones that write capitals. Each one remembers this, because very casual is mostly used without. */
    val capitalizedTones: Set<Tone>,
) {
    val capitals: Boolean get() = tone in capitalizedTones
    val localModel: ParakeetModel get() = ParakeetModel.byId(localModelId)
    val dictation get() = DictationSettings(language)
}

class Preferences(context: Context) {
    private val store: SharedPreferences = context.getSharedPreferences("kylian", Context.MODE_PRIVATE)
    private val mutableSettings = MutableStateFlow(read())
    val settings: StateFlow<Settings> = mutableSettings.asStateFlow()

    fun update(change: (Settings) -> Settings) {
        val next = change(mutableSettings.value)
        store.edit {
            putString(ENGINE_MODE, next.engineMode.wire)
            putString(LOCAL_MODEL_ID, next.localModelId)
            putString(SERVER_URL, next.serverUrl)
            putString(LANGUAGE, next.language)
            putBoolean(START_ON_SWITCH, next.startOnSwitch)
            putBoolean(CLEAN_UP, next.cleanUp)
            putString(TONE, next.tone.wire)
            for (tone in Tone.entries) putBoolean(CAPITALS + tone.wire, tone in next.capitalizedTones)
        }
        mutableSettings.value = next
    }

    /**
     * True while Kylian is the selected keyboard. If it is still set when the keyboard starts, the
     * system restarted Kylian and nobody switched to it, so it must not start listening by itself.
     */
    var keyboardSelected: Boolean
        get() = store.getBoolean(KEYBOARD_SELECTED, false)
        set(value) = store.edit { putBoolean(KEYBOARD_SELECTED, value) }

    private fun read(): Settings {
        val serverUrl = store.getString(SERVER_URL, null)
        // Fresh installs default to on-device; upgrades that already saved a server keep using it.
        val engineMode = when (store.getString(ENGINE_MODE, null)) {
            EngineMode.ON_DEVICE.wire -> EngineMode.ON_DEVICE
            EngineMode.REMOTE.wire -> EngineMode.REMOTE
            else -> if (serverUrl != null) EngineMode.REMOTE else EngineMode.ON_DEVICE
        }
        return Settings(
            engineMode = engineMode,
            localModelId = ParakeetModel.byId(store.getString(LOCAL_MODEL_ID, null)).id,
            serverUrl = serverUrl,
            language = store.getString(LANGUAGE, null),
            startOnSwitch = store.getBoolean(START_ON_SWITCH, true),
            cleanUp = store.getBoolean(CLEAN_UP, true),
            tone = store.getString(TONE, null).let { saved -> Tone.entries.find { it.wire == saved } } ?: Tone.FORMAL,
            capitalizedTones = Tone.entries.filter { store.getBoolean(CAPITALS + it.wire, it.capitalizes) }.toSet(),
        )
    }

    private companion object {
        const val ENGINE_MODE = "engine_mode"
        const val LOCAL_MODEL_ID = "local_model_id"
        const val SERVER_URL = "server_url"
        const val LANGUAGE = "language"
        const val START_ON_SWITCH = "start_on_switch"
        const val CLEAN_UP = "clean_up"
        const val TONE = "tone"

        /** Followed by the tone. */
        const val CAPITALS = "capitals_"
        const val KEYBOARD_SELECTED = "keyboard_selected"
    }
}
