/* Added for Resume Terminal, 2026-10-06. SPDX-License-Identifier: GPL-3.0-or-later */
package com.briqt.moke.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.briqt.moke.R
import com.briqt.moke.terminal.TerminalWorkspace
import com.briqt.moke.ui.theme.MokeMono

/** A frozen local text snapshot. Scrolling, search and selection never send terminal input. */
@Composable
fun TerminalReader(workspace: TerminalWorkspace, onClose: () -> Unit, onRefresh: () -> Unit) {
    val text by workspace.readerText
    val lines = remember(text) { text.lines() }
    var query by remember(workspace) { mutableStateOf("") }
    val matches = remember(lines, query) {
        if (query.isBlank()) emptyList() else lines.indices.filter { lines[it].contains(query, ignoreCase = true) }
    }
    var match by remember { mutableIntStateOf(0) }
    val list = rememberLazyListState(workspace.readerLine, workspace.readerOffset)
    val clipboard = LocalClipboardManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    DisposableEffect(workspace) {
        onDispose {
            workspace.readerLine = list.firstVisibleItemIndex
            workspace.readerOffset = list.firstVisibleItemScrollOffset
        }
    }
    LaunchedEffect(query, text) { match = 0 }
    LaunchedEffect(matches, match) {
        matches.getOrNull(match)?.let { list.scrollToItem(it) }
    }
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(stringResource(R.string.reader_title), style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                IconButton(onClick = { clipboard.setText(AnnotatedString(text)) }, enabled = text.isNotEmpty()) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = stringResource(R.string.reader_copy_all))
                }
                IconButton(onClick = onRefresh) {
                    Icon(Icons.Filled.Refresh, contentDescription = stringResource(R.string.reader_refresh))
                }
                IconButton(onClick = onClose) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.reader_live))
                }
            }
            OutlinedTextField(query, onValueChange = { query = it }, singleLine = true,
                placeholder = { Text(stringResource(R.string.reader_search)) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) {
                    Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.reader_clear_search))
                } })
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(if (query.isBlank()) stringResource(R.string.reader_snapshot_hint)
                    else stringResource(R.string.reader_match_count, if (matches.isEmpty()) 0 else match + 1, matches.size),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f))
                if (query.isNotBlank()) {
                    TextButton(onClick = { match = (match - 1 + matches.size) % matches.size }, enabled = matches.isNotEmpty()) {
                        Text(stringResource(R.string.reader_previous))
                    }
                    TextButton(onClick = { match = (match + 1) % matches.size }, enabled = matches.isNotEmpty()) {
                        Text(stringResource(R.string.reader_next))
                    }
                }
            }
            val highlight = MaterialTheme.colorScheme.secondaryContainer
            SelectionContainer(Modifier.weight(1f)) {
                LazyColumn(state = list, modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp)) {
                    itemsIndexed(lines) { _, line ->
                        val marked = remember(line, query, highlight) { buildAnnotatedString {
                            append(line.ifEmpty { " " })
                            if (query.isNotBlank()) {
                                var position = line.indexOf(query, ignoreCase = true)
                                while (position >= 0) {
                                    addStyle(SpanStyle(background = highlight), position, position + query.length)
                                    position = line.indexOf(query, position + query.length, ignoreCase = true)
                                }
                            }
                        } }
                        Text(marked, fontFamily = MokeMono, fontSize = 13.sp, lineHeight = 20.sp,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp))
                    }
                }
            }
        }
    }
}
