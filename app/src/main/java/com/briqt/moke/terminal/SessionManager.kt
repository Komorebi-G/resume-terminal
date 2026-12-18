/* Modified for Resume Terminal (personal Moke fork), 2026-10-01.
 * Original copyright and licenses retained; see COPYRIGHT.md. */
package com.briqt.moke.terminal

import android.content.Context
import com.briqt.moke.R
import com.briqt.moke.data.Host
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.localized
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import java.util.UUID

/**
 * 一个活动终端会话。传输 / emulator / 滚屏历史都在 [session] 内，**跨页面存活**；
 * 终端页每次进入时重建 TerminalView 并 attach 到既有 [session]——因 TerminalView.updateSize
 * 对已存在的 emulator 只 resize 不重建，滚屏与连接得以保留（见 terminal-view 分析）。
 */
class TermSession(
    val id: String,
    val host: Host,
    val controller: TerminalController,
    val session: TerminalSession,
    /** 底层传输（用于 tmux 侧通道 exec 等带外能力）。 */
    val transport: TerminalTransport,
    /** 配置式 ProxyJump；null 表示直连。只描述应用知道的连接路由。 */
    val jumpHost: Host?,
    /** 协议级启动的交互程序；tmux 使用它避开 shell 提示符注入。 */
    val startupCommand: String?,
    /** 原生动态标题（转义序列设置，缺省用连接名）。展示请用 [displayTitle]。 */
    val title: StateFlow<String>,
    /** 标题基座（`user@host` 或 tmux 会话名）：动态标题缺失/被清空时回落到它，保证标题行永不空白。 */
    val baseTitle: String,
    /** 用户自定义标题：非空则优先级最高，完全覆盖动态标题。 */
    val customTitle: MutableStateFlow<String?>,
    private val displayTitleState: MutableStateFlow<String>,
    /** 手机传输是否仍存活；false 只表示连接结束，远端持久终端另行核对。 */
    val alive: StateFlow<Boolean>,
    /** 实时网络往返延迟（ms，null=未知/不适用）。 */
    val latency: StateFlow<Int?>,
    /**
     * 复制会话的消歧标记（如 "(2)"）；null=非复制。
     * 它不是标题内容：仅在同主机实际展示标题冲突时临时出现，自定义标题时永不强加。
     */
    val copyMark: String? = null,
    /** 由 tmux 面板打开的远端 session ID；断开/删除/远端消失后清空。 */
    val remoteTmuxId: MutableStateFlow<String?>,
    /** tmux 跨连接恢复身份；ID 随 server 重启变化时用名称重新收敛。 */
    val remoteTmuxName: MutableStateFlow<String?>,
    /** Name of the remote persistent PTY. Reconnects use this instead of starting a new shell. */
    val remoteZmxName: MutableStateFlow<String?>,
    val startedAt: Long,
    val workspace: TerminalWorkspace = TerminalWorkspace(),
    val connected: MutableStateFlow<Boolean> = MutableStateFlow(true),
    val remoteZmxHostId: MutableStateFlow<String?> = MutableStateFlow(null),
    /** null = not checked; false only after a successful remote listing confirms absence. */
    val remoteZmxRunning: MutableStateFlow<Boolean?> = MutableStateFlow(null),
    val forwards: PortForwards? = null,
) {
    /** Match the actual transport route, including changes to a saved jump host. */
    fun usesConnection(host: Host, jumpHost: Host?): Boolean =
        this.host.hasSameConnectionAs(host) && when {
            this.jumpHost == null -> jumpHost == null
            jumpHost == null -> false
            else -> this.jumpHost.hasSameConnectionAs(jumpHost)
        }

    /** 最终展示标题：customTitle 优先；复制标记仅作临时冲突消歧。 */
    val displayTitle: StateFlow<String> = displayTitleState.asStateFlow()

    /** 最后活动时间（有终端输出即刷新）：用于「更新时间」排序。非响应式（普通 volatile），列表重组时读当前值即可，避免高频重排抖动。 */
    @Volatile var lastActivityAt: Long = startedAt

    /** tmux 管理完整状态；明确区分检查中、零会话、未安装与失败。 */
    val tmuxState: MutableStateFlow<TmuxUiState> = MutableStateFlow(TmuxUiState())
    val tmuxMutex = Mutex()
    val zmxState: MutableStateFlow<ZmxUiState> = MutableStateFlow(ZmxUiState())
    val zmxMutex = Mutex()
    val zmxOccupancy = MutableStateFlow<ZmxOccupancy?>(null)
    val takenBy = MutableStateFlow<String?>(null)

    /**
     * 远端协商出的可用 TERM（[Tmux.DISCOVER_CMD] 的产物）；null=还没探测/远端无判定工具。
     * 附加 tmux 时必须用它，否则远端缺 `xterm-256color` 条目时 tmux 会拒绝启动。
     */
    val negotiatedTerm: MutableStateFlow<String?> = MutableStateFlow(null)

    /**
     * 本终端是否**确实**附加在 [remoteTmuxName] 上（侧通道核对客户端数的结果）。
     * null=尚未确认；false=确认未附上（tmux 缺失/启动失败，已回落登录壳）。
     * 光有 startupCommand 不能当作附加成功，否则 UI 会撒谎。
     */
    val tmuxAttached: MutableStateFlow<Boolean?> = MutableStateFlow(null)

    /**
     * 本会话是**连不上**而结束的（DNS / 网络 / 认证 / 主机密钥被拒），而不是连上后正常退出。
     * 结束条据此说「连接失败」并给出「编辑主机」——两种结束给同一句「会话已结束」，用户分不清该干什么。
     */
    val connectFailed = MutableStateFlow(false)

    /** 设自定义标题（空白视为清除，回落到动态标题）。 */
    fun setCustomTitle(t: String?) { customTitle.value = t?.trim()?.ifBlank { null } }

    internal fun updateDisplayTitle(title: String) {
        displayTitleState.value = title
    }

    companion object {
        // mosh-client 原生给窗口标题加固定前缀 "[mosh] "（mosh 1.4.0 stmclient.cc: L"[mosh] "，仅一个空格、无点）；
        // 协议已由徽标标识，展示时去掉它。防御性地允许重复与多余空白/点。
        private val MOSH_PREFIX = Regex("^(?:\\[mosh][\\s.·]*)+", RegexOption.IGNORE_CASE)

        /**
         * 组合标题本体；复制标记由 SessionManager 根据实时冲突另行派生，不写进标题本体。
         *
         * [base] 是兜底：mosh 会给窗口标题加 `[mosh] ` 前缀，而远端程序退出时常发一条**空 OSC**
         * 重置标题（mosh 对任何 OSC 都置 title_initialized，于是把 `[mosh] ` 单独发过来）——
         * 剥掉前缀后就只剩空串，标题行会整条空白。剥完为空即回落基座。
         */
        fun composeTitle(useMosh: Boolean, raw: String, custom: String?, base: String): String {
            custom?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
            val stripped = if (useMosh) raw.replaceFirst(MOSH_PREFIX, "") else raw
            return stripped.trim().ifEmpty { base }
        }

        fun disambiguateTitle(base: String, custom: String?, mark: String?, hasCollision: Boolean): String =
            if (custom.isNullOrBlank() && hasCollision && !mark.isNullOrBlank()) "$base $mark" else base
    }
}

