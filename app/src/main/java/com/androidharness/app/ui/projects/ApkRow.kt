package com.androidharness.app.ui.projects

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.androidharness.app.data.apks.StoredApk
import com.androidharness.app.ui.common.Button
import com.androidharness.app.ui.common.TextButton
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * One built APK, on a project: what it is, and the three things a person does with it —
 * install it, share it, or find it on disk.
 *
 * The card states the facts a build produces (name, version, date, size) rather than a
 * summary, because "which APK is this" is the question the card exists to answer.
 *
 * [name] is the app's label when the caller already knows it; otherwise the file name stands
 * in, so a card never invents a title it cannot support.
 */
@Composable
internal fun ApkRow(
    apk: StoredApk,
    onInstall: () -> Unit,
    onFiles: () -> Unit,
    modifier: Modifier = Modifier,
    name: String? = null,
) {
    val context = LocalContext.current
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        name ?: apk.file.name,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        apk.label(),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    apk.variant,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                buildString {
                    append(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(apk.builtAt)))
                    append(" · ").append(formatBytes(apk.sizeBytes))
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onInstall, modifier = Modifier.weight(1f)) { Text("Install") }
                TextButton(onClick = { ApkShare.share(context, apk.file) }) {
                    androidx.compose.material3.Icon(Icons.Outlined.Share, contentDescription = null)
                    Text("  Share")
                }
                TextButton(onClick = onFiles) {
                    androidx.compose.material3.Icon(Icons.Outlined.FolderOpen, contentDescription = null)
                    Text("  Files")
                }
            }
        }
    }
}

/** `1.13 (14)` — the version line a card shows under the name. */
internal fun StoredApk.label(): String = "$versionName ($versionCode)"

/**
 * Hands one APK to whatever app the user picks.
 *
 * The URI comes from the app's FileProvider, whose roots stop at the project's
 * `.harness/apk`, so a receiver holds a grant on this file and nothing beside it.
 */
internal object ApkShare {
    fun share(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.update", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/vnd.android.package-archive"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "Share ${file.name}"))
    }
}

/** Bytes as a person reads them, in the units a build report uses. */
internal fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0)
    else -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}
