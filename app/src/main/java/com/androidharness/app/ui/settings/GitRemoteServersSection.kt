package com.androidharness.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidharness.app.AppContainer
import com.androidharness.app.R
import com.androidharness.app.data.env.GitHostKind
import com.androidharness.app.data.env.GitRemoteProfile
import com.androidharness.app.data.env.GitRemoteProfiles
import com.androidharness.app.data.env.GitScheme
import com.androidharness.app.git.GitProviderApi
import com.androidharness.app.git.GitRemoteFormRules
import com.androidharness.app.git.GitRemoteFormState
import com.androidharness.app.ui.common.Button
import com.androidharness.app.ui.common.OutlinedButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The Git servers page: add, edit and remove the accounts git can authenticate
 * against, and check one before trusting it.
 *
 * The list is not reactive state: it is read from the encrypted store on every
 * visit and after every change, because the store is the single source of truth
 * for both the app and the privileged shell tier. Saving a server also re-provisions
 * the toolchain, so the token or key is usable in the very next shell command.
 */
@Composable
internal fun GitRemoteServersSection(container: AppContainer) {
    var profiles by remember { mutableStateOf(container.keys.gitRemoteProfiles()) }
    var editing by remember { mutableStateOf<GitRemoteFormState?>(null) }
    var confirmingDelete by remember { mutableStateOf<GitRemoteProfile?>(null) }
    var status by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun reload() {
        profiles = container.keys.gitRemoteProfiles()
    }

    fun provision(message: (String) -> Unit) {
        scope.launch {
            val done = withContext(Dispatchers.IO) {
                runCatching { container.linuxEnv.materializeGitHub() }
            }
            message(done.fold(
                onSuccess = { "Saved. Git will use it in the next command." },
                onFailure = { "Saved, but the toolchain copy could not be written: ${it.message ?: "unknown error"}" },
            ))
        }
    }

    SettingsPanel(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Git servers", style = MaterialTheme.typography.titleMedium)
            Text(
                "One entry per server. Each keeps its own token or key, so a Gitea token is never offered to " +
                    "another host. Credentials stay in the app's encrypted storage, never in a project or a backup.",
                style = MaterialTheme.typography.bodySmall,
            )

            if (profiles.isEmpty()) {
                Text("No other Git server yet. GitHub is configured on its own page.", style = MaterialTheme.typography.bodySmall)
            }
            for (profile in profiles) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text(profile.label, style = MaterialTheme.typography.bodyMedium)
                        val address = when (profile.scheme) {
                            GitScheme.HTTPS -> "https://${profile.host}${profile.port?.let { ":$it" } ?: ""}"
                            GitScheme.SSH -> "ssh://${profile.username ?: "git"}@${profile.host}${profile.port?.let { ":$it" } ?: ""}"
                        }
                        Text(
                            "${profile.kind.name.lowercase()} · $address" +
                                if (container.keys.gitRemoteToken(profile.id) != null) " · token saved" else "",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    TextButton(onClick = {
                        editing = GitRemoteFormState().fromProfile(
                            profile,
                            hasToken = container.keys.gitRemoteToken(profile.id) != null,
                            hasKey = container.keys.gitRemoteKey(profile.id) != null,
                        )
                    }) { Text("Edit") }
                    TextButton(onClick = { confirmingDelete = profile }) { Text("Remove") }
                }
            }

            OutlinedButton(onClick = { editing = GitRemoteFormState() }) { Text("Add a Git server") }

            status?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

            if (checking != null) {
                Text("Checking ${profiles.firstOrNull { it.id == checking }?.label ?: "server"}…", style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    // One place decides what a save writes, because the dialog only reports the form.
    fun save(form: GitRemoteFormState) {
        val reason = GitRemoteFormRules.validationError(form, profiles)
        if (reason != null) {
            status = reason
            return
        }
        val saved = form.toProfile(form.id) ?: run { status = "Check the address and port."; return }
        val secrets = GitRemoteFormRules.secretsToWrite(form)
        runCatching {
            container.keys.putGitRemoteProfiles(profiles.filterNot { it.id == saved.id } + saved)
            secrets.token?.let { container.keys.putGitRemoteToken(saved.id, it) }
            secrets.privateKey?.let { container.keys.putGitRemoteKey(saved.id, it) }
            secrets.knownHosts?.let { container.keys.putGitRemoteKnownHosts(saved.id, it) }
        }.onFailure { status = it.message ?: "Could not save this server."; return }
        reload()
        editing = null
        provision { status = it }
    }

    fun check(form: GitRemoteFormState) {
        val saved = form.toProfile(form.id) ?: run { status = "Check the address and port."; return }
        scope.launch {
            checking = saved.id
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val useToken = form.token.takeIf { it.isNotBlank() }
                        ?: container.keys.gitRemoteToken(saved.id)
                    val api = GitProviderApi(container.httpClient)
                    when {
                        !api.supports(saved) -> "This server has no API to check against. Clone still works over git."
                        useToken.isNullOrBlank() -> "Add a token first."
                        else -> "Connected. ${api.listRepositories(saved, useToken).size} repositories visible to this token."
                    }
                }
            }
            checking = null
            status = result.fold({ it }, { it.message ?: "The check failed." })
        }
    }

    editing?.let { form ->
        GitRemoteDialog(
            initial = form,
            onDismiss = { editing = null },
            onSave = { save(it) },
            onCheck = { check(it) },
        )
    }
}

