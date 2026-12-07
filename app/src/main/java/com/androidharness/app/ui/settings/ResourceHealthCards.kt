package com.androidharness.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.androidharness.app.data.storage.DeviceHealth
import com.androidharness.app.data.storage.HealthLevel
import com.androidharness.app.data.storage.MemoryReading
import com.androidharness.app.data.storage.ResourceHealthRules
import com.androidharness.app.data.storage.SpaceReading
import java.text.DateFormat
import java.util.Date

/**
 * The phone's own numbers, at the top of Storage: memory, free space and what is wrong.
 *
 * These cards only read. Nothing here deletes, cleans or reserves anything; the only
 * actions live in the existing cleanup review below them, which already asks per item.
 */
@Composable
internal fun ResourceHealthCards(health: DeviceHealth, remoteNote: String? = null) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        MemoryCard(health.memory)
        SpaceCard(health.space)
        for (finding in health.findings) FindingRow(finding.level, finding.title, finding.detail, finding.advice)
        if (health.staleBuilds.isNotEmpty()) StaleBuildNotice(health)
        remoteNote?.let { FindingRow(HealthLevel.INFO, "Remote server", it, "This is the SSH server's own reading, not this phone.") }
    }
}

@Composable
private fun MemoryCard(memory: MemoryReading) {
    val unknown = memory.totalBytes <= 0
    ResourceCard("Memory") {
        if (unknown) {
            Text("Android did not report memory usage.", style = MaterialTheme.typography.bodySmall)
            return@ResourceCard
        }
        Text(
            "${ResourceHealthRules.formatBytes(memory.usedBytes)} used of ${ResourceHealthRules.formatBytes(memory.totalBytes)}",
            style = MaterialTheme.typography.bodyMedium,
        )
        LinearProgressIndicator(
            progress = { memory.usedPercent / 100f },
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        )
        Text(
            buildString {
                append("${ResourceHealthRules.formatBytes(memory.availableBytes)} available")
                memory.lowMemoryThreshold?.let { append(" · warning below ${ResourceHealthRules.formatBytes(it)}") }
                if (memory.appHeapLimitBytes != null) {
                    append(" · this app ${memory.appHeapPercent}% of its ${ResourceHealthRules.formatBytes(memory.appHeapLimitBytes)} heap")
                }
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SpaceCard(space: SpaceReading) {
    ResourceCard("Device storage") {
        if (space.totalBytes <= 0) {
            Text("Android did not report free space.", style = MaterialTheme.typography.bodySmall)
            return@ResourceCard
        }
        Text(
            "${ResourceHealthRules.formatBytes(space.freeBytes)} free of ${ResourceHealthRules.formatBytes(space.totalBytes)}",
            style = MaterialTheme.typography.bodyMedium,
        )
        LinearProgressIndicator(
            progress = { space.usedBytes.toFloat() / space.totalBytes },
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        )
        Text(
            "${space.freePercent}% free on the storage apps install to.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun StaleBuildNotice(health: DeviceHealth) {
    val bytes = health.staleBuilds.sumOf { it.bytes }
    ResourceCard("Old build folders") {
        Text(
            "${health.staleBuilds.size} build folder(s), ${ResourceHealthRules.formatBytes(bytes)}. " +
                "Nothing changed inside them for ${ResourceHealthRules.STALE_BUILD_DAYS} days.",
            style = MaterialTheme.typography.bodySmall,
        )
        for (build in health.staleBuilds.take(8)) {
            Text(
                "${build.path}\n${ResourceHealthRules.formatBytes(build.bytes)} · " +
                    "${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(build.modifiedAt))}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        Text(
            "They appear in Review cleanup below, where removing one still needs your approval. " +
                "A build folder that changed recently is never offered.",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

@Composable
private fun FindingRow(level: HealthLevel, title: String, detail: String, advice: String) {
    val color = when (level) {
        HealthLevel.CRITICAL -> MaterialTheme.colorScheme.error
        HealthLevel.WARNING -> MaterialTheme.colorScheme.tertiary
        HealthLevel.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall, color = color)
                Text(detail, style = MaterialTheme.typography.bodySmall)
                Text(advice, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun ResourceCard(title: String, content: @Composable () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            content()
        }
    }
}
