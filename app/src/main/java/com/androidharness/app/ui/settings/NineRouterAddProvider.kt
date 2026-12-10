package com.androidharness.app.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.androidharness.app.R
import com.androidharness.app.router.NineRouterConnection
import com.androidharness.app.router.NineRouterProvider
import com.androidharness.app.ui.common.Button
import com.androidharness.app.ui.common.FilledTonalButton

/**
 * Picking a provider and pasting its key, inside CODIFFIA.
 *
 * Only what 9Router needs is asked for: the provider and its key. The model list comes back
 * from 9Router, so no model id is ever typed here. The key field is a password field and is
 * cleared as soon as the connect attempt returns, so it cannot be read off the screen
 * afterwards or survive a recomposition.
 */
@Composable
internal fun NineRouterAddProvider(
    providers: List<NineRouterProvider>,
    needsSetup: List<NineRouterProvider>,
    busy: Boolean,
    /** Connections 9Router reports, each with its own key and delete actions. */
    connections: List<NineRouterConnection>,
    /** Models one connection serves, or null while the count is unknown. */
    onModelCount: (String) -> Int?,
    onConnect: (NineRouterProvider, String) -> Unit,
    onRefreshModels: () -> Unit,
    onReplaceKey: (NineRouterConnection, String) -> Unit = { _, _ -> },
    onDeleteConnection: (NineRouterConnection) -> Unit = {},
) {
    var search by remember { mutableStateOf("") }
    var chosen by remember { mutableStateOf<NineRouterProvider?>(null) }
    var key by remember { mutableStateOf("") }
    // Which connection's key is being replaced, and the confirm-before-delete target.
    var editingKey by remember { mutableStateOf<NineRouterConnection?>(null) }
    var deleting by remember { mutableStateOf<NineRouterConnection?>(null) }

    val shown = remember(providers, search) {
        com.androidharness.app.router.NineRouterCatalogLoader.search(providers, search)
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        HorizontalDivider()
        Text(stringResource(R.string.nine_router_connect_title), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.nine_router_connect_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        val pick = chosen
        if (pick == null) {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                label = { Text(stringResource(R.string.nine_router_connect_search)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                    shown.take(60).forEach { provider ->
                        Row(
                            Modifier.fillMaxWidth().clickable(enabled = !busy) { chosen = provider; key = "" }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(provider.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(provider.id, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                    if (shown.isEmpty()) {
                        Text(
                            "No provider matches “$search”.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(12.dp),
                        )
                    }
                }
            }
            if (needsSetup.isNotEmpty()) {
                Text(
                    "${stringResource(R.string.nine_router_needs_setup)}: " +
                        needsSetup.take(6).joinToString { it.name } +
                        if (needsSetup.size > 6) " …" else "",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Text(pick.name, style = MaterialTheme.typography.titleSmall)
            pick.note?.let {
                Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            OutlinedTextField(
                value = key,
                onValueChange = { key = it },
                label = { Text(stringResource(R.string.nine_router_connect_key)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(R.string.nine_router_key_note),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onConnect(pick, key.trim()); key = "" },
                    enabled = !busy && key.isNotBlank(),
                    modifier = Modifier.weight(1f),
                ) { Text(stringResource(R.string.nine_router_connect_action)) }
                TextButton(onClick = { chosen = null; key = "" }) {
                    Text(stringResource(R.string.nine_router_connect_cancel))
                }
            }
        }

        if (connections.isNotEmpty()) {
            HorizontalDivider()
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.nine_router_connected),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                FilledTonalButton(onClick = onRefreshModels, enabled = !busy) {
                    Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                }
            }
            connections.forEach { connection ->
                val models = onModelCount(connection.id)
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            listOf(connection.provider, connection.name).filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (models != null) {
                            Text(
                                stringResource(R.string.nine_router_models_count, models),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { editingKey = connection; key = "" }, enabled = !busy) {
                            Text(stringResource(R.string.nine_router_replace_key))
                        }
                        TextButton(onClick = { deleting = connection }, enabled = !busy) {
                            Text(stringResource(R.string.nine_router_delete_connection), color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (editingKey?.id == connection.id) {
                        // A password field, cleared on success, never prefilled: the old key is
                        // not readable here and 9Router does not send it back.
                        OutlinedTextField(
                            value = key,
                            onValueChange = { key = it },
                            label = { Text(stringResource(R.string.nine_router_new_key)) },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { onReplaceKey(connection, key) },
                                enabled = !busy && key.isNotBlank(),
                                modifier = Modifier.weight(1f),
                            ) { Text(stringResource(R.string.nine_router_save_key)) }
                            TextButton(onClick = { editingKey = null; key = "" }) {
                                Text(stringResource(R.string.nine_router_connect_cancel))
                            }
                        }
                        Text(
                            stringResource(R.string.nine_router_replace_key_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .4f))
            }
        } else {
            Text(
                stringResource(R.string.nine_router_no_connections),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    // Deleting a connection is not undoable on 9Router's side, so it is always confirmed and
    // the dialog names exactly what is removed.
    deleting?.let { connection ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.nine_router_delete_connection)) },
            text = {
                Text(
                    stringResource(
                        R.string.nine_router_delete_connection_body,
                        listOf(connection.provider, connection.name).filter { it.isNotBlank() }.joinToString(" · "),
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = { deleting = null; onDeleteConnection(connection) }) {
                    Text(stringResource(R.string.nine_router_delete_connection), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleting = null }) { Text(stringResource(R.string.nine_router_connect_cancel)) }
            },
        )
    }
}
