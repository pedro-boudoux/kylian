package com.kylian.dictation.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import com.kylian.dictation.KylianApp
import com.kylian.dictation.R

class MainActivity : ComponentActivity() {
    /** An address from a kylian://connect link, waiting for the user to accept it. */
    private var offeredServer by mutableStateOf<String?>(null)

    /** The keyboard asked for the setup screen, whichever screen was open last. */
    private var setupRequested by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) readLink(intent)
        val app = application as KylianApp
        setContent {
            KylianTheme {
                KylianScreens(
                    app,
                    offeredServer,
                    onOfferHandled = { offeredServer = null },
                    setupRequested = setupRequested,
                    onSetupShown = { setupRequested = false },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_SETUP) setupRequested = true
        readLink(intent)
    }

    private fun readLink(intent: Intent) {
        val link = intent.data ?: return
        if (link.scheme != "kylian" || link.host != "connect") return
        // Android replays the last link when it restarts the app, so ignore the server already in use.
        val settings = (application as KylianApp).preferences.settings.value
        offeredServer = link.getQueryParameter("server")?.takeIf {
            settings.engineMode != com.kylian.dictation.EngineMode.REMOTE || it != settings.serverUrl
        }
    }

    companion object {
        const val ACTION_SETUP = "com.kylian.dictation.SETUP"
    }
}

@Composable
private fun KylianTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context),
        content = content,
    )
}

@Composable
private fun KylianScreens(
    app: KylianApp,
    offeredServer: String?,
    onOfferHandled: () -> Unit,
    setupRequested: Boolean,
    onSetupShown: () -> Unit,
) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(setupRequested) {
        if (setupRequested) {
            tab = 0
            onSetupShown()
        }
    }
    Scaffold(
        modifier = Modifier.fillMaxSize(),
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = tab == 0,
                    onClick = { tab = 0 },
                    icon = { Icon(painterResource(R.drawable.ic_mic), contentDescription = null) },
                    label = { Text(stringResource(R.string.tab_dictation)) },
                )
                NavigationBarItem(
                    selected = tab == 1,
                    onClick = { tab = 1 },
                    icon = { Icon(painterResource(R.drawable.ic_dictionary), contentDescription = null) },
                    label = { Text(stringResource(R.string.tab_dictionary)) },
                )
                NavigationBarItem(
                    selected = tab == 2,
                    onClick = { tab = 2 },
                    icon = { Icon(painterResource(R.drawable.ic_history), contentDescription = null) },
                    label = { Text(stringResource(R.string.tab_history)) },
                )
            }
        },
    ) { padding ->
        // Keeps what was typed on a screen while another one is open.
        rememberSaveableStateHolder().SaveableStateProvider(tab) {
            when (tab) {
                0 -> DictationScreen(app, Modifier.padding(padding))
                1 -> DictionaryScreen(app, Modifier.padding(padding))
                else -> HistoryScreen(app, Modifier.padding(padding))
            }
        }
    }
    if (offeredServer != null) {
        ServerDialog(app, offeredServer, forCompose = false, onDismiss = onOfferHandled)
    }
}
