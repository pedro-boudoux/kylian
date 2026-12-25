package com.kylian.dictation.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.kylian.dictation.EngineMode
import com.kylian.dictation.KylianApp
import com.kylian.dictation.R
import com.kylian.dictation.api.ApiException
import com.kylian.dictation.api.Health
import com.kylian.dictation.api.KylianApi
import com.kylian.dictation.api.Profile
import com.kylian.dictation.api.ServerAddress
import com.kylian.dictation.api.UnreachableException
import com.kylian.dictation.local.DownloadError
import com.kylian.dictation.local.ModelDownloadState
import com.kylian.dictation.local.NativeParakeet
import com.kylian.dictation.local.ParakeetModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private sealed interface ServerStatus {
    data object NotSet : ServerStatus
    data object Checking : ServerStatus
    data class Connected(val health: Health) : ServerStatus
    data object Unreachable : ServerStatus
}

@Composable
fun DictationScreen(app: KylianApp, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val settings by app.preferences.settings.collectAsState()
    val installedModels by app.modelManager.installedIds.collectAsState()
    val downloadState by app.modelManager.downloadState.collectAsState()

    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        app.modelManager.refreshInstalled()
        resumes++
    }

    var microphoneAllowed by remember { mutableStateOf(context.isGranted(Manifest.permission.RECORD_AUDIO)) }
    var keyboardEnabled by remember { mutableStateOf(context.isKeyboardEnabled()) }
    var status by remember { mutableStateOf<ServerStatus>(ServerStatus.Checking) }
    var profiles by remember { mutableStateOf(emptyList<Profile>()) }
    var editingServer by rememberSaveable { mutableStateOf(false) }
    var managingModels by rememberSaveable { mutableStateOf(false) }
    var microphoneAsked by rememberSaveable { mutableStateOf(false) }

    val onDevice = settings.engineMode == EngineMode.ON_DEVICE
    val cpuSupported = remember { NativeParakeet.isCpuSupported() }
    val selectedModel = settings.localModel
    val modelInstalled = selectedModel.id in installedModels

    LaunchedEffect(resumes, settings.engineMode, settings.serverUrl) {
        microphoneAllowed = context.isGranted(Manifest.permission.RECORD_AUDIO)
        keyboardEnabled = context.isKeyboardEnabled()
        if (settings.engineMode == EngineMode.ON_DEVICE) return@LaunchedEffect
        if (settings.serverUrl == null) {
            status = ServerStatus.NotSet
            return@LaunchedEffect
        }
        if (status !is ServerStatus.Connected) status = ServerStatus.Checking
        status = try {
            val health = app.api.health()
            profiles = app.api.profiles()
            ServerStatus.Connected(health)
        } catch (_: UnreachableException) {
            ServerStatus.Unreachable
        } catch (_: ApiException) {
            ServerStatus.Unreachable
        }
    }

    val askMicrophone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        microphoneAllowed = granted
        // A second refusal is permanent, and only the app's settings page can undo it.
        if (!granted && microphoneAsked) context.openAppSettings()
        microphoneAsked = true
    }

    Column(modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding()) {
        Text(
            stringResource(R.string.app_name),
            style = MaterialTheme.typography.headlineLarge,
            modifier = Modifier.padding(start = 16.dp, top = 24.dp, bottom = 12.dp),
        )

        ModeSelector(
            mode = settings.engineMode,
            onSelect = { next ->
                if (next != settings.engineMode) {
                    app.preferences.update { it.copy(engineMode = next) }
                    if (next == EngineMode.REMOTE) app.releaseOnDeviceEngine()
                }
            },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        )

        if (onDevice) {
            ModelSetupRow(
                model = selectedModel,
                installed = modelInstalled,
                cpuSupported = cpuSupported,
                download = downloadState,
                onStartDownload = { app.modelManager.startDownload(selectedModel) },
                onCancelDownload = { app.modelManager.cancelDownload() },
                onManage = { managingModels = true },
                onSwitchToComputer = {
                    app.preferences.update { it.copy(engineMode = EngineMode.REMOTE) }
                },
            )
        } else {
            SetupRow(
                title = stringResource(R.string.setup_server),
                detail = status.describe(settings.serverUrl),
                done = (status as? ServerStatus.Connected)?.health?.canTranscribe == true,
                action = if (status == ServerStatus.NotSet) stringResource(R.string.server_connect) else null,
                onClick = { editingServer = true },
            )
        }

        SetupRow(
            title = stringResource(R.string.setup_microphone),
            detail = stringResource(
                if (microphoneAllowed) R.string.setup_microphone_done else R.string.setup_microphone_needed,
            ),
            done = microphoneAllowed,
            action = stringResource(R.string.setup_microphone_action),
            onClick = {
                if (microphoneAllowed) {
                    context.openAppSettings()
                } else {
                    askMicrophone.launch(Manifest.permission.RECORD_AUDIO)
                }
            },
        )
        SetupRow(
            title = stringResource(R.string.setup_keyboard),
            detail = stringResource(if (keyboardEnabled) R.string.setup_keyboard_done else R.string.setup_keyboard_needed),
            done = keyboardEnabled,
            action = stringResource(R.string.setup_keyboard_action),
            onClick = { context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) },
        )

        val engineReady = if (onDevice) cpuSupported && modelInstalled else true
        if (keyboardEnabled && microphoneAllowed && engineReady) TryIt()

        HorizontalDivider(Modifier.padding(vertical = 8.dp))

        if (onDevice) {
            // Until there is a model, the download button above is the only thing to do about it.
            if (installedModels.isNotEmpty()) {
                ListItem(
                    modifier = Modifier.clickable { managingModels = true },
                    headlineContent = { Text(stringResource(R.string.model_setting)) },
                    supportingContent = { Text(stringResource(modelDescription(selectedModel))) },
                    trailingContent = {
                        Text(
                            selectedModel.displayName,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    },
                )
            }
            ListItem(
                headlineContent = { Text(stringResource(R.string.language)) },
                supportingContent = { Text(stringResource(R.string.language_parakeet_auto)) },
            )
        } else {
            ProfileRow(profiles, settings.profile) { id -> app.preferences.update { it.copy(profile = id) } }
            LanguageRow(settings.language) { code -> app.preferences.update { it.copy(language = code) } }
        }

        ListItem(
            headlineContent = { Text(stringResource(R.string.start_on_switch)) },
            supportingContent = { Text(stringResource(R.string.start_on_switch_detail)) },
            trailingContent = {
                Switch(
                    checked = settings.startOnSwitch,
                    onCheckedChange = { on -> app.preferences.update { it.copy(startOnSwitch = on) } },
                )
            },
        )
    }

    if (editingServer) {
        ServerDialog(app, settings.serverUrl.orEmpty(), onDismiss = { editingServer = false })
    }
    if (managingModels) {
        ModelDialog(
            selected = selectedModel,
            installedIds = installedModels,
            download = downloadState,
            onSelect = { model -> app.preferences.update { it.copy(localModelId = model.id) } },
            onDownload = { model ->
                // The model in use stays selected, so dictation keeps working during the download.
                if (!modelInstalled) app.preferences.update { it.copy(localModelId = model.id) }
                app.modelManager.startDownload(model)
            },
            onDelete = { model -> app.modelManager.deleteModel(model) },
            onCancelDownload = { app.modelManager.cancelDownload() },
            onDismiss = { managingModels = false },
        )
    }
}