/**
 * 多会话管理器（总纲 §5.6「ViewModel 持有会话列表」）。会话对象常驻 ViewModel，不随导航销毁，
 * 是"多会话"卖点的地基。cold start 无持久化（后台保活为后续里程碑），故重启后列表为空。
 */
class SessionManager(context: Context) {

    private val appContext = context.applicationContext
    val workspaces = TerminalWorkspaceStore(appContext)
    // 常驻作用域：监听动态/自定义标题并实时重新计算冲突消歧（与整个 app 同生命周期）。
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val titleObservers = mutableMapOf<String, Job>()
    private val forwardObservers = mutableMapOf<String, Job>()
    private val discoveryCommand by lazy {
        appContext.assets.open("companion/discover-ports.py").bufferedReader().use { PortDiscovery.command(it.readText()) }
    }

    suspend fun configureForwards(host: Host) {
        val groups = _sessions.value.filter { it.host.sameForwardTarget(host) }.mapNotNull { it.forwards }.distinct()
        kotlinx.coroutines.withContext(Dispatchers.IO) { groups.forEach { it.configure(PortForwards.Settings.from(host)) } }
    }

    private val _sessions = MutableStateFlow<List<TermSession>>(emptyList())
    val sessions: StateFlow<List<TermSession>> = _sessions.asStateFlow()

