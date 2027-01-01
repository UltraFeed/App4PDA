package io.github.ultrafeed.app4pda.feature.settings.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Badge
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import co.touchlab.kermit.Severity
import io.github.ultrafeed.app4pda.R
import io.github.ultrafeed.app4pda.app.shell.ScreenFrame
import io.github.ultrafeed.app4pda.core.LogEntry
import io.github.ultrafeed.app4pda.core.SessionLog
import io.github.ultrafeed.app4pda.core.ui.components.AppSearchField
import io.github.ultrafeed.app4pda.core.ui.components.SectionSwitch
import io.github.ultrafeed.app4pda.core.ui.components.SectionSwitches
import io.github.ultrafeed.app4pda.core.ui.theme.AppLayout
import io.github.ultrafeed.app4pda.data.reports.CrashReports
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@Composable
internal fun DiagnosticsScreen(onBack: () -> Unit, reports: CrashReports, share: (File) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(LogFilter.ALL) }
    val logs by
        remember(query) { logResults(query.trim()) }
            .collectAsStateWithLifecycle(initialValue = LogResults())
    val results: @Composable () -> Unit = {
        LogList(logs, filter) { filter = it }
    }
    val scope = rememberCoroutineScope()
    var sharing by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    ScreenFrame(
        onBack,
        stringResource(R.string.settings_diagnostics),
        actions = {
            TextButton(
                enabled = !sharing,
                onClick = {
                    sharing = true
                    failed = false
                    scope.launch {
                        try {
                            share(reports.shareLog())
                        } catch (_: IOException) {
                            failed = true
                        } finally {
                            sharing = false
                        }
                    }
                },
            ) {
                Text(stringResource(R.string.log_share))
            }
        },
    ) {
        Column(Modifier.fillMaxSize()) {
            AppSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = stringResource(R.string.search),
                onSearch = { query = it },
                modifier = Modifier.padding(horizontal = AppLayout.content),
                results = results,
            )
            if (failed)
                Text(
                    stringResource(R.string.action_failed),
                    Modifier.padding(horizontal = AppLayout.content),
                    color = MaterialTheme.colorScheme.error,
                )
            results()
        }
    }
}

private enum class LogFilter {
    ALL,
    WARNINGS,
    ERRORS,
}

private data class LogResults(
    val matches: List<LogEntry> = emptyList(),
    val warnings: List<LogEntry> = emptyList(),
    val errors: List<LogEntry> = emptyList(),
    val empty: Boolean = true,
    val term: String = "",
)

private fun logResults(term: String, dispatcher: CoroutineDispatcher = Dispatchers.Default) =
    SessionLog.entries.map { entries -> filterLogs(entries, term) }.conflate().flowOn(dispatcher)

private fun filterLogs(entries: List<LogEntry>, term: String): LogResults {
    val matches =
        if (term.isEmpty()) entries
        else entries.filter { it.line().contains(term, ignoreCase = true) }
    val warnings = mutableListOf<LogEntry>()
    val errors = mutableListOf<LogEntry>()
    for (entry in matches) {
        if (entry.severity == Severity.Warn) warnings.add(entry)
        else if (entry.severity >= Severity.Error) errors.add(entry)
    }
    return LogResults(matches, warnings, errors, entries.isEmpty(), term)
}

@Composable
private fun LogList(
    logs: LogResults,
    filter: LogFilter,
    select: (LogFilter) -> Unit,
) {
    val (matches, warnings, errors, empty) = logs
    val visible =
        when (filter) {
            LogFilter.ALL -> matches
            LogFilter.WARNINGS -> warnings
            LogFilter.ERRORS -> errors
        }
    Column(Modifier.fillMaxSize()) {
        SectionSwitches(
            items =
                listOf(
                    SectionSwitch(stringResource(R.string.log_all), matches.size),
                    SectionSwitch(stringResource(R.string.log_warnings), warnings.size),
                    SectionSwitch(
                        stringResource(R.string.log_errors),
                        errors.size,
                        alert = errors.isNotEmpty(),
                    ),
                ),
            selected = filter.ordinal,
            modifier = Modifier.padding(vertical = AppLayout.itemGap),
        ) {
            select(LogFilter.entries[it])
        }
        if (visible.isEmpty()) {
            Text(
                stringResource(if (empty) R.string.log_empty else R.string.log_no_matches),
                Modifier.padding(AppLayout.content),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            val listState = rememberLazyListState()
            val newestId = visible.first().id
            var previousId by remember(logs.term, filter) { mutableLongStateOf(newestId) }
            SideEffect {
                // Override key anchoring before remeasurement only when following the live log.
                if (
                    newestId > previousId &&
                        listState.firstVisibleItemIndex == 0 &&
                        listState.firstVisibleItemScrollOffset == 0
                ) {
                    listState.requestScrollToItem(0)
                }
                previousId = newestId
            }
            LazyColumn(state = listState, contentPadding = AppLayout.listPadding) {
                items(visible, key = { it.id }) { entry ->
                    LogRow(entry)
                    if (entry.id != visible.last().id)
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
}

@Composable
private fun LogRow(entry: LogEntry) {
    val colors = MaterialTheme.colorScheme
    val level =
        when {
            entry.severity >= Severity.Error -> colors.errorContainer
            entry.issue -> colors.tertiaryContainer
            else -> colors.secondaryContainer
        }
    ListItem(
        overlineContent = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AppLayout.itemGap),
            ) {
                Badge(containerColor = level) { Text(entry.severity.name) }
                Text(entry.time, style = MaterialTheme.typography.labelMedium)
            }
        },
        content = { Text(entry.tag, style = MaterialTheme.typography.titleSmall) },
        supportingContent = {
            SelectionContainer {
                Text(entry.message, style = MaterialTheme.typography.bodyMedium)
            }
        },
    )
}
