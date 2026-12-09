package com.androidharness.app.ui.diagnostics

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidharness.app.AppContainer
import com.androidharness.app.BuildConfig
import com.androidharness.app.data.AppSettings
import com.androidharness.app.data.BgProcessEntry
import com.androidharness.app.diagnostics.DiagnosticsCollector
import com.androidharness.app.diagnostics.DiagnosticsSnapshot
import com.androidharness.app.diagnostics.HealthState
import com.androidharness.app.diagnostics.LocalCrashSender
import com.androidharness.app.diagnostics.STALL_THRESHOLD_MS
import com.androidharness.app.diagnostics.agentState
import com.androidharness.app.diagnostics.formatDuration
import com.androidharness.app.diagnostics.providerHealth
import com.androidharness.app.diagnostics.stallWarning
import com.androidharness.app.ui.common.AppHeader
import com.androidharness.app.ui.common.Button
import com.androidharness.app.ui.common.OutlinedButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * Where the app says what it is doing, from data it already keeps.
 *
 * Nothing here is new instrumentation: crashes come from the local ACRA sender, timings from
 * `tool_timings`, provider state from the stored provider list, background processes from the
 * existing store. The screen exists so those facts can be read in seconds instead of guessed.
 *
 * Everything is read off the main thread, and every read is wrapped: a diagnostics screen that
 * fails must show less, not crash the app.
 */