@Composable
private fun ModeSelector(mode: EngineMode, onSelect: (EngineMode) -> Unit, modifier: Modifier = Modifier) {
    val options = listOf(
        EngineMode.ON_DEVICE to stringResource(R.string.mode_on_device),
        EngineMode.REMOTE to stringResource(R.string.mode_computer),
    )
    SingleChoiceSegmentedButtonRow(modifier) {
        options.forEachIndexed { index, (option, label) ->
            SegmentedButton(
                selected = mode == option,
                onClick = { onSelect(option) },
                shape = SegmentedButtonDefaults.itemShape(index = index, count = options.size),
                label = { Text(label) },
            )
        }
    }
}

@Composable
private fun ModelSetupRow(
    model: ParakeetModel,
    installed: Boolean,
    cpuSupported: Boolean,
    download: ModelDownloadState,
    onStartDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onManage: () -> Unit,
    onSwitchToComputer: () -> Unit,
) {
    val downloadingThis = download is ModelDownloadState.Downloading && download.modelId == model.id
    val verifyingThis = download is ModelDownloadState.Verifying && download.modelId == model.id
    val failedThis = download is ModelDownloadState.Failed && download.modelId == model.id

    val detail = when {
        !cpuSupported -> stringResource(R.string.setup_model_unsupported)
        else -> download.describe(model)
            ?: if (installed) {
                stringResource(R.string.setup_model_ready, model.displayName, model.sizeMb)
            } else {
                stringResource(R.string.setup_model_needed, model.sizeMb)
            }
    }

    Column {
        ListItem(
            modifier = Modifier.clickable(enabled = installed && cpuSupported, onClick = onManage),
            headlineContent = { Text(stringResource(R.string.setup_model)) },
            supportingContent = {
                Text(
                    detail,
                    color = if (failedThis || !cpuSupported) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            },
            trailingContent = {
                when {
                    !cpuSupported -> Button(onClick = onSwitchToComputer) {
                        Text(stringResource(R.string.setup_model_use_computer))
                    }
                    downloadingThis -> TextButton(onClick = onCancelDownload) {
                        Text(stringResource(android.R.string.cancel))
                    }
                    verifyingThis -> Unit
                    installed -> Icon(
                        painterResource(R.drawable.ic_check),
                        contentDescription = stringResource(R.string.setup_done),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    else -> Button(onClick = onStartDownload) {
                        Text(stringResource(if (failedThis) R.string.history_retry else R.string.model_download))
                    }
                }
            },
        )
        if (downloadingThis) {
            val progress = if (download.totalBytes > 0) (download.downloadedBytes.toFloat() / download.totalBytes).coerceIn(0f, 1f) else 0f
            LinearProgressIndicator(
                progress = { progress },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )
        } else if (verifyingThis) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
    }
}

/** What a download of [model] is doing, or null when nothing is going on. */
@Composable
private fun ModelDownloadState.describe(model: ParakeetModel): String? = when (this) {
    is ModelDownloadState.Downloading -> if (modelId != model.id) null else {
        val percent = if (totalBytes > 0) (downloadedBytes * 100 / totalBytes).toInt().coerceIn(0, 100) else 0
        stringResource(R.string.setup_model_downloading, percent, downloadedBytes / 1_000_000L, model.sizeMb)
    }
    is ModelDownloadState.Verifying -> if (modelId != model.id) null else stringResource(R.string.setup_model_verifying)
    is ModelDownloadState.Failed -> if (modelId != model.id) null else when (error) {
        DownloadError.NO_SPACE -> stringResource(R.string.setup_model_no_space, model.sizeMb)
        DownloadError.VERIFICATION_FAILED -> stringResource(R.string.setup_model_verify_failed)
        DownloadError.NETWORK -> stringResource(R.string.setup_model_failed)
    }
    ModelDownloadState.Idle -> null
}

@Composable
private fun ModelDialog(
    selected: ParakeetModel,
    installedIds: Set<String>,
    download: ModelDownloadState,
    onSelect: (ParakeetModel) -> Unit,
    onDownload: (ParakeetModel) -> Unit,
    onDelete: (ParakeetModel) -> Unit,
    onCancelDownload: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.model_dialog_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ParakeetModel.entries.forEach { model ->
                    val isInstalled = model.id in installedIds
                    val isDownloading =
                        (download is ModelDownloadState.Downloading && download.modelId == model.id) ||
                            (download is ModelDownloadState.Verifying && download.modelId == model.id)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = isInstalled) {
                                onSelect(model)
                                onDismiss()
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = model == selected && isInstalled,
                            enabled = isInstalled,
                            onClick = {
                                onSelect(model)
                                onDismiss()
                            },
                        )
                        Column(Modifier.weight(1f).padding(start = 4.dp)) {
                            Text(model.displayName, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                stringResource(modelDescription(model)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                download.describe(model) ?: stringResource(
                                    if (isInstalled) R.string.model_downloaded_size else R.string.model_download_size,
                                    model.sizeMb,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        if (isInstalled) {
                            TextButton(onClick = { onDelete(model) }) {
                                Text(stringResource(R.string.history_delete))
                            }
                        } else if (isDownloading) {
                            TextButton(onClick = onCancelDownload) {
                                Text(stringResource(android.R.string.cancel))
                            }
                        } else {
                            TextButton(onClick = { onDownload(model) }) {
                                Text(stringResource(R.string.model_download))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.setup_done)) }
        },
    )
}

private fun modelDescription(model: ParakeetModel): Int = when (model) {
    ParakeetModel.ULTRA -> R.string.model_ultra_detail
    ParakeetModel.V3 -> R.string.model_v3_detail
}

@Composable
private fun ServerStatus.describe(url: String?): String {
    val host = url?.substringAfter("://").orEmpty()
    return when (this) {
        ServerStatus.NotSet -> stringResource(R.string.setup_server_needed)
        ServerStatus.Checking -> stringResource(R.string.setup_server_checking, host)
        ServerStatus.Unreachable -> stringResource(R.string.setup_server_unreachable, host)
        is ServerStatus.Connected -> when {
            !health.canTranscribe ->
                stringResource(R.string.setup_server_degraded, health.missing.joinToString())
            health.canCompose -> stringResource(R.string.setup_server_ready_compose, host)
            else -> stringResource(R.string.setup_server_ready, host)
        }
    }
}

@Composable
private fun SetupRow(title: String, detail: String, done: Boolean, action: String?, onClick: () -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        headlineContent = { Text(title) },
        supportingContent = { Text(detail) },
        trailingContent = {
            if (done) {
                Icon(
                    painterResource(R.drawable.ic_check),
                    contentDescription = stringResource(R.string.setup_done),
                    tint = MaterialTheme.colorScheme.primary,
                )
            } else if (action != null) {
                FilledTonalButton(onClick = onClick) { Text(action) }
            }
        },
    )
}

@Composable
private fun TryIt() {
    var text by rememberSaveable { mutableStateOf("") }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text(stringResource(R.string.try_it)) },
        supportingText = { Text(stringResource(R.string.try_it_detail)) },
        minLines = 3,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun ProfileRow(profiles: List<Profile>, selected: String, onSelect: (String) -> Unit) {
    val current = profiles.firstOrNull { it.id == selected }
    MenuRow(
        title = stringResource(R.string.profile),
        value = current?.name ?: selected.replace('_', ' ').replaceFirstChar(Char::uppercase),
        detail = current?.description,
        options = profiles.map { it.id to it.name },
        onSelect = onSelect,
    )
}

@Composable
private fun LanguageRow(selected: String?, onSelect: (String?) -> Unit) {
    val serverDefault = stringResource(R.string.language_server_default)
    val automatic = stringResource(R.string.language_automatic)
    fun name(code: String?) = when (code) {
        null -> serverDefault
        "auto" -> automatic
        else -> java.util.Locale.forLanguageTag(code).displayLanguage
    }
    MenuRow(
        title = stringResource(R.string.language),
        value = name(selected),
        detail = null,
        options = (listOf(null, "auto") + LANGUAGES).map { it to name(it) },
        onSelect = onSelect,
    )
}

@Composable
private fun <T> MenuRow(
    title: String,
    value: String,
    detail: String?,
    options: List<Pair<T, String>>,
    onSelect: (T) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    ListItem(
        modifier = Modifier.clickable(enabled = options.isNotEmpty()) { open = true },
        headlineContent = { Text(title) },
        supportingContent = detail?.let { { Text(it) } },
        trailingContent = {
            Text(value, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { (option, label) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            open = false
                            onSelect(option)
                        },
                    )
                }
            }
        },
    )
}

