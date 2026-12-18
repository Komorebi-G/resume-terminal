// SPDX-License-Identifier: GPL-3.0-or-later
package com.briqt.moke.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.terminal.PortForwards
import com.briqt.moke.terminal.PortForwards.Entry
import com.briqt.moke.terminal.PortForwards.Issue
import com.briqt.moke.terminal.PortForwards.Mode
import com.briqt.moke.terminal.PortForwards.Rule
import com.briqt.moke.terminal.PortForwards.Source
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun Mode.label() = when (this) {
    Mode.AUTOMATIC -> R.string.fwd_mode_auto
    Mode.LIST -> R.string.fwd_mode_list
    Mode.OFF -> R.string.fwd_mode_off
}

@Composable
internal fun ForwardModePicker(mode: Mode, onChange: (Mode) -> Unit) {
    RichDropdown(
        label = stringResource(R.string.field_discover_ports),
        selectedId = mode.name,
        options = Mode.entries.map { DropdownOption(it.name, stringResource(it.label())) },
        onSelect = { onChange(Mode.valueOf(it)) },
    )
}

private fun Issue.message() = when (this) {
    Issue.BIND -> R.string.fwd_failed
    Issue.IN_USE -> R.string.fwd_in_use
    Issue.DISCONNECTED -> R.string.fwd_offline
    Issue.PAUSED -> R.string.fwd_paused
    Issue.REMOTE -> R.string.fwd_remote_error
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ForwardPanel(
    forwards: PortForwards,
    onOpen: (String) -> Unit,
    onCopy: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: suspend (PortForwards.Settings) -> Boolean,
) {
    val entries by forwards.entries.collectAsState()
    val discovery by forwards.discovery.collectAsState()
    val candidates by forwards.candidates.collectAsState()
    val stopped by forwards.stopped.collectAsState()
    val paused by forwards.paused.collectAsState()
    val connections by forwards.connections.collectAsState()
    val settings by forwards.settings.collectAsState()
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<Entry?>(null) }
    var adding by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val online = connections > 0
    val enabled = online && !paused && !saving
    val colors = MaterialTheme.colorScheme
    val available = candidates.filter { c -> entries.none { it.remotePort == c.port } }
    fun edit(item: Entry?) { editing = item; adding = true }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, bottom = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.fwd_title), modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                TextButton(enabled = online && !saving, onClick = {
                    scope.launch(Dispatchers.IO) { if (paused) forwards.resume() else forwards.pause() }
                }) { Text(stringResource(if (paused) R.string.fwd_resume else R.string.fwd_pause)) }
                TextButton(onClick = { edit(null) }, enabled = enabled) {
                    Icon(Icons.Filled.Add, null, Modifier.size(18.dp))
                    Text(stringResource(R.string.fwd_add))
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(end = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    Box(Modifier.weight(1f)) {
                        ForwardModePicker(settings.mode) { mode ->
                            if (mode != settings.mode && !saving) scope.launch {
                                saving = true
                                try { saveFailed = !onSave(settings.copy(mode = mode)) }
                                finally { saving = false }
                            }
                        }
                    }
                    IconButton(enabled = enabled && settings.mode != Mode.OFF, onClick = forwards::refresh) {
                        Icon(Icons.Filled.Refresh, stringResource(R.string.files_refresh))
                    }
                }
                val status = when {
                    !online -> R.string.fwd_offline
                    paused -> R.string.fwd_paused
                    settings.mode == Mode.OFF -> R.string.fwd_hint
                    discovery == PortForwards.Discovery.UNAVAILABLE -> R.string.fwd_discovery_unavailable
                    else -> R.string.fwd_discovery_active
                }
                Text(stringResource(status), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant, modifier = Modifier.padding(vertical = 8.dp))
                if (connections > 1) Text(stringResource(R.string.fwd_shared, connections),
                    style = MaterialTheme.typography.bodySmall, color = colors.primary)
                if (saveFailed) Text(stringResource(R.string.fwd_save_failed),
                    style = MaterialTheme.typography.bodySmall, color = colors.error)
                if (online && !paused) {
                    if (entries.isEmpty() && stopped.isEmpty() && available.isEmpty()) {
                        Text(stringResource(R.string.fwd_empty), style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(vertical = 18.dp))
                    }
                    entries.forEach { entry ->
                        key(entry.remotePort) {
                            ForwardRow(entry, enabled, { onOpen(entry.localUrl) }, { onCopy(entry.localUrl) },
                                { edit(entry) },
                                { scope.launch(Dispatchers.IO) { forwards.restart(entry) } },
                                { scope.launch(Dispatchers.IO) { forwards.stop(entry.remotePort) } })
                        }
                    }
                    stopped.forEach { item ->
                        InactiveForward(item.remotePort, stringResource(R.string.fwd_stopped),
                            stringResource(R.string.fwd_restart), enabled) {
                            scope.launch(Dispatchers.IO) { forwards.restart(item) }
                        }
                    }
                    available.forEach { service ->
                        InactiveForward(service.port, service.process.ifBlank { stringResource(R.string.fwd_unknown) },
                            stringResource(R.string.fwd_forward), enabled) {
                            scope.launch(Dispatchers.IO) { forwards.add(Rule(service.port), service.host) }
                        }
                    }
                }
            }
        }
    }
    if (adding) {
        ForwardDialog(editing, entries, settings, enabled,
            onDismiss = { adding = false },
            onApply = { rule, remember ->
                val next = settings.withRule(rule, remember)
                val result = withContext(Dispatchers.IO) {
                    forwards.add(rule, editing?.remoteHost ?: PortForwards.DEFAULT_REMOTE_HOST, temporary = !remember,
                        reportFailure = false)
                }
                if (result.issue == null) {
                    saveFailed = next != settings && !onSave(next)
                    adding = false
                }
                result.issue
            },
        )
    }
}