    /**
     * 为主机新建一个会话（传输在首次 attach 到已测量的 View 时才真正 start）。[jumpHost] 为已解析的跳板机。
     *
     * 标题：动态标题基座=`user@host`，shell 上报 OSC 标题后被替换（展示在标题行第 1 行）；
     * 连接名（设备名）由副标题第 2 行固定展示。无前缀概念。
     *
     * 复制（[carryFrom] 非空）：沿用来源当前标题与自定义标题，并生成同主机内不重复的标记。
     * 标记只在两个实际标题仍冲突时显示；标题自然分化或用户手动命名后自动消失。
     */
    fun open(
        host: Host,
        jumpHost: Host? = null,
        carryFrom: TermSession? = null,
        initialTitle: String? = null,
        initialCustomTitle: String? = null,
        remoteTmuxId: String? = null,
        remoteTmuxName: String? = null,
        remoteZmxName: String? = null,
        remoteZmxHostId: String? = null,
        startupCommand: String? = null,
        workspace: TerminalWorkspace? = null,
    ): TermSession {
        // Keep one local entry per persistent terminal, including disconnected
        // attachments and multiple saved SSH addresses for the same server.
        val replaced = if (remoteZmxName != null || remoteTmuxName != null) {
            _sessions.value.filter {
                (remoteZmxName != null && it.remoteZmxName.value == remoteZmxName &&
                    sameZmxHost(it, host.id, remoteZmxHostId)) ||
                    (remoteTmuxName != null && it.host.id == host.id &&
                        it.remoteTmuxName.value == remoteTmuxName)
            }
        } else emptyList()
        val knownZmxHostId = remoteZmxHostId ?: replaced.lastOrNull {
            it.usesConnection(host, jumpHost)
        }?.remoteZmxHostId?.value
        replaced.forEach { close(it.id) }
        val baseTitle = baseTitleOf(host)
        val initialCustom = initialCustomTitle ?: carryFrom?.customTitle?.value
        val mark = if (carryFrom != null) nextCopyMark(host.id) else null

        // 基座 = 会话固有身份（tmux 会话名或 user@host）：动态标题被远端清空时回落到它。
        val titleBase = initialTitle ?: baseTitle
        val title = MutableStateFlow(initialTitle ?: carryFrom?.title?.value ?: baseTitle)
        val customTitle = MutableStateFlow(initialCustom)
        val initialDisplay = TermSession.composeTitle(host.useMosh, title.value, initialCustom, titleBase)
        val displayTitle = MutableStateFlow(initialDisplay)
        val alive = MutableStateFlow(true)
        val connected = MutableStateFlow(false)
        val latency = MutableStateFlow<Int?>(null)
        val zmxName = MutableStateFlow(remoteZmxName)
        val controller = TerminalController(
            context = appContext,
            onFinished = { alive.value = false; connected.value = false; latency.value = null },
            // 空标题（远端程序退出时常发的空 OSC）当作「清除」处理，回落基座；
            // 早期实现直接忽略，结果标题一直挂着上一个程序的名字。
            onTitle = { t -> title.value = if (t.isNullOrBlank()) {
                if (remoteZmxName != null && zmxName.value == null) baseTitle else titleBase
            } else t },
        )
        controller.onZmxFallback = { zmxName.value = null }
        // 传输选择：偏好 mosh 的主机走 MoshTransport（SSH 引导 + native mosh-client 子进程 PTY），
        // 否则走 SshTransport（并周期探测 RTT 供状态条显示）。
        val transport = if (host.useMosh) {
            MoshTransport(host, appContext, jumpHost, startupCommand)
        } else {
            SshTransport(
                host = host,
                context = appContext,
                jumpHost = jumpHost,
                onLatency = { latency.value = it },
                startupCommand = startupCommand,
            )
        }
        val session = TerminalSession(transport, 2000, controller)
        val sessionId = UUID.randomUUID().toString()
        val ts = TermSession(
            id = sessionId,
            host = host,
            controller = controller,
            session = session,
            transport = transport,
            jumpHost = jumpHost,
            startupCommand = startupCommand,
            title = title.asStateFlow(),
            baseTitle = titleBase,
            customTitle = customTitle,
            displayTitleState = displayTitle,
            alive = alive.asStateFlow(),
            latency = latency.asStateFlow(),
            copyMark = mark,
            remoteTmuxId = MutableStateFlow(remoteTmuxId),
            remoteTmuxName = MutableStateFlow(remoteTmuxName),
            remoteZmxName = zmxName,
            startedAt = System.currentTimeMillis(),
            workspace = workspace ?: workspaces.workspace(host.id,
                if (remoteZmxName != null) SessionPersistence.ZMX else if (remoteTmuxName != null) SessionPersistence.TMUX else SessionPersistence.NONE,
                remoteZmxName ?: remoteTmuxName ?: sessionId),
            connected = connected,
            remoteZmxHostId = MutableStateFlow(knownZmxHostId),
            forwards = _sessions.value.firstOrNull { existing ->
                existing.alive.value && existing.host.sameForwardTarget(host) && when {
                    existing.jumpHost == null -> jumpHost == null
                    jumpHost == null -> false
                    else -> existing.jumpHost.sameForwardTarget(jumpHost)
                }
            }?.forwards ?: PortForwards(host),
        )
        if (workspace == null) replaced.lastOrNull()?.let { inheritZmxDraft(ts.workspace, it.workspace) }
        controller.onZmxFallback = { zmxName.value = null; ts.connected.value = true }
        controller.onZmxNotice = { notice ->
            when (notice) {
                is ZmxNotice.Busy -> {
                    ts.connected.value = false
                    ts.zmxOccupancy.value = notice.occupancy
                }
                ZmxNotice.Attached -> {
                    ts.zmxOccupancy.value = null
                    ts.remoteZmxRunning.value = true
                    ts.connected.value = true
                    scope.launch { deduplicateZmx(ts) }
                }
                is ZmxNotice.Taken -> {
                    ts.zmxOccupancy.value = null
                    ts.connected.value = false
                    ts.remoteZmxRunning.value = true
                    ts.takenBy.value = notice.device
                }
            }
        }
        val onConnected: () -> Unit = { if (zmxName.value == null) ts.connected.value = true }
        if (transport is SshTransport) transport.onEstablished = onConnected
        if (transport is MoshTransport) transport.onEstablished = onConnected
        // 结束文案按本会话的真实处境说：确认附加在 tmux 上、又是正常退出（detach 就是 code 0），
        // 屏幕上写「会话结束」会和界面上「已离开 tmux，远端会话仍在运行」自相矛盾。
        session.sessionStatusText = object : TerminalSession.StatusText {
            override fun connectFailed(reason: String): String {
                ts.connectFailed.value = true
                return TerminalSession.statusText.connectFailed(reason)
            }

            override fun sessionEnded(exitCode: Int): String =
                if (ts.takenBy.value != null) {
                    appContext.localized(R.string.zmx_taken_by, ts.takenBy.value!!)
                } else if (ts.remoteZmxName.value != null) {
                    appContext.localized(R.string.term_left_zmx)
                } else if (exitCode == 0 && ts.tmuxAttached.value == true) {
                    appContext.localized(R.string.term_left_tmux)
                } else {
                    TerminalSession.statusText.sessionEnded(exitCode)
                }
        }
        // Only join after authentication and, for zmx, confirmed attachment. The last
        // live terminal closes the group, including hosts with discovery disabled.
        val forwards = ts.forwards
        if (forwards != null) {
            forwardObservers[ts.id] = scope.launch(Dispatchers.IO) {
                try {
                    combine(ts.alive, ts.connected) { running, online -> online.takeIf { running } }
                        .takeWhile { it != null }
                        .distinctUntilChanged()
                        .collect { online ->
                            if (online == true) forwards.connect(transport) {
                                transport.exec(discoveryCommand, 4000)?.let(PortDiscovery::parse)
                            } else forwards.disconnect(transport)
                        }
                } finally {
                    forwards.disconnect(transport)
                }
            }
        }
        // 响铃 / 通知序列 → 用户不在这个会话里时发系统通知（开关默认关闭，见 TerminalAlerts）。
        controller.onAlert = { t, b -> TerminalAlerts.post(appContext, ts.id, ts.displayTitle.value, t, b) }
        // 有输出即刷新会话最后活动时间（供"更新时间"排序）。
        controller.onActivity = { ts.lastActivityAt = System.currentTimeMillis() }
        _sessions.update { it + ts }
        titleObservers[sessionId] = combine(title, customTitle) { _, _ -> Unit }
            .onEach { refreshDisplayTitles() }
            .launchIn(scope)
        refreshDisplayTitles()
        return ts
    }