/** Checks that an address really is a Kylian backend before saving it. */
@Composable
fun ServerDialog(app: KylianApp, initial: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var text by rememberSaveable(initial) { mutableStateOf(initial) }
    var problem by remember { mutableStateOf<Int?>(null) }
    var attempt by remember { mutableStateOf<ServerAddress?>(null) }
    var localNetworkAllowed by remember { mutableStateOf(context.isLocalNetworkAllowed()) }

    fun giveUp(reason: Int) {
        problem = reason
        attempt = null
    }

    val askLocalNetwork = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) localNetworkAllowed = true else giveUp(R.string.server_local_network)
    }

    LaunchedEffect(attempt, localNetworkAllowed) {
        val address = attempt ?: return@LaunchedEffect
        if (!localNetworkAllowed && withContext(Dispatchers.IO) { address.isOnLocalNetwork() }) {
            askLocalNetwork.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            return@LaunchedEffect
        }
        try {
            KylianApi(address.url).health()
            app.preferences.update { it.copy(engineMode = EngineMode.REMOTE, serverUrl = address.url) }
            app.releaseOnDeviceEngine()
            onDismiss()
        } catch (_: UnreachableException) {
            giveUp(R.string.server_unreachable)
        } catch (_: ApiException) {
            giveUp(R.string.server_unreachable)
        }
    }

    fun submit() {
        problem = null
        attempt = try {
            ServerAddress.parse(text)
        } catch (error: ServerAddress.InvalidAddress) {
            problem = when (error.problem) {
                ServerAddress.Problem.INVALID -> R.string.server_invalid
                ServerAddress.Problem.INSECURE -> R.string.server_insecure
            }
            null
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.server_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.server_explanation))
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        problem = null
                        attempt = null
                    },
                    singleLine = true,
                    label = { Text(stringResource(R.string.server_label)) },
                    placeholder = { Text(stringResource(R.string.server_placeholder)) },
                    isError = problem != null,
                    supportingText = problem?.let { { Text(stringResource(it)) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = ::submit, enabled = attempt == null && text.isNotBlank()) {
                Text(stringResource(if (attempt != null) R.string.server_connecting else R.string.server_connect))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) } },
    )
}

private fun Context.isGranted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

/** The permission only exists from Android 17 on. */
private fun Context.isLocalNetworkAllowed() =
    android.os.Build.VERSION.SDK_INT < 37 || isGranted(Manifest.permission.ACCESS_LOCAL_NETWORK)

private fun Context.isKeyboardEnabled() =
    getSystemService(InputMethodManager::class.java).enabledInputMethodList.any { it.packageName == packageName }

private fun Context.openAppSettings() = startActivity(
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", packageName, null)),
)

/** The languages Whisper handles best. The backend accepts any code its model knows. */
private val LANGUAGES = listOf("en", "es", "fr", "de", "it", "pt", "nl", "pl", "ru", "uk", "tr", "ar", "hi", "zh", "ja", "ko")
