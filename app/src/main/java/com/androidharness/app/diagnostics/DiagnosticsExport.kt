package com.androidharness.app.diagnostics

import com.androidharness.app.tools.SecretRedactor

/**
 * The one file a person attaches to a bug report.
 *
 * It is assembled from facts the app already holds and then passed through [SecretRedactor] as
 * a whole, so a crash stack trace, a tool name or a provider message that happens to carry a
 * token is scrubbed before the text exists on disk. No chat content is read at all: nothing
 * here queries messages.
 */
internal object DiagnosticsExport {

    /** Runs the assembled report through the app's redactor. Pure, so it can be tested. */
    fun redact(report: String): String = SecretRedactor.redact(report)

    fun render(
        snapshot: DiagnosticsSnapshot,
        providerLabel: String,
        providerState: HealthState,
        providerDetail: String,
        agentLabel: String,
        agentState: AgentState,
        agentDetail: String,
        backgroundSummary: List<String>,
        crashExcerpts: List<String>,
        recentLogs: String,
    ): String = buildString {
        appendLine("CODIFFIA HARNESS diagnostics")
        appendLine("Generated: ${snapshot.appVersion} (${snapshot.versionCode})")
        appendLine()

        appendLine("[Application]")
        appendLine("App: ${snapshot.appVersion} (${snapshot.versionCode})")
        appendLine("Android: ${snapshot.androidVersion}")
        appendLine("Database version: ${snapshot.databaseVersion}")
        appendLine("RAM free/total: ${DiagnosticsCollector.gb(snapshot.availableRamBytes)} / ${DiagnosticsCollector.gb(snapshot.totalRamBytes)}")
        appendLine("Storage free/total: ${DiagnosticsCollector.gb(snapshot.freeStorageBytes)} / ${DiagnosticsCollector.gb(snapshot.totalStorageBytes)}")
        appendLine()

        appendLine("[Crash reports]")
        appendLine("Stored: ${snapshot.crashCount}")
        appendLine("Latest: ${snapshot.latestCrashAt?.let { java.util.Date(it).toString() } ?: "none"}")
        crashExcerpts.forEach { excerpt ->
            appendLine("---")
            // Each excerpt is already bounded when it is read; the stack trace is what matters.
            appendLine(excerpt.take(4_000))
        }
        appendLine()

        appendLine("[AI provider]")
        appendLine("State: $providerState ($providerLabel)")
        appendLine("Detail: $providerDetail")
        appendLine()

        appendLine("[Agent]")
        appendLine("State: $agentState ($agentLabel)")
        appendLine("Detail: $agentDetail")
        appendLine()

        appendLine("[Tools, last ${DiagnosticsCollector.WINDOW_DAYS} days]")
        if (snapshot.toolRows.isEmpty()) appendLine("No tool calls recorded.")
        snapshot.toolRows.forEach { row ->
            appendLine("${row.toolName}: ${row.calls} calls, ${row.failures} failed")
        }
        if (snapshot.slowest.isNotEmpty()) {
            appendLine("Slowest:")
            snapshot.slowest.forEach { appendLine("  ${it.toolName} (${it.operation}) ${formatDuration(it.durationMs)}") }
        }
        appendLine()

        appendLine("[Background processes]")
        if (backgroundSummary.isEmpty()) appendLine("None.")
        backgroundSummary.forEach { appendLine(it) }
        appendLine()

        appendLine("[Recent provider log]")
        appendLine(recentLogs.ifBlank { "No provider log entries." }.take(4_000))
        appendLine()
        append("Credential-like values were redacted before this file was written.")
    }
}
