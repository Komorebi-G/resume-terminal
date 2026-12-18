/* Added for Resume Terminal, 2026-10-06. SPDX-License-Identifier: GPL-3.0-or-later */
package com.briqt.moke.terminal

import android.content.Context
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.briqt.moke.data.SessionPersistence
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** Local editing belongs to the work session, independently of its View or SSH connection. */
class TerminalWorkspace(
    initial: Snapshot = Snapshot(),
    val storageName: String = "",
    private val save: (Snapshot) -> Unit = {},
) {
    data class Snapshot(
        val draft: String = "", val selectionStart: Int = 0, val selectionEnd: Int = 0,
        val savedDraft: String = "", val compactKeys: Boolean = false,
    )
    val draft = mutableStateOf(TextFieldValue(initial.draft, TextRange(
        initial.selectionStart.coerceIn(0, initial.draft.length), initial.selectionEnd.coerceIn(0, initial.draft.length))))
    val savedDraft = mutableStateOf(TextFieldValue(initial.savedDraft))
    // Keep the text, but reopening a work session must not reopen its keyboard.
    val composerOpen = mutableStateOf(false)
    val compactKeys = mutableStateOf(initial.compactKeys)
    val readerOpen = mutableStateOf(false)
    val readerText = mutableStateOf("")
    var topRow = 0
    var historyRows = 0
    var readerLine = 0
    var readerOffset = 0
    fun snapshot() = Snapshot(draft.value.text, draft.value.selection.start, draft.value.selection.end,
        savedDraft.value.text, compactKeys.value)
    fun persist(value: Snapshot = snapshot()) = save(value)
}

data class RecentWork(val hostId: String, val kind: SessionPersistence, val name: String, val title: String)

/** Small local drafts; apply() keeps disk writes off the UI thread. No remote output is persisted. */
class TerminalWorkspaceStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("terminal-workspaces", Context.MODE_PRIVATE)
    private val workspaces = mutableMapOf<String, TerminalWorkspace>()
    private val _recent = MutableStateFlow(prefs.getString("recent", null)?.let { value ->
        runCatching { JSONObject(value).let { RecentWork(it.getString("host"),
            SessionPersistence.valueOf(it.getString("kind")), it.optString("name"), it.optString("title")) } }.getOrNull()
    })
    val recent = _recent.asStateFlow()

    fun workspace(hostId: String, kind: SessionPersistence, name: String): TerminalWorkspace {
        val key = "$hostId/${kind.name}/$name"
        return workspaces.getOrPut(key) {
            val initial = prefs.getString(key, null)?.let { value -> runCatching {
                JSONObject(value).let { TerminalWorkspace.Snapshot(it.optString("draft"), it.optInt("start"),
                    it.optInt("end"), it.optString("saved"), it.optBoolean("compact")) }
            }.getOrNull() } ?: TerminalWorkspace.Snapshot()
            TerminalWorkspace(initial, name) { state ->
                val value = JSONObject().put("draft", state.draft).put("start", state.selectionStart)
                    .put("end", state.selectionEnd).put("saved", state.savedDraft)
                    .put("compact", state.compactKeys).toString()
                prefs.edit().putString(key, value).apply()
            }
        }
    }

    fun markActive(session: TermSession) {
        val kind = when {
            session.remoteZmxName.value != null -> SessionPersistence.ZMX
            session.remoteTmuxName.value != null -> SessionPersistence.TMUX
            else -> SessionPersistence.NONE
        }
        val name = session.remoteZmxName.value ?: session.remoteTmuxName.value ?: session.workspace.storageName
        val recent = RecentWork(session.host.id, kind, name, session.displayTitle.value)
        _recent.value = recent
        prefs.edit().putString("recent", JSONObject().put("host", recent.hostId).put("kind", kind.name)
            .put("name", name).put("title", recent.title).toString()).apply()
    }
}