    /**
     * 在新的干净终端连接中恢复远端 tmux；同一主机同名 tmux 已有活会话时直接复用。
     * 这避免向任意前台程序/半输入命令盲注入 `tmux attach`，也杜绝 tmux 内再嵌套 tmux。
     * 启动时按用户可识别的名称原子 attach-or-create，不把刷新时拿到的临时 `$N` ID 带到新连接。
     */
    fun openTmux(
        source: TermSession,
        target: TmuxSession,
        jumpHost: Host? = null,
        detachOthers: Boolean = false,
        term: String? = null,
        host: Host = source.host,
    ): TermSession {
        if (!detachOthers) {
            _sessions.value.firstOrNull {
                it.usesConnection(host, jumpHost) &&
                    (it.remoteTmuxName.value == target.name || it.remoteTmuxId.value == target.id) &&
                    it.alive.value
            }?.let { return it }
        }

        return open(
            host = host,
            jumpHost = jumpHost,
            initialTitle = "tmux · ${target.name}",
            // 选择器「新建」走同一条路（`new-session -A` 原子创建），此时还没有远端 ID；
            // 空串不能当成合法 ID，否则关闭确认等按 ID 判断的分支会误判。
            remoteTmuxId = target.id.takeIf { it.isNotBlank() },
            remoteTmuxName = target.name,
            startupCommand = Tmux.attachOrCreateCommand(
                target.name,
                detachOthers,
                term ?: source.negotiatedTerm.value,
            ),
        ).also { it.negotiatedTerm.value = term ?: source.negotiatedTerm.value }
    }

