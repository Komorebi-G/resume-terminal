package com.briqt.moke.ui

import android.content.Context
import com.briqt.moke.data.FilesSort
import com.briqt.moke.data.Host
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.Tmux
import com.briqt.moke.terminal.sftp.RemoteEntry
import com.briqt.moke.terminal.sftp.RemotePath
import com.briqt.moke.terminal.sftp.SftpSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 一次会覆盖远端文件的上传：[names] 是已存在的同名文件，确认后才真正入队。 */
data class UploadTarget(val host: Host, val directory: String, val jumpHost: Host? = null)
data class UploadConflict(val uris: List<android.net.Uri>, val names: List<String>, val target: UploadTarget)

/** Blocking directory operations use one serialized connection, independently of transfer connections. */
internal interface FilesConnection {
    fun homePath(): String
    fun list(path: String): List<RemoteEntry>
    fun canonicalize(path: String): String
    fun exists(path: String): Boolean
    fun mkdir(path: String)
    fun consumeNotice(): String?
    fun close()
}

private class SftpFilesConnection(private val session: SftpSession) : FilesConnection {
    override fun homePath() = session.homePath()
    override fun list(path: String) = session.list(path)
    override fun canonicalize(path: String) = session.canonicalize(path)
    override fun exists(path: String) = session.stat(path) != null
    override fun mkdir(path: String) = session.mkdir(path)
    override fun consumeNotice() = session.consumeNotice()
    override fun close() = session.close()
}

/** 文件页的一屏状态。[terminalPath] 非空表示"终端当前目录"可用（用于 ⋮ 里的回跳）。 */
data class FilesUiState(
    val host: Host? = null,
    val path: String = "",
    val entries: List<RemoteEntry> = emptyList(),
    val loading: Boolean = false,
    val error: String = "",
    val notice: String = "",
    val terminalPath: String = "",
)

/**
 * 文件页的会话与导航。一次打开 = 一条独立 SFTP 连接（见 `设计/文件传输-SFTP.md` §3.3），
 * 离开页面即断开；传输不走这条连接，所以关掉它不会打断正在传的文件。
 */
class FilesController internal constructor(
    private val scope: CoroutineScope,
    private val connectionFactory: (Host, Host?) -> FilesConnection,
) {
    constructor(context: Context, scope: CoroutineScope) : this(scope, { host, jump ->
        SftpFilesConnection(SftpSession(host, jump, context.applicationContext))
    })

    private val _state = MutableStateFlow(FilesUiState())
    val state: StateFlow<FilesUiState> = _state.asStateFlow()

    private class Browsing(val connection: FilesConnection, val jumpHost: Host?) {
        val mutex = Mutex()
    }
    private var browsing: Browsing? = null
    private var job: Job? = null

    /** Opening a page owns its connection immediately, even before its loading coroutine starts. */
    fun open(host: Host, jumpHost: Host?, from: TermSession?) {
        close()
        val current = Browsing(connectionFactory(host, jumpHost), jumpHost)
        browsing = current
        _state.value = FilesUiState(host = host, loading = true)
        load(current) { s ->
            val terminalPath = from?.let { probeTerminalPath(it, s) }.orEmpty()
            val start = terminalPath.ifBlank { s.homePath() }
            Triple(start, s.list(start), terminalPath)
        }
    }

    fun navigate(path: String) {
        val current = browsing ?: return
        load(current) { s -> Triple(path, s.list(path), _state.value.terminalPath) }
    }

    /** A replacement request waits for the cancelled blocking request to release the SFTP connection. */
    private fun load(current: Browsing, read: (FilesConnection) -> Triple<String, List<RemoteEntry>, String>) {
        job?.cancel()
        _state.update { it.copy(loading = true, error = "") }
        job = scope.launch {
            try {
                val (path, entries, terminalPath) = current.mutex.withLock {
                    withContext(Dispatchers.IO) { read(current.connection) }
                }
                if (browsing !== current) return@launch
                _state.update { it.copy(path = path, entries = entries, loading = false,
                    terminalPath = terminalPath, notice = current.connection.consumeNotice().orEmpty()) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Exception) {
                if (browsing === current) _state.update {
                    it.copy(loading = false, error = describe(t, current.connection.consumeNotice()))
                }
            }
        }
    }

    fun refresh() = navigate(_state.value.path)
    fun up() = navigate(RemotePath.parent(_state.value.path))

    fun mkdir(name: String) {
        val current = browsing ?: return
        val directory = _state.value.path
        val target = RemotePath.join(directory, name.trim())
        scope.launch {
            try {
                current.mutex.withLock { withContext(Dispatchers.IO) { current.connection.mkdir(target) } }
                if (browsing === current && _state.value.path == directory) refresh()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Exception) {
                if (browsing === current) _state.update {
                    it.copy(error = describe(t, current.connection.consumeNotice()))
                }
            }
        }
    }

    /** Resolving and listing a typed path belongs to the same cancellable navigation request. */
    fun goto(raw: String) {
        val current = browsing ?: return
        load(current) { s ->
            val path = s.canonicalize(raw.trim())
            Triple(path, s.list(path), _state.value.terminalPath)
        }
    }

    fun clearError() = _state.update { it.copy(error = "") }
    fun showError(error: Exception) = _state.update { it.copy(error = describe(error, null)) }

    fun uploadTarget(): UploadTarget? = _state.value.let { state ->
        state.host?.takeIf { !state.loading && state.path.isNotBlank() }
            ?.let { UploadTarget(it, state.path, browsing?.jumpHost) }
    }

    fun jumpHostSnapshot(): Host? = browsing?.jumpHost

    /** A null result means the original page was closed before checking its upload destination. */
    suspend fun existingNames(target: UploadTarget, names: List<String>): List<String>? {
        val current = browsing ?: return null
        if (_state.value.host != target.host) return null
        return current.mutex.withLock {
            withContext(Dispatchers.IO) {
                names.filter { current.connection.exists(RemotePath.join(target.directory, it)) }
            }
        }.takeIf { browsing === current }
    }

    fun close() {
        job?.cancel()
        job = null
        val previous = browsing
        browsing = null
        _state.value = FilesUiState()
        if (previous != null) scope.launch(Dispatchers.IO + NonCancellable) { runCatching { previous.connection.close() } }
    }

    /** 排序：目录永远在前，同类之间按用户选的维度比。 */
    fun sorted(entries: List<RemoteEntry>, sort: FilesSort, showHidden: Boolean): List<RemoteEntry> {
        val visible = if (showHidden) entries else entries.filterNot { it.name.startsWith(".") }
        val cmp = when (sort) {
            FilesSort.NAME -> compareBy<RemoteEntry> { it.name.lowercase() }
            FilesSort.TIME -> compareByDescending { it.mtime }
            FilesSort.SIZE -> compareByDescending { it.size }
        }
        return visible.sortedWith(compareByDescending<RemoteEntry> { it.isDir }.then(cmp))
    }

    private fun probeTerminalPath(from: TermSession, s: FilesConnection): String {
        val name = from.remoteTmuxName.value ?: return ""
        val out = runCatching { from.transport.exec(Tmux.paneCwdCmd(name)) }.getOrNull()?.trim().orEmpty()
        if (out.isBlank() || !out.startsWith("/")) return ""
        // 只取第一行：display-message 正常只输出一行，异常时可能带告警。
        val path = out.lineSequence().first().trim()
        return runCatching { s.canonicalize(path) }.getOrDefault(path)
    }

    private fun describe(t: Throwable, notice: String?): String {
        val base = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        return if (notice.isNullOrBlank()) base else "$notice\n$base"
    }
}
