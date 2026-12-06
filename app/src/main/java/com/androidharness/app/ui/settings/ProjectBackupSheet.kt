package com.androidharness.app.ui.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidharness.app.AppContainer
import com.androidharness.app.R
import com.androidharness.app.data.backup.ProjectBackupManager
import com.androidharness.app.data.db.ProjectEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Saves one project to a file the user picks, with the content under their control.
 *
 * Every option is off unless the user turns it on, and the archive never leaves the
 * project root: the manager enforces that, this screen only chooses what to ask for.
 */
@Composable
internal fun ProjectBackupSheet(container: AppContainer, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val projects by container.workspace.projects.collectAsStateWithLifecycle(initialValue = emptyList())
    var selected by remember { mutableStateOf<ProjectEntity?>(null) }
    var includeGit by remember { mutableStateOf(true) }
    var includeGitLogs by remember { mutableStateOf(false) }
    var includeCheckpoints by remember { mutableStateOf(true) }
    var includeChats by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }

    // An archive of one project never carries another project's files.
    val manager = remember {
        ProjectBackupManager(
            container.appContext,
            excludedRoots = { other ->
                runCatching {
                    projects.filter { it.id != other.id }.mapNotNull {
                        container.workspace.fsFor(it).shellRoot?.canonicalPath
                    }
                }.getOrDefault(emptyList())
            },
        )
    }

    LaunchedEffect(projects) { if (selected == null) selected = projects.firstOrNull() }

    val options = ProjectBackupManager.ExportOptions(
        includeGit = includeGit,
        includeGitLogs = includeGitLogs,
        includeCheckpoints = includeCheckpoints,
        includeBuildOutput = false,
        includeChats = includeChats,
    )

    val createFile = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri: Uri? ->
        val project = selected
        if (uri == null || project == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            failed = false
            status = null
            try {
                val result = withContext(Dispatchers.IO) {
                    manager.export(project, container.workspace.fsFor(project), uri, options)
                }
                status = buildString {
                    append(container.appContext.getString(R.string.project_backup_done, result.files))
                    if (result.redacted > 0) append("\n").append(container.appContext.getString(R.string.project_backup_redacted))
                }
            } catch (e: Exception) {
                failed = true
                status = e.message ?: container.appContext.getString(R.string.project_backup_failed)
            } finally {
                busy = false
            }
        }
    }

    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.project_backup_title), style = MaterialTheme.typography.titleLarge)
        Text(
            stringResource(R.string.project_backup_hint),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (projects.isEmpty()) {
            Text(stringResource(R.string.project_backup_no_projects), style = MaterialTheme.typography.bodyMedium)
        } else {
            Text(stringResource(R.string.project_backup_project), style = MaterialTheme.typography.labelLarge)
            for (project in projects) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Checkbox(
                        checked = project.id == selected?.id,
                        onCheckedChange = { if (it) selected = project },
                        enabled = !busy,
                    )
                    Text(project.name, modifier = Modifier.weight(1f))
                }
            }
        }

        Text(stringResource(R.string.project_backup_content), style = MaterialTheme.typography.labelLarge)
        Toggle(stringResource(R.string.project_backup_include_git), includeGit, !busy) { includeGit = it }
        Toggle(stringResource(R.string.project_backup_include_git_logs), includeGitLogs, !busy) { includeGitLogs = it }
        Toggle(stringResource(R.string.project_backup_include_checkpoints), includeCheckpoints, !busy) { includeCheckpoints = it }
        Toggle(stringResource(R.string.project_backup_include_chats), includeChats, !busy) { includeChats = it }
        Text(
            stringResource(R.string.project_backup_git_logs_warning),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (busy) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.width(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.project_backup_working), style = MaterialTheme.typography.bodySmall)
            }
        }

        status?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
        }

        Button(
            onClick = {
                val name = selected?.name ?: "project"
                createFile.launch("$name-${System.currentTimeMillis()}.harnessbackup")
            },
            enabled = !busy && selected != null,
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        ) { Text(stringResource(R.string.project_backup_start)) }

        TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.project_backup_close)) }
    }
}

@Composable
private fun Toggle(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Checkbox(checked = checked, onCheckedChange = { if (enabled) onChange(it) }, enabled = enabled)
        Text(label, modifier = Modifier.weight(1f))
    }
}

/** True when [file] can be archived from [root]; kept here so the screen and the manager agree. */
internal fun projectFileAllowed(root: File, file: File): Boolean =
    com.androidharness.app.data.backup.ProjectBackupPaths.inside(root, file)
