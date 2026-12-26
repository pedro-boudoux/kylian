package com.kylian.dictation.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.kylian.dictation.EngineMode
import com.kylian.dictation.KylianApp
import com.kylian.dictation.R
import com.kylian.dictation.api.ApiException
import com.kylian.dictation.api.UnreachableException
import com.kylian.dictation.api.UnsupportedException
import com.kylian.dictation.api.Vocabulary
import com.kylian.dictation.api.VocabularyTerm
import kotlinx.coroutines.launch

@Composable
fun DictionaryScreen(app: KylianApp, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val settings by app.preferences.settings.collectAsState()
    var resumes by remember { mutableIntStateOf(0) }
    var vocabulary by remember { mutableStateOf<Vocabulary?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var draft by rememberSaveable { mutableStateOf("") }
    var draftProblem by remember { mutableStateOf<String?>(null) }
    var editingId by rememberSaveable { mutableStateOf<String?>(null) }
    var editProblem by remember { mutableStateOf<String?>(null) }

    val unsupported = stringResource(R.string.dictionary_unsupported)
    val unreachable = stringResource(R.string.dictionary_unreachable)

    /** Returns whether the request worked, and explains it on the screen if not. */
    suspend fun attempt(request: suspend () -> Unit, onRefused: (String) -> Unit): Boolean {
        try {
            request()
            problem = null
            return true
        } catch (error: ApiException) {
            onRefused(error.message)
        } catch (_: UnsupportedException) {
            problem = unsupported
        } catch (_: UnreachableException) {
            problem = unreachable
        }
        return false
    }

    /** Makes a change, then shows the list as the store has it. */
    fun update(change: suspend () -> Unit = {}, onRefused: (String) -> Unit = {}, onSuccess: () -> Unit = {}) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                if (attempt(change, onRefused)) {
                    onSuccess()
                    attempt({ vocabulary = app.vocabularyStore.vocabulary() }, onRefused = { problem = it })
                }
            } finally {
                busy = false
            }
        }
    }

    fun add() {
        val submitted = draft
        if (submitted.isBlank()) return
        update(
            change = { app.vocabularyStore.addTerms(submitted) },
            onRefused = { draftProblem = it },
            // Something typed in the meantime is the next word.
            onSuccess = { if (draft == submitted) draft = "" },
        )
    }

    fun edit(change: suspend () -> Unit) =
        update(change, onRefused = { editProblem = it }, onSuccess = { editingId = null })

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    LaunchedEffect(resumes, settings.engineMode, settings.serverUrl) {
        problem = null
        vocabulary = null
        attempt({ vocabulary = app.vocabularyStore.vocabulary() }, onRefused = { problem = it })
    }

    val explanation = if (settings.engineMode == EngineMode.ON_DEVICE) {
        R.string.dictionary_explanation_local
    } else {
        R.string.dictionary_explanation
    }

    LazyColumn(modifier.fillMaxSize().imePadding()) {
        item {
            Text(
                stringResource(R.string.tab_dictionary),
                style = MaterialTheme.typography.headlineLarge,
                modifier = Modifier.padding(start = 16.dp, top = 24.dp, bottom = 8.dp),
            )
            Text(stringResource(explanation), Modifier.padding(horizontal = 16.dp))
            Row(Modifier.fillMaxWidth().padding(16.dp)) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = {
                        draft = it
                        draftProblem = null
                    },
                    label = { Text(stringResource(R.string.dictionary_label)) },
                    maxLines = 6,
                    isError = draftProblem != null,
                    supportingText = draftProblem?.let { { Text(it) } },
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { add() }),
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = ::add,
                    enabled = !busy && draft.isNotBlank(),
                    modifier = Modifier.padding(start = 12.dp, top = 12.dp),
                ) { Text(stringResource(R.string.dictionary_add)) }
            }
        }
        problem?.let {
            item { Text(it, Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.error) }
        }
        vocabulary?.let { known ->
            // Typing also narrows the list, which shows whether a word is already there.
            items(known.terms.filter { it.term.contains(draft.trim(), ignoreCase = true) }, key = VocabularyTerm::id) {
                ListItem(
                    headlineContent = { Text(it.term) },
                    modifier = Modifier.clickable {
                        editingId = it.id
                        editProblem = null
                    },
                )
            }
            item {
                Text(
                    stringResource(R.string.dictionary_usage, known.terms.size, known.limit),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(16.dp),
                )
            }
        }
    }

    vocabulary?.terms?.find { it.id == editingId }?.let { term ->
        EditTermDialog(
            term = term,
            problem = editProblem ?: problem,
            enabled = !busy,
            onSave = { text -> edit { app.vocabularyStore.changeTerm(term.id, text) } },
            onDelete = { edit { app.vocabularyStore.deleteTerm(term.id) } },
            onDismiss = { editingId = null },
        )
    }
}

/** Stays open until the change is saved, so a refused one can be corrected. */
@Composable
private fun EditTermDialog(
    term: VocabularyTerm,
    problem: String?,
    enabled: Boolean,
    onSave: (String) -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    var text by rememberSaveable(term.id) { mutableStateOf(term.term) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dictionary_edit)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                isError = problem != null,
                supportingText = problem?.let { { Text(it) } },
            )
        },
        confirmButton = {
            TextButton(onClick = { onSave(text.trim()) }, enabled = enabled && text.isNotBlank()) {
                Text(stringResource(R.string.dictionary_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDelete, enabled = enabled) { Text(stringResource(R.string.history_delete)) }
        },
    )
}
