package com.kylian.dictation.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.kylian.dictation.KylianApp
import com.kylian.dictation.R
import com.kylian.dictation.api.ApiException
import com.kylian.dictation.api.HistoryDetail
import com.kylian.dictation.api.HistoryItem
import com.kylian.dictation.api.UnreachableException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private const val PAGE_SIZE = 50

@Composable
fun HistoryScreen(app: KylianApp, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val settings by app.preferences.settings.collectAsState()
    var resumes by remember { mutableIntStateOf(0) }
    var items by remember { mutableStateOf<List<HistoryItem>?>(null) }
    var total by remember { mutableStateOf(0L) }
    var loading by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    var open by remember { mutableStateOf<HistoryDetail?>(null) }
    val unreachable = stringResource(R.string.history_unreachable)

    /** Runs one store request at a time and turns any failure into a message. */
    fun request(work: suspend () -> Unit) {
        if (loading) return
        loading = true
        scope.launchReporting(unreachable, { problem = it }, { loading = false }, work)
    }

    fun load(offset: Int) = request {
        val page = app.historyStore.history(PAGE_SIZE, offset)
        val known = if (offset == 0) emptyList() else items.orEmpty()
        items = (known + page.items).distinctBy(HistoryItem::id)
        total = page.total
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    LaunchedEffect(resumes, settings.engineMode, settings.serverUrl) {
        items = null
        total = 0L
        problem = null
        loading = true
        try {
            val page = app.historyStore.history(PAGE_SIZE, 0)
            items = page.items.distinctBy(HistoryItem::id)
            total = page.total
        } catch (_: UnreachableException) {
            problem = unreachable
        } catch (error: ApiException) {
            problem = error.message
        } finally {
            loading = false
        }
    }

    PullToRefreshBox(isRefreshing = loading, onRefresh = { load(0) }, modifier = modifier.fillMaxSize()) {
        val shown = items
        LazyColumn(Modifier.fillMaxSize()) {
            item {
                Text(
                    stringResource(R.string.tab_history),
                    style = MaterialTheme.typography.headlineLarge,
                    modifier = Modifier.padding(start = 16.dp, top = 24.dp, bottom = 8.dp),
                )
            }
            val notice = problem
            if (notice != null || shown?.isEmpty() == true) {
                item {
                    Box(Modifier.fillParentMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        Text(notice ?: stringResource(R.string.history_empty), textAlign = TextAlign.Center)
                    }
                }
            }
            items(shown.orEmpty(), key = HistoryItem::id) { item ->
                HistoryRow(item) { request { open = app.historyStore.historyDetail(item.id) } }
            }
            if (shown != null && shown.size < total) {
                item {
                    TextButton(onClick = { load(shown.size) }, modifier = Modifier.padding(8.dp)) {
                        Text(stringResource(R.string.history_more))
                    }
                }
            }
        }
    }

    open?.let { detail ->
        HistoryDialog(
            detail = detail,
            busy = loading,
            onDismiss = { open = null },
            onCopy = {
                app.copyToClipboard(detail.finalText.ifBlank { detail.rawText })
                open = null
            },
            onDelete = {
                request {
                    app.historyStore.deleteHistory(detail.id)
                    items = items?.filterNot { it.id == detail.id }
                    total--
                    open = null
                }
            },
            onRetry = {
                request {
                    open = app.historyStore.regenerate(detail.id)
                    items = app.historyStore.history(PAGE_SIZE, 0).items
                }
            },
        )
    }
}

private fun CoroutineScope.launchReporting(
    unreachable: String,
    onProblem: (String?) -> Unit,
    onDone: () -> Unit,
    work: suspend () -> Unit,
) = launch {
    try {
        work()
        onProblem(null)
    } catch (_: UnreachableException) {
        onProblem(unreachable)
    } catch (error: ApiException) {
        onProblem(error.message)
    } finally {
        onDone()
    }
}

@Composable
private fun HistoryRow(item: HistoryItem, onClick: () -> Unit) {
    val time = remember(item.createdAt) {
        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
            .format(Instant.parse(item.createdAt).atZone(ZoneId.systemDefault()))
    }
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        headlineContent = { Text(item.preview, maxLines = 3, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Text(if (item.composeFailed) stringResource(R.string.history_compose_failed, time) else time)
        },
    )
}

@Composable
private fun HistoryDialog(
    detail: HistoryDetail,
    busy: Boolean,
    onDismiss: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit,
    onRetry: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        text = {
            SelectionContainer {
                Column(
                    Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (detail.finalText.isNotBlank()) Text(detail.finalText, style = MaterialTheme.typography.bodyLarge)
                    if (detail.finalText != detail.rawText) {
                        Text(stringResource(R.string.history_heard), style = MaterialTheme.typography.labelMedium)
                        Text(detail.rawText)
                    }
                }
            }
        },
        confirmButton = {
            if (detail.composeFailed) {
                TextButton(onClick = onRetry, enabled = !busy) { Text(stringResource(R.string.history_retry)) }
            }
            TextButton(onClick = onCopy) { Text(stringResource(android.R.string.copy)) }
        },
        dismissButton = {
            TextButton(onClick = onDelete, enabled = !busy) { Text(stringResource(R.string.history_delete)) }
        },
    )
}