@Composable
fun DiagnosticsScreen(container: AppContainer, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by container.settings.settings.collectAsStateWithLifecycle(initialValue = AppSettings())
    val providers by container.providers.providers.collectAsStateWithLifecycle(initialValue = emptyList())
    val running by container.runManager.runningSessionIds.collectAsStateWithLifecycle(initialValue = emptySet())

    var refresh by remember { mutableStateOf(0) }
    var confirmClear by remember { mutableStateOf(false) }
    var openedCrash by remember { mutableStateOf<File?>(null) }
    var exported by remember { mutableStateOf<String?>(null) }

    val snapshot by produceState<DiagnosticsSnapshot?>(initialValue = null, refresh) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                DiagnosticsCollector.snapshot(
                    context = context,
                    db = container.db,
                    versionName = BuildConfig.VERSION_NAME,
                    versionCode = BuildConfig.VERSION_CODE.toLong(),
                )
            }.getOrNull()
        }
    }

    val background by produceState<List<Pair<BgProcessEntry, Boolean>>>(initialValue = emptyList(), refresh) {
        value = withContext(Dispatchers.IO) {
            runCatching { container.backgroundProcesses.listForDisplay() }.getOrDefault(emptyList())
        }
    }

    // The app has no request history table; what it can state as fact is whether a provider is
    // configured, and that is what this line says instead of claiming a connection was tested.
    val providerState = providerHealth(
        configured = providers.isNotEmpty(),
        lastOk = null,
        lastAt = null,
        error = null,
    )
    val agentStatus = agentState(running = running.isNotEmpty(), waiting = false, lastFailed = false)

    Scaffold(topBar = { AppHeader("Diagnostics", subtitle = "Stays on this phone", onBack = onBack) }) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item("master") {
                Block {
                    ToggleRow(
                        "Diagnostics",
                        "Turning this off stops new records. Stored reports are kept.",
                        settings.diagnosticsEnabled,
                    ) { on -> scope.launch { container.settings.setDiagnosticsEnabled(on) } }
                    ToggleRow("Crash reports", "One file per crash, with the stack trace.", settings.diagnosticsCrashReports) { on ->
                        scope.launch { container.settings.setDiagnosticsCrashReports(on) }
                    }
                    ToggleRow("Performance timings", "How long each tool and build took.", settings.diagnosticsTimings) { on ->
                        scope.launch { container.settings.setDiagnosticsTimings(on) }
                    }
                }
            }

            snapshot?.let { snap ->
                item("app") {
                    Block("Application") {
                        Line("Version", "${snap.appVersion} (${snap.versionCode})")
                        Line("Android", snap.androidVersion)
                        Line("RAM free", "${DiagnosticsCollector.gb(snap.availableRamBytes)} of ${DiagnosticsCollector.gb(snap.totalRamBytes)}")
                        Line("Storage free", "${DiagnosticsCollector.gb(snap.freeStorageBytes)} of ${DiagnosticsCollector.gb(snap.totalStorageBytes)}")
                        Line("Database", "version ${snap.databaseVersion}")
                    }
                }

                item("crashes") {
                    Block("Crash reports") {
                        Line("Stored", snap.crashCount.toString())
                        Line("Latest", snap.latestCrashAt?.let { DateFormat.getDateTimeInstance().format(Date(it)) } ?: "none")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { refresh++ }) {
                                Icon(Icons.Outlined.Refresh, null, Modifier.width(18.dp)); Spacer(Modifier.width(6.dp)); Text("Refresh")
                            }
                            OutlinedButton(
                                onClick = { openedCrash = LocalCrashSender.reports(context).firstOrNull() },
                                enabled = snap.crashCount > 0,
                            ) { Text("View latest") }
                            OutlinedButton(onClick = { confirmClear = true }, enabled = snap.crashCount > 0) {
                                Icon(Icons.Outlined.Delete, null, Modifier.width(18.dp)); Spacer(Modifier.width(6.dp)); Text("Delete")
                            }
                        }
                    }
                }

                item("provider") {
                    Block("AI provider") {
                        Line("Configured", providers.size.toString())
                        Line("State", providerState.label())
                        Text(
                            "This app records no request history, so a provider is reported as configured, not as working. Open the provider page to test access.",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                item("agent") {
                    Block("Agent") {
                        Line("State", agentStatus.name.lowercase())
                        Line("Active runs", running.size.toString())
                        Line("Last build", snap.lastBuild?.let { formatDuration(it.durationMs) } ?: "none recorded")
                    }
                }

                item("tools") {
                    Block("Tools, last ${DiagnosticsCollector.WINDOW_DAYS} days") {
                        if (snap.toolRows.isEmpty()) {
                            Text(
                                "No tool calls recorded.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            snap.toolRows.take(8).forEach { row ->
                                Line(row.toolName, "${row.calls} calls · ${row.failures} failed")
                            }
                        }
                        if (snap.slowest.isNotEmpty()) {
                            Text("Slowest", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 4.dp))
                            snap.slowest.forEach { Line(it.toolName, formatDuration(it.durationMs)) }
                        }
                    }
                }

                item("background") {
                    Block("Background processes") {
                        if (background.isEmpty()) {
                            Text(
                                "None.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            background.take(5).forEach { (entry, alive) ->
                                val warning = stallWarning(
                                    running = alive,
                                    lastOutputAt = entry.startedAt.takeIf { it > 0L },
                                    now = System.currentTimeMillis(),
                                    thresholdMs = STALL_THRESHOLD_MS,
                                )
                                Line(entry.command.take(40), warning.reason)
                            }
                        }
                    }
                }

                item("export") {
                    Block("Export") {
                        Text(
                            "One file: versions, crash stack traces, tool timings, provider and agent state. Credentials are redacted before it is written.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Button(
                            onClick = {
                                scope.launch {
                                    val message = withContext(Dispatchers.IO) {
                                        runCatching { container.exportDiagnostics() }
                                            .getOrElse { "Export failed: ${it.message}" }
                                    }
                                    exported = message
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Outlined.Share, null, Modifier.width(18.dp)); Spacer(Modifier.width(8.dp)); Text("Export report")
                        }
                        exported?.let {
                            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Delete crash reports?") },
            text = { Text("Removes the stored crash reports from this phone. Chats, projects and settings are not touched.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    scope.launch {
                        withContext(Dispatchers.IO) { LocalCrashSender.reports(context).forEach { it.delete() } }
                        refresh++
                    }
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }

    openedCrash?.let { file ->
        val text = remember(file) { runCatching { file.readText().take(20_000) }.getOrDefault("Could not read this report.") }
        AlertDialog(
            onDismissRequest = { openedCrash = null },
            title = { Text("Crash report") },
            text = { Text(text, style = MaterialTheme.typography.bodySmall) },
            confirmButton = { TextButton(onClick = { openedCrash = null }) { Text("Close") } },
        )
    }
}

@Composable
private fun Block(title: String? = null, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Card(
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            title?.let { Text(it, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary) }
            content()
        }
    }
}

@Composable
private fun Line(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1.2f))
    }
}

@Composable
private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun HealthState.label(): String = when (this) {
    HealthState.NOT_CONFIGURED -> "not configured"
    HealthState.UNTESTED -> "configured, untested"
    HealthState.WORKING -> "working"
    HealthState.FAILED -> "failed"
    HealthState.OFF -> "off"
    HealthState.UNKNOWN -> "unknown"
}