    /** A new SSH channel attaches to the named server PTY; opening another tab never types into it. */
    fun openZmx(source: TermSession, name: String, jumpHost: Host? = null, host: Host = source.host): TermSession {
        _sessions.value.firstOrNull {
            it.usesConnection(host, jumpHost) && it.remoteZmxName.value == name && it.alive.value
        }?.let { return it }
        return open(
            host = host,
            jumpHost = jumpHost,
            initialTitle = name,
            remoteZmxName = name,
            remoteZmxHostId = source.remoteZmxHostId.value,
            startupCommand = Zmx.attachCommand(name),
        )
    }

    private fun sameZmxHost(local: TermSession, hostId: String, remoteHostId: String?): Boolean =
        if (local.remoteZmxHostId.value != null && remoteHostId != null)
            local.remoteZmxHostId.value == remoteHostId
        else local.host.id == hostId

    /** Only successful discovery changes remote liveness; a broken SSH channel does not. */
    fun reconcileZmx(source: TermSession, result: ZmxDiscovery.Ready) {
        if (get(source.id) == null) return
        val identity = result.hostId ?: source.remoteZmxHostId.value
        source.remoteZmxHostId.value = identity
        val locals = _sessions.value.filter { sameZmxHost(it, source.host.id, identity) }
        locals.forEach { local ->
            local.remoteZmxHostId.value = identity
            local.remoteZmxName.value?.let { name ->
                local.remoteZmxRunning.value = result.sessions.any { it.name == name }
            }
        }
        locals.filter { it.remoteZmxName.value != null }.forEach { deduplicateZmx(it) }
    }

    private fun deduplicateZmx(source: TermSession) {
        val name = source.remoteZmxName.value ?: return
        if (get(source.id) == null) return
        val matching = _sessions.value.filter {
            it.remoteZmxName.value == name &&
                sameZmxHost(it, source.host.id, source.remoteZmxHostId.value)
        }
        val latest = matching.maxByOrNull { it.startedAt } ?: return
        val duplicates = matching.filter { it.id != latest.id }
        duplicates.forEach { older ->
            inheritZmxDraft(latest.workspace, older.workspace)
            close(older.id)
        }
    }

    private fun inheritZmxDraft(target: TerminalWorkspace, previous: TerminalWorkspace) {
        if (target === previous) return
        if (target.draft.value.text.isEmpty()) target.draft.value = previous.draft.value
        if (target.savedDraft.value.text.isEmpty()) target.savedDraft.value = previous.savedDraft.value
        target.persist()
    }

