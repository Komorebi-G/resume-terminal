/* Added for Resume Terminal, a personal Moke fork, 2026-09-30 to 2026-10-01.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.briqt.moke.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.input.ImeAction
import com.briqt.moke.ui.theme.MokeShapes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.terminal.HostCheck
import com.briqt.moke.terminal.Zmx
import com.briqt.moke.terminal.ZmxOccupancy
import com.briqt.moke.terminal.ZmxPhase
import com.briqt.moke.terminal.ZmxSession
import com.briqt.moke.terminal.ZmxUiState
import kotlinx.coroutines.launch

/** A host check or a newly discovered service can resize a sheet during its opening
 * animation. Re-target the new expanded position without interrupting dismissal. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TerminalBottomSheet(onDismiss: () -> Unit, content: @Composable () -> Unit) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var previousHeight by remember { mutableStateOf(0) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheet,
        modifier = Modifier.onSizeChanged { size ->
            if (previousHeight != 0 && previousHeight != size.height && sheet.targetValue == SheetValue.Expanded) {
                scope.launch {
                    withFrameNanos { }
                    if (sheet.targetValue == SheetValue.Expanded) sheet.expand()
                }
            }
            previousHeight = size.height
        },
    ) { content() }
}

/** Phone-side tabs for real remote PTYs, including sessions created from the desktop. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ZmxPanel(
    state: ZmxUiState,
    currentName: String?,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onOpen: (String) -> Unit,
    onKill: (String) -> Unit,
    onInstall: () -> Unit,
    canInstall: Boolean = true,
    currentTitle: String? = null,
) {
    var killTarget by remember { mutableStateOf<ZmxSession?>(null) }
    val setupAllowed = !state.busy && canInstall && state.check?.blocked != true
    TerminalSheet(
        sessions = state.sessions, currentName = currentName, currentTitle = currentTitle,
        onDismiss = onDismiss, onRefresh = onRefresh, busy = state.busy,
        canOpen = state.phase == ZmxPhase.READY && state.exclusiveReady && !state.busy,
        showSessions = state.phase == ZmxPhase.READY && state.exclusiveReady,
        onPick = { onOpen(it); onDismiss() }, onEnd = { killTarget = it },
    ) {
        state.message?.let {
            Text(it, color = MaterialTheme.colorScheme.error,
                modifier = Modifier.heightIn(max = 160.dp).verticalScroll(rememberScrollState())
                    .padding(top = 12.dp, bottom = 8.dp))
        }
        state.notice?.let {
            Text(it, color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(top = 12.dp, bottom = 8.dp))
        }
        when (state.phase) {
            ZmxPhase.IDLE, ZmxPhase.CHECKING -> Row(
                Modifier.padding(vertical = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator()
                Text(stringResource(R.string.zmx_checking))
            }
            ZmxPhase.INSTALLING -> Row(
                Modifier.padding(vertical = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator()
                Text(stringResource(R.string.zmx_installing))
            }
            ZmxPhase.NOT_INSTALLED, ZmxPhase.ERROR -> Column(
                Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (state.phase == ZmxPhase.NOT_INSTALLED) Text(stringResource(R.string.zmx_not_installed))
                HostReport(state.check)
                if (state.check?.blocked != true) {
                    Text(stringResource(R.string.zmx_install_scope),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick = onInstall, enabled = setupAllowed) {
                        Text(stringResource(R.string.zmx_install))
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.zmx_keep_plain_shell))
                }
            }
            ZmxPhase.READY -> {
                if (!state.exclusiveReady || !state.titleTrackingReady) {
                    if (state.check?.blocked != true) {
                        Text(stringResource(if (!state.exclusiveReady) R.string.zmx_update_required
                            else R.string.zmx_title_update_required),
                            modifier = Modifier.padding(top = 16.dp, bottom = 8.dp))
                    }
                    HostReport(state.check)
                    if (state.check?.blocked != true) {
                        Button(onClick = onInstall, enabled = setupAllowed) {
                            Text(stringResource(R.string.zmx_update))
                        }
                    } else if (currentName == null) {
                        TextButton(onClick = onDismiss) { Text(stringResource(R.string.zmx_keep_plain_shell)) }
                    }
                }
            }
        }
    }
    killTarget?.let { target ->
        val stillPresent = state.sessions.any { it.name == target.name && it.pid == target.pid }
        AlertDialog(
            onDismissRequest = { killTarget = null },
            title = { Text(stringResource(R.string.zmx_end_action)) },
            text = { Text(if (stillPresent) stringResource(R.string.zmx_kill_confirm, target.name)
                else stringResource(R.string.zmx_remote_ended)) },
            confirmButton = {
                if (stillPresent) TextButton(onClick = { killTarget = null; onKill(target.name) }, enabled = !state.busy) {
                    Text(stringResource(R.string.zmx_end_action), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { killTarget = null }) { Text(stringResource(R.string.action_cancel)) }
            },
        )
    }
}

@Composable
private fun HostReport(check: HostCheck?) {
    val colors = MaterialTheme.colorScheme
    val small = MaterialTheme.typography.bodySmall
    if (check == null) {
        Text(stringResource(R.string.zmx_host_unchecked), style = small, color = colors.onSurfaceVariant)
        return
    }
    Surface(Modifier.fillMaxWidth().padding(end = 4.dp), shape = MokeShapes.card, color = colors.surface) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.zmx_host_report), style = MaterialTheme.typography.titleSmall)
            val python = if (check.python.first().isDigit()) " · Python ${check.python}" else ""
            Text("${check.system} ${check.architecture}$python", style = small, color = colors.onSurfaceVariant)
            val issues = check.issues.mapNotNull {
                when (it) {
                    "system" -> R.string.zmx_install_system
                    "architecture" -> R.string.zmx_install_architecture
                    "python" -> R.string.zmx_host_python
                    "write", "home" -> R.string.zmx_install_write
                    "conflict" -> R.string.zmx_install_conflict
                    else -> null
                }
            }
            issues.distinct().forEach { Text(stringResource(it), style = small, color = colors.error) }
            val tools = check.issues - setOf("system", "architecture", "python", "write", "home", "conflict")
            if (tools.isNotEmpty()) Text(stringResource(R.string.zmx_host_commands, tools.joinToString(", ")),
                style = small, color = colors.error)
            if (!check.discovery) Text(stringResource(R.string.zmx_host_no_discovery), style = small)
            Text(stringResource(when {
                check.blocked -> R.string.zmx_host_retry
                check.download -> R.string.zmx_host_download
                else -> R.string.zmx_host_existing
            }), style = small, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
fun ZmxTakeoverDialog(occupancy: ZmxOccupancy, onCancel: () -> Unit, onTakeover: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.zmx_takeover_title)) },
        text = { Text(stringResource(R.string.zmx_takeover_body, occupancy.name, occupancy.device)) },
        confirmButton = {
            TextButton(onClick = onTakeover) { Text(stringResource(R.string.zmx_takeover)) }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.zmx_choose_other)) }
        },
    )
}

@Composable
fun ZmxPickerDialog(
    sessions: List<ZmxSession>,
    onPick: (String) -> Unit,
    onPlainShell: () -> Unit,
    busy: Boolean = false,
    message: String? = null,
    onRefresh: () -> Unit = {},
    allowPlainShell: Boolean = true,
) {
    TerminalSheet(
        sessions = sessions, onPick = onPick, onDismiss = onPlainShell, onRefresh = onRefresh,
        busy = busy, canOpen = !busy && message == null, showSessions = true,
        exitLabel = stringResource(if (allowPlainShell) R.string.zmx_plain_shell else R.string.action_cancel),
    ) {
        Text(stringResource(R.string.zmx_picker_prompt), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 12.dp))
        if (busy) CircularProgressIndicator(Modifier.padding(vertical = 12.dp).size(24.dp))
        message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

/** The first connection and an in-terminal switch use the same list and search.
 * Only the management sheet exposes the remote end action. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TerminalSheet(
    sessions: List<ZmxSession>,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    busy: Boolean,
    canOpen: Boolean,
    showSessions: Boolean,
    currentName: String? = null,
    currentTitle: String? = null,
    onEnd: ((ZmxSession) -> Unit)? = null,
    exitLabel: String? = null,
    notices: @Composable () -> Unit,
) {
    var showNew by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf<String?>(null) }
    val terms = query.orEmpty().searchTerms()
    val visible = sessions.filter { session ->
        terms.matchesFields(session.name, session.title, displayPath(session.cwd), currentTitle.takeIf { session.name == currentName })
    }.sortedWith(compareByDescending<ZmxSession> { it.name == currentName }.thenByDescending { it.created })
    TerminalBottomSheet(onDismiss) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, bottom = 12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.zmx_title), style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (query != null || (showSessions && sessions.size > 1)) {
                    IconButton(onClick = { query = if (query == null) "" else null }) {
                        Icon(if (query == null) Icons.Filled.Search else Icons.Filled.Close,
                            stringResource(if (query == null) R.string.search_terminals else R.string.action_close))
                    }
                }
                IconButton(onClick = onRefresh, enabled = !busy) {
                    Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.tmux_retry))
                }
                TextButton(onClick = { showNew = true }, enabled = canOpen) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(stringResource(R.string.zmx_new))
                }
            }
            query?.let { text ->
                ListSearch(text, { query = it }, stringResource(R.string.search_terminals),
                    Modifier.padding(top = 4.dp, bottom = 10.dp, end = 4.dp))
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            val scroll = rememberScrollState()
            LaunchedEffect(query) { scroll.scrollTo(0) }
            Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(scroll)) {
                notices()
                if (showSessions && !busy && sessions.isEmpty()) {
                    Text(stringResource(R.string.zmx_empty), modifier = Modifier.padding(vertical = 20.dp))
                } else if (showSessions && !busy && visible.isEmpty()) SearchEmpty()
                if (showSessions) visible.forEach { session ->
                    key(session.name, session.pid) {
                        TerminalRow(session, session.name == currentName,
                            currentTitle.takeIf { session.name == currentName }, canOpen, !busy, onPick, onEnd)
                    }
                }
            }
            if (exitLabel != null) TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                Text(exitLabel)
            }
        }
    }
    if (showNew) ZmxNameDialog(sessions, canOpen, { showNew = false }) {
        showNew = false
        onPick(it)
    }
}

@Composable
private fun TerminalRow(
    session: ZmxSession,
    current: Boolean,
    currentTitle: String?,
    canOpen: Boolean,
    canEnd: Boolean,
    onPick: (String) -> Unit,
    onEnd: ((ZmxSession) -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val title = currentTitle?.trim()?.takeIf { it.isNotEmpty() && it != session.name }
        ?: session.title?.trim()?.takeIf { it.isNotEmpty() && it != session.name }
    Surface(
        color = if (current) colors.primaryContainer else colors.surface,
        shape = MokeShapes.card, modifier = Modifier.fillMaxWidth().padding(top = 8.dp, end = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clickable(enabled = canOpen) { onPick(session.name) }
                .padding(start = 12.dp, end = if (onEnd == null) 12.dp else 0.dp, top = 13.dp, bottom = 13.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Filled.Terminal, null, tint = if (current) colors.onPrimaryContainer else colors.primary,
                    modifier = Modifier.size(20.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(session.name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (current || session.clients > 0) Text(
                            stringResource(if (current) R.string.zmx_current else R.string.zmx_busy_short),
                            style = MaterialTheme.typography.labelSmall,
                            color = if (current) colors.onPrimaryContainer else colors.tertiary,
                        )
                    }
                    if (title != null) Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 2,
                        overflow = TextOverflow.Ellipsis)
                    if (session.cwd.isNotBlank()) Text(displayPath(session.cwd), style = MaterialTheme.typography.bodySmall,
                        color = if (current) colors.onPrimaryContainer else colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (onEnd != null) Box {
                var expanded by remember { mutableStateOf(false) }
                IconButton(onClick = { expanded = true }, enabled = canEnd) {
                    Icon(Icons.Filled.MoreVert, stringResource(R.string.action_more))
                }
                DropdownMenu(expanded, { expanded = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.zmx_end_action), color = colors.error) },
                        enabled = canEnd,
                        onClick = { expanded = false; onEnd(session) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ZmxNameDialog(sessions: List<ZmxSession>, ready: Boolean, onDismiss: () -> Unit, onSubmit: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val trimmed = name.trim()
    val duplicate = sessions.any { it.name == trimmed }
    val valid = Zmx.validName(trimmed) && !duplicate
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.zmx_new)) },
        text = {
            OutlinedTextField(
                value = name, onValueChange = { name = it },
                label = { Text(stringResource(R.string.zmx_name_hint)) },
                singleLine = true, modifier = Modifier.fillMaxWidth().focusRequester(focus),
                isError = name.isNotEmpty() && !valid,
                supportingText = {
                    Text(stringResource(when {
                        duplicate -> R.string.zmx_name_taken
                        name.isNotEmpty() && trimmed.isEmpty() -> R.string.zmx_name_required
                        name.isNotEmpty() && !valid -> R.string.zmx_name_rules
                        else -> R.string.zmx_session_hint
                    }))
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (ready && valid) onSubmit(trimmed) }),
            )
            LaunchedEffect(Unit) { focus.requestFocus() }
        },
        confirmButton = {
            TextButton(onClick = { onSubmit(trimmed) }, enabled = ready && valid) {
                Text(stringResource(R.string.zmx_open_session))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

private fun displayPath(cwd: String): String =
    runCatching { java.net.URI(cwd).path?.takeIf { it.isNotBlank() } ?: cwd }.getOrDefault(cwd)