@Composable
private fun InactiveForward(port: Int, detail: String, action: String, enabled: Boolean, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.fwd_row_remote, port) + " · " + detail, style = MaterialTheme.typography.bodyMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        TextButton(onClick = click, enabled = enabled) { Text(action) }
    }
}

@Composable
private fun ForwardRow(
    entry: Entry, enabled: Boolean, onOpen: () -> Unit, onCopy: () -> Unit, onEdit: () -> Unit,
    onRetry: () -> Unit, onStop: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val active = entry.state == PortForwards.State.ACTIVE
    val origin = when (entry.source) {
        Source.FIXED -> stringResource(R.string.fwd_fixed)
        Source.AUTOMATIC -> entry.process.ifBlank { stringResource(R.string.fwd_mode_auto) }
        Source.MANUAL -> stringResource(R.string.fwd_manual)
    }
    Surface(shape = MokeShapes.card, color = colors.surface,
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Column {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable(enabled = enabled, onClick = onEdit)
                    .padding(start = 12.dp, top = 13.dp, bottom = 13.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(if (active) "127.0.0.1:${entry.localPort}" else stringResource(R.string.fwd_failed),
                        fontFamily = if (active) MokeMono else null, style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold, color = if (active) colors.onSurface else colors.error)
                    Text(stringResource(R.string.fwd_row_remote, entry.remotePort) + " · " + origin,
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall)
                }
                if (active) {
                    IconButton(onClick = onOpen, enabled = enabled) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, stringResource(R.string.link_open), Modifier.size(20.dp), tint = colors.primary)
                    }
                    IconButton(onClick = onCopy, enabled = enabled) {
                        Icon(Icons.Filled.ContentCopy, stringResource(R.string.fwd_copy_address), Modifier.size(19.dp))
                    }
                } else TextButton(onClick = onRetry, enabled = enabled) { Text(stringResource(R.string.action_retry)) }
                Box {
                    var expanded by remember { mutableStateOf(false) }
                    IconButton(enabled = enabled, onClick = { expanded = true }) {
                        Icon(Icons.Filled.MoreVert, stringResource(R.string.action_more))
                    }
                    DropdownMenu(expanded, { expanded = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.fwd_edit)) },
                            onClick = { expanded = false; onEdit() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.fwd_stop), color = colors.error) },
                            onClick = { expanded = false; onStop() })
                    }
                }
            }
            if (entry.issue != null || (entry.rule.local == null && active && entry.remotePort != entry.localPort)) {
                val hint = if (active && entry.issue == Issue.IN_USE && entry.rule.local != null)
                    stringResource(R.string.fwd_edit_failed, entry.rule.local)
                else stringResource(entry.issue?.message() ?: R.string.fwd_fallback)
                Text(hint,
                    style = MaterialTheme.typography.bodySmall, color = if (entry.issue == null) colors.onSurfaceVariant else colors.error,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp))
            }
        }
    }
}