@Composable
private fun GitRemoteDialog(
    initial: GitRemoteFormState,
    onDismiss: () -> Unit,
    onSave: (GitRemoteFormState) -> Unit,
    onCheck: (GitRemoteFormState) -> Unit,
) {
    var form by remember { mutableStateOf(initial) }
    var error by remember { mutableStateOf<String?>(null) }
    var showToken by remember { mutableStateOf(false) }
    var kindMenu by remember { mutableStateOf(false) }

    val save = {
        val profile = form.toProfile(form.id)
        when {
            profile == null -> error = "Check the address and port first."
            form.label.isBlank() -> error = "Give this server a name."
            else -> {
                // The page owns validation and saving, so the dialog stays a form.
                onSave(form)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (form.isNew) "Add a Git server" else "Edit Git server") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Product: decides the API shape and the token user.
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (kind in GitHostKind.entries) {
                        FilterChip(
                            selected = form.kind == kind,
                            onClick = { form = form.copy(kind = kind) },
                            label = { Text(kind.name.lowercase().replaceFirstChar { it.uppercase() }) },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (scheme in GitScheme.entries) {
                        FilterChip(
                            selected = form.scheme == scheme,
                            onClick = { form = form.copy(scheme = scheme) },
                            label = { Text(if (scheme == GitScheme.HTTPS) "HTTPS" else "SSH") },
                        )
                    }
                }
                OutlinedTextField(
                    value = form.label, onValueChange = { form = form.copy(label = it) },
                    label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = form.host, onValueChange = { form = form.copy(host = it) },
                    label = { Text("Host") },
                    placeholder = { Text("git.example.com") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = form.port, onValueChange = { value -> form = form.copy(port = value.filter { it.isDigit() }) },
                        label = { Text("Port") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = form.username, onValueChange = { form = form.copy(username = it) },
                        label = { Text(if (form.scheme == GitScheme.SSH) "User" else "User (optional)") },
                        singleLine = true, modifier = Modifier.weight(1f),
                    )
                }
                if (form.scheme == GitScheme.HTTPS) {
                    OutlinedTextField(
                        value = form.token, onValueChange = { form = form.copy(token = it) },
                        label = { Text(if (form.hasSavedSecret) "Replace token (leave empty to keep)" else "Access token") },
                        singleLine = true,
                        visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            IconButton(onClick = { showToken = !showToken }) {
                                Icon(
                                    if (showToken) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = null,
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (form.kind == GitHostKind.GITEA || form.kind == GitHostKind.GITLAB || form.kind == GitHostKind.CUSTOM) {
                        OutlinedTextField(
                            value = form.apiBase, onValueChange = { form = form.copy(apiBase = it) },
                            label = { Text("API address (optional)") },
                            placeholder = { Text("https://git.example.com/api/v1") },
                            singleLine = true, modifier = Modifier.fillMaxWidth(),
                        )
                    }
                } else {
                    OutlinedTextField(
                        value = form.privateKey, onValueChange = { form = form.copy(privateKey = it) },
                        label = { Text(if (form.hasSavedSecret) "Replace private key (leave empty to keep)" else "Private key (OpenSSH)") },
                        minLines = 3,
                        visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = form.knownHostKey, onValueChange = { form = form.copy(knownHostKey = it) },
                        label = { Text("Host key fingerprint") },
                        placeholder = { Text("ssh-ed25519 AAAAC3NzaC1lZDI1NTE5...") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "Copy it from the server (ssh-keyscan -t ed25519 host) and compare with the one the server " +
                            "shows. An unverified host is never accepted.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onCheck(form) }) { Text("Check connection") }
                }
            }
        },
        confirmButton = { Button(onClick = save) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_cancel)) } },
    )
}