    /** 根据实时标题冲突派生复制标记；用户自定义标题具有绝对优先级。 */
    private fun refreshDisplayTitles() {
        val list = _sessions.value
        val baseById = list.associate { ts ->
            ts.id to TermSession.composeTitle(ts.host.useMosh, ts.title.value, ts.customTitle.value, ts.baseTitle)
        }
        val collisionCount = list.groupingBy { ts ->
            ts.host.id to baseById.getValue(ts.id)
        }.eachCount()

        list.forEach { ts ->
            val base = baseById.getValue(ts.id)
            val collides = collisionCount.getValue(ts.host.id to base) > 1
            ts.updateDisplayTitle(
                TermSession.disambiguateTitle(base, ts.customTitle.value, ts.copyMark, collides)
            )
        }
    }

    /**
     * 断开/关闭远端 tmux 后，关联的 Moke 终端已回到普通 shell，不应继续标成“当前”。
     *
     * 名称也要参与匹配：从选择器「新建」出来的终端在第一次刷新之前 `remoteTmuxId` 还是 null，
     * 只按 ID 清会漏掉它——于是面板已经把会话 detach 掉了，顶栏还挂着「当前 tmux 会话」。
     * 同一主机上 tmux 会话名是唯一的，按名匹配不会误伤别的会话。
     */
    fun clearTmuxAssociation(hostId: String, remoteId: String, remoteName: String? = null) {
        _sessions.value
            .filter {
                it.host.id == hostId &&
                    (it.remoteTmuxId.value == remoteId ||
                        (remoteName != null && it.remoteTmuxName.value == remoteName))
            }
            .forEach {
                it.remoteTmuxId.value = null
                it.remoteTmuxName.value = null
            }
    }

    /** 外部重启 server / 重命名 / 删除后，以名称优先、ID 兜底更新或清理本地关联。 */
    fun reconcileTmuxAssociations(hostId: String, remoteSessions: List<TmuxSession>) {
        _sessions.value
            .filter { it.host.id == hostId && it.remoteTmuxName.value != null }
            .forEach { local ->
                val match = Tmux.resolveAssociation(
                    local.remoteTmuxId.value,
                    local.remoteTmuxName.value,
                    remoteSessions,
                )
                if (match == null) {
                    local.remoteTmuxId.value = null
                    local.remoteTmuxName.value = null
                } else {
                    local.remoteTmuxId.value = match.id
                    local.remoteTmuxName.value = match.name
                }
            }
    }

    /** 面板重命名成功后同步所有指向该精确远端会话的本地终端。 */
    fun renameTmuxAssociation(hostId: String, remoteId: String, newName: String) {
        _sessions.value
            .filter { it.host.id == hostId && it.remoteTmuxId.value == remoteId }
            .forEach { it.remoteTmuxName.value = newName }
    }

    /** 动态标题基座（OSC 上报前）：优先 `user@host`；缺 host 回落 displayName、缺 user 只用 host。 */
    private fun baseTitleOf(host: Host): String = when {
        host.host.isBlank() -> host.displayName
        host.username.isBlank() -> host.host
        else -> "${host.username}@${host.host}"
    }

    /** 复制会话标记 "(n)"：在同一主机现有会话已用标记中取未占用的最小 n≥2（未标记会话隐含为 1）。 */
    private fun nextCopyMark(hostId: String): String {
        val used = _sessions.value
            .filter { it.host.id == hostId }
            .mapNotNull { it.copyMark?.trim()?.removeSurrounding("(", ")")?.toIntOrNull() }
            .toSet()
        var n = 2
        while (n in used) n++
        return "($n)"
    }

    fun get(id: String): TermSession? = _sessions.value.firstOrNull { it.id == id }

    /** 拖动重排：按给定的 id 顺序重排会话列表（仅内存）。未知 id 忽略、缺失的追加在末尾。 */
    fun reorder(orderedIds: List<String>) {
        _sessions.update { list ->
            val byId = list.associateBy { it.id }
            val front = orderedIds.mapNotNull { byId[it] }
            val rest = list.filter { it.id !in orderedIds }
            (front + rest).takeIf { it.size == list.size } ?: list
        }
    }

    /** 关闭并从列表移除（关传输幂等）。 */
    fun close(id: String) {
        val ts = get(id) ?: return
        titleObservers.remove(id)?.cancel()
        forwardObservers.remove(id)?.cancel()
        (ts.transport as? ForwardCapable)?.let { ts.forwards?.disconnect(it) }
        TerminalAlerts.cancel(appContext, id)
        runCatching { ts.session.finishIfRunning() }
        _sessions.update { list -> list.filterNot { it.id == id } }
        refreshDisplayTitles()
    }
}
