package com.androidharness.app.agent

import com.androidharness.app.data.db.ToolTimingEntity
import java.util.UUID

/**
 * Records how long each tool call took, so "why is this slow" has an answer from data.
 *
 * The record is written after the tool returns, off the critical path, and holds no arguments
 * and no output: a timing row can never carry a command, a file body or a credential. A row
 * that fails to save is dropped rather than surfaced, because measuring must never break the
 * work it measures.
 */
internal object ToolTiming {

    /** The coarse kind of work a call did, from its tool and arguments, for grouping timings. */
    fun operation(toolName: String, command: String?): String = when {
        toolName == "shell_background" -> "background"
        toolName == "http_request" -> "download"
        toolName == "shell" && command != null && isBuild(command) -> "build"
        toolName == "shell" && command != null && isDownload(command) -> "download"
        toolName == "shell" -> "shell"
        toolName == "read_file" -> "read"
        else -> toolName
    }

    /** A Gradle, Maven or Node build command, the ones that dominate wall time. */
    internal fun isBuild(command: String): Boolean {
        val line = command.lowercase()
        return line.contains("gradlew") || line.contains("gradle ") ||
            line.contains("mvnw") || line.contains("assemble") || line.contains("bundlerelease")
    }

    /** A command that fetches bytes over the network. */
    internal fun isDownload(command: String): Boolean {
        val line = command.lowercase()
        return line.contains("curl ") || line.contains("wget ") || line.contains("git clone")
    }

    /**
     * The row for one finished call.
     *
     * [durationMs] is wall time around the tool, so it includes waiting for the device gate or
     * a lock. That is the time the user actually waited, which is what the table is for.
     */
    fun row(
        sessionId: String,
        toolName: String,
        command: String?,
        durationMs: Long,
        ok: Boolean,
        now: Long = System.currentTimeMillis(),
    ): ToolTimingEntity = ToolTimingEntity(
        id = UUID.randomUUID().toString(),
        sessionId = sessionId,
        toolName = toolName,
        durationMs = durationMs.coerceAtLeast(0),
        ok = ok,
        operation = operation(toolName, command),
        createdAt = now,
    )
}