@Composable
private fun ForwardDialog(
    editing: Entry?, entries: List<Entry>, settings: PortForwards.Settings, enabled: Boolean,
    onDismiss: () -> Unit, onApply: suspend (Rule, Boolean) -> Issue?,
) {
    var remote by remember { mutableStateOf(editing?.remotePort?.toString().orEmpty()) }
    var local by remember { mutableStateOf(editing?.rule?.local?.toString().orEmpty()) }
    var pinned by remember { mutableStateOf(editing != null && settings.fixed.any { it.remote == editing.remotePort }) }
    var error by remember { mutableStateOf<Issue?>(null) }
    var applying by remember { mutableStateOf(false) }
    val remotePort = PortForwards.port(remote)
    val localPort = PortForwards.port(local)
    val duplicate = editing == null && entries.any { it.remotePort == remotePort }
    val inUse = localPort != null && (entries.any { it.remotePort != remotePort && it.localPort == localPort } ||
        (pinned && settings.fixed.any { it.remote != remotePort && it.local == localPort }))
    val valid = enabled && !applying && remotePort != null && !duplicate && !inUse && (local.isEmpty() || localPort != null)
    val focus = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    fun apply() {
        if (!valid || applying) return
        applying = true
        scope.launch {
            try { error = onApply(Rule(remotePort!!, localPort), pinned) }
            finally { applying = false }
        }
    }
    AlertDialog(
        onDismissRequest = { if (!applying) onDismiss() },
        title = { Text(stringResource(if (editing == null) R.string.fwd_add_title else R.string.fwd_edit)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = remote, onValueChange = { remote = it.trim(); error = null },
                    label = { Text(stringResource(R.string.fwd_remote_port)) },
                    placeholder = { Text("5173") }, readOnly = editing != null, singleLine = true,
                    modifier = Modifier.fillMaxWidth().then(if (editing == null) Modifier.focusRequester(focus) else Modifier),
                    isError = duplicate || (remote.isNotEmpty() && remotePort == null),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                )
                if (duplicate || (remote.isNotEmpty() && remotePort == null)) Text(
                    stringResource(if (duplicate) R.string.fwd_duplicate else R.string.host_port_invalid),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                val invalid = local.isNotEmpty() && localPort == null
                OutlinedTextField(
                    value = local, onValueChange = { local = it.trim(); error = null },
                    label = { Text(stringResource(R.string.fwd_local_port)) }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().then(if (editing != null) Modifier.focusRequester(focus) else Modifier),
                    supportingText = { Text(stringResource(when {
                        inUse -> R.string.fwd_in_use
                        invalid -> R.string.host_port_invalid
                        error != null -> error!!.message()
                        else -> R.string.fwd_local_port_hint
                    })) },
                    isError = invalid || inUse || error != null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { manager.clearFocus(); apply() }),
                )
                Row(Modifier.fillMaxWidth().clickable { pinned = !pinned },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = pinned, onCheckedChange = { pinned = it })
                    Text(stringResource(R.string.fwd_remember))
                }
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = { TextButton(enabled = valid, onClick = ::apply) {
            Text(stringResource(if (editing == null) R.string.fwd_add else R.string.action_save))
        } },
        dismissButton = { TextButton(enabled = !applying, onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
