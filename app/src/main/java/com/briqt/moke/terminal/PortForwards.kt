// SPDX-License-Identifier: GPL-3.0-or-later
package com.briqt.moke.terminal

import com.briqt.moke.data.Host
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import net.schmizz.sshj.SSHClient
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket

/** SSH reuses its authenticated session. Mosh holds its control client only during traffic. */
interface ForwardCapable {
    fun acquireForwardClient(): SSHClient?
    fun releaseForwardClient()
}

class PortForwards(host: Host) {
    enum class Mode { AUTOMATIC, LIST, OFF }
    enum class Source { FIXED, MANUAL, AUTOMATIC }
    enum class State { ACTIVE, FAILED }
    enum class Issue { IN_USE, BIND, REMOTE, DISCONNECTED, PAUSED }
    enum class Discovery { IDLE, ACTIVE, UNAVAILABLE }

    data class Rule(val remote: Int, val local: Int? = null) {
        init {
            require(remote in 1..65535 && (local == null || local in 1..65535))
        }
        override fun toString() = if (local == null) remote.toString() else "$remote:$local"
    }
    data class Rules(val items: List<Rule>, val invalid: List<String>)
    data class Parsed(val ports: List<Int>, val invalid: List<String>)

    data class Settings(val mode: Mode, val fixed: List<Rule>, val ignored: Set<Int>) {
        fun applyTo(host: Host) = host.copy(
            discoverPorts = mode != Mode.OFF, confirmPorts = mode == Mode.LIST,
            forwardPorts = fixed.joinToString(", "), ignoredPorts = ignored.joinToString(", "),
        )

        fun withRule(rule: Rule, remember: Boolean): Settings {
            val rest = fixed.filter { it.remote != rule.remote }
            return copy(fixed = if (remember) rest + rule else rest)
        }

        companion object {
            fun from(host: Host) = Settings(
                when {
                    !host.discoverPorts -> Mode.OFF
                    host.confirmPorts -> Mode.LIST
                    else -> Mode.AUTOMATIC
                },
                parseRules(host.forwardPorts).items,
                parsePorts(host.ignoredPorts).ports.toSet(),
            )
        }
    }

    data class Entry(
        val rule: Rule,
        val remoteHost: String,
        val localPort: Int,
        val source: Source,
        val process: String = "",
        val issue: Issue? = null,
    ) {
        val remotePort get() = rule.remote
        val state get() = if (localPort > 0) State.ACTIVE else State.FAILED
        val localUrl get() = "http://127.0.0.1:$localPort/"
    }

    private val sshPort = host.port
    private val _entries = MutableStateFlow<List<Entry>>(emptyList())
    val entries = _entries.asStateFlow()
    private val _stopped = MutableStateFlow<List<Entry>>(emptyList())
    val stopped = _stopped.asStateFlow()
    private val _paused = MutableStateFlow(false)
    val paused = _paused.asStateFlow()
    private val _connections = MutableStateFlow(0)
    val connections = _connections.asStateFlow()
    private val _settings = MutableStateFlow(Settings.from(host))
    val settings = _settings.asStateFlow()
    private val _candidates = MutableStateFlow<List<PortDiscovery.Service>>(emptyList())
    val candidates = _candidates.asStateFlow()
    private val _discovery = MutableStateFlow(Discovery.IDLE)
    val discovery = _discovery.asStateFlow()

    private val listeners = mutableMapOf<Int, ForwardListener>()
    private val owners = linkedMapOf<ForwardCapable, () -> List<PortDiscovery.Service>?>()
    private val refreshSignal = Channel<Unit>(Channel.CONFLATED)
    private var discoveryJob: Job? = null
    private var suspended = emptyList<Entry>()
    private var revision = 0L

    /** Only established connections participate, even when an occupied terminal is awaiting takeover. */
    @Synchronized
    internal fun connect(owner: ForwardCapable, scan: () -> List<PortDiscovery.Service>?) {
        if (owners.put(owner, scan) != null) return
        _connections.value = owners.size
        if (owners.size == 1) {
            applyFixed()
            restartDiscovery()
        }
    }

    @Synchronized
    internal fun disconnect(owner: ForwardCapable) {
        if (owners.remove(owner) == null) return
        _connections.value = owners.size
        if (owners.isEmpty()) {
            releaseListeners()
            suspended = emptyList()
            _stopped.value = emptyList()
            _paused.value = false
        }
        restartDiscovery()
    }

    fun refresh() { refreshSignal.trySend(Unit) }

    private fun restartDiscovery() {
        val epoch = ++revision
        discoveryJob?.cancel()
        _candidates.value = emptyList()
        _discovery.value = Discovery.IDLE
        if (_paused.value || _settings.value.mode == Mode.OFF) return
        val scan = owners.values.firstOrNull() ?: return
        refreshSignal.tryReceive()
        discoveryJob = CoroutineScope(Dispatchers.IO).launch {
            while (isActive) {
                val services = try { scan() } catch (_: IOException) { null }
                synchronized(this@PortForwards) {
                    if (epoch != revision) return@launch
                    _discovery.value = if (services == null) Discovery.UNAVAILABLE else Discovery.ACTIVE
                    if (services != null) reconcile(services)
                }
                withTimeoutOrNull(5000) { refreshSignal.receive() }
            }
        }
    }

    private fun reconcile(services: List<PortDiscovery.Service>) {
        val prefs = _settings.value
        val excluded = prefs.ignored + sshPort + prefs.fixed.map { it.remote } + _stopped.value.map { it.remotePort }
        val available = services.filterNot { it.port in excluded }
        val automatic = available.filter { prefs.mode == Mode.AUTOMATIC && it.automatic }.associateBy { it.port }
        _entries.value.filter { it.source == Source.AUTOMATIC && automatic[it.remotePort]?.host != it.remoteHost }
            .forEach { remove(it.remotePort) }
        automatic.values.forEach { service ->
            if (_entries.value.none { it.remotePort == service.port && (it.source != Source.AUTOMATIC || it.state == State.ACTIVE) })
                bind(Rule(service.port), service.host, Source.AUTOMATIC, service.process)
        }
        _candidates.value = available.filterNot { it.port in automatic }
    }

    @Synchronized
    fun configure(prefs: Settings) {
        val previous = _settings.value
        if (previous == prefs) return
        _settings.value = prefs
        val desired = prefs.fixed.associateBy { it.remote }
        _entries.value.filter {
            (it.source == Source.FIXED && it.remotePort !in desired) ||
                (it.source == Source.AUTOMATIC && (prefs.mode != Mode.AUTOMATIC || it.remotePort in prefs.ignored))
        }.forEach { remove(it.remotePort) }
        // Keep a stop across unrelated settings edits. A newly configured rule
        // for that port is an explicit request to start it again.
        _stopped.value = _stopped.value.filter { stopped ->
            val rule = desired[stopped.remotePort]
            if (rule == null) stopped.source != Source.FIXED else rule in previous.fixed
        }
        if (!_paused.value && owners.isNotEmpty()) applyFixed()
        restartDiscovery()
    }

    private fun applyFixed() {
        _settings.value.fixed.sortedBy { it.local == null }.forEach { rule ->
            if (_stopped.value.none { it.remotePort == rule.remote }) {
                val existing = entry(rule.remote)
                bind(rule, existing?.remoteHost ?: DEFAULT_REMOTE_HOST, Source.FIXED, existing?.process.orEmpty())
            }
        }
    }

    @Synchronized
    fun pause() {
        if (_paused.value) return
        _paused.value = true
        suspended = _entries.value.filter { it.source == Source.MANUAL }
        releaseListeners()
        restartDiscovery()
    }

    @Synchronized
    fun resume() {
        if (!_paused.value || owners.isEmpty()) return
        _paused.value = false
        applyFixed()
        suspended.sortedBy { it.rule.local == null }.forEach {
            if (entry(it.remotePort) == null) bind(it.rule, it.remoteHost, it.source, it.process)
        }
        suspended = emptyList()
        restartDiscovery()
    }

    /** A clicked URL reuses the actual mapping. It must not silently override a fixed rule. */
    @Synchronized
    fun start(remotePort: Int): Int? {
        val old = entry(remotePort)
        if (old?.state == State.ACTIVE) return old.localPort
        val saved = _settings.value.fixed.firstOrNull { it.remote == remotePort }
        val stopped = _stopped.value.firstOrNull { it.remotePort == remotePort }
        val rule = saved ?: stopped?.rule ?: old?.rule ?: Rule(remotePort)
        val result = add(rule, stopped?.remoteHost ?: old?.remoteHost ?: DEFAULT_REMOTE_HOST)
        return result.localPort.takeIf { it > 0 && result.issue == null }
    }

    @Synchronized
    fun add(rule: Rule, host: String = DEFAULT_REMOTE_HOST, temporary: Boolean = false,
            reportFailure: Boolean = true): Entry {
        val source = if (!temporary && rule in _settings.value.fixed) Source.FIXED else Source.MANUAL
        // The add/edit form owns the error until it closes. A failed attempt must
        // not create a duplicate row that blocks the next attempt.
        val result = bind(rule, host, source, reportFailure = reportFailure)
        if (result.state == State.ACTIVE) _stopped.value = _stopped.value.filterNot { it.remotePort == rule.remote }
        return result
    }

    @Synchronized
    fun restart(item: Entry) {
        val result = bind(item.rule, item.remoteHost, item.source, item.process)
        if (result.state == State.ACTIVE || entry(item.remotePort) != null)
            _stopped.value = _stopped.value.filterNot { it.remotePort == item.remotePort }
    }

    @Synchronized
    fun stop(port: Int) {
        val old = entry(port) ?: return
        _stopped.value = _stopped.value.filterNot { it.remotePort == port } + old
        _candidates.value = _candidates.value.filterNot { it.port == port }
        remove(port)
    }

    private fun entry(port: Int) = _entries.value.firstOrNull { it.remotePort == port }

    private fun update(item: Entry) {
        _entries.value = (_entries.value.filterNot { it.remotePort == item.remotePort } + item)
            .sortedWith(compareBy<Entry> { it.issue == null }.thenBy { it.source.ordinal }.thenBy { it.remotePort })
    }

    private fun remove(port: Int) {
        listeners.remove(port)?.close()
        _entries.value = _entries.value.filterNot { it.remotePort == port }
    }

    private fun releaseListeners() {
        listeners.values.forEach { it.close() }
        listeners.clear()
        _entries.value = emptyList()
    }

    private fun bind(rule: Rule, host: String, source: Source, process: String = "", reportFailure: Boolean = true): Entry {
        val port = rule.remote
        val old = entry(port)
        val desired = Entry(rule, host, 0, source, process)
        if (owners.isEmpty()) return desired.copy(issue = Issue.DISCONNECTED)
        if (_paused.value) return desired.copy(issue = Issue.PAUSED)
        if (old?.state == State.ACTIVE && old.remoteHost == host && (rule.local == old.localPort ||
                (rule.local == null && (old.rule.local == null || old.localPort == port)))) {
            // Re-selecting the working address clears a rejected local change.
            // A remote reachability warning belongs to the connection, not the edit.
            val active = old.copy(rule = rule, source = source, process = process,
                issue = old.issue?.takeIf { it == Issue.REMOTE })
            update(active)
            return active.copy(issue = null)
        }
        // Acquire the replacement listener before touching any in-flight requests.
        val socket = try {
            bindLocalSocket(port, rule.local)
        } catch (_: IOException) {
            val failed = desired.copy(issue = if (rule.local == null) Issue.BIND else Issue.IN_USE)
            if (reportFailure) {
                if (old?.state != State.ACTIVE) update(failed)
                else if (source == Source.FIXED) update(old.copy(issue = failed.issue, rule = rule, source = source))
            }
            return failed
        }
        val listener = ForwardListener(socket, host, port, transport = {
            synchronized(this) { owners.keys.firstOrNull() }
        }, onStatus = { sourceListener, ok ->
            synchronized(this) {
                if (listeners[port] === sourceListener) entry(port)?.let {
                    if (it.issue == Issue.REMOTE || it.issue == null) update(it.copy(issue = if (ok) null else Issue.REMOTE))
                }
            }
        }, onFailure = { failed ->
            synchronized(this) {
                if (listeners[port] === failed) {
                    listeners.remove(port)?.close()
                    entry(port)?.let { update(it.copy(localPort = 0, issue = Issue.BIND)) }
                }
            }
        })
        listeners.put(port, listener)?.close()
        return desired.copy(localPort = listener.localPort).also { update(it); listener.listen() }
    }

    companion object {
        private const val LOOPBACK = "127.0.0.1"
        const val DEFAULT_REMOTE_HOST = "localhost"
        private val separators = Regex("[,，\\s]+")
        internal fun port(value: String): Int? =
            value.takeIf { it.all { c -> c in '0'..'9' } }?.toIntOrNull()?.takeIf { it in 1..65535 }

        fun parseRules(text: String, mappings: Boolean = true): Rules {
            val rules = linkedMapOf<Int, Rule>()
            val invalid = mutableListOf<String>()
            for (token in text.trim().split(separators).filter { it.isNotEmpty() }) {
                val fields = token.split(':', '：')
                val remote = port(fields.first())
                val local = fields.getOrNull(1)?.let(::port)
                if (remote == null || fields.size > 2 || (fields.size == 2 && (!mappings || local == null))) {
                    invalid += token
                    continue
                }
                val rule = Rule(remote, local)
                if (rules[remote] == rule) continue
                if (remote in rules || (local != null && rules.values.any { it.local == local })) invalid += token
                else rules[remote] = rule
            }
            return Rules(rules.values.toList(), invalid)
        }

        fun parsePorts(text: String): Parsed = parseRules(text, mappings = false)
            .let { Parsed(it.items.map(Rule::remote), it.invalid) }

        internal fun bindLocalSocket(remotePort: Int, localPort: Int? = null): ServerSocket {
            require(remotePort in 1..65535 && (localPort == null || localPort in 1..65535))
            fun bind(port: Int): ServerSocket {
                val socket = ServerSocket()
                try {
                    socket.reuseAddress = true
                    socket.bind(InetSocketAddress(LOOPBACK, port))
                    return socket
                } catch (e: Exception) {
                    runCatching { socket.close() }
                    throw e
                }
            }
            if (localPort != null) return bind(localPort)
            return try { bind(remotePort) } catch (_: IOException) { bind(0) }
        }

        fun remotePortOf(url: String): Int? {
            if (!TerminalLinks.isLocal(url)) return null
            val scheme = url.substringBefore("://").lowercase()
            val authority = url.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            val suffix = if (authority.startsWith("[")) authority.substringAfter(']', "?")
                else authority.removePrefix(authority.substringBefore(':'))
            return when {
                suffix.isEmpty() -> if (scheme == "https") 443 else 80
                suffix.startsWith(':') -> port(suffix.drop(1))
                else -> null
            }
        }

        /**
         * 把远端的本机链接改写成手机上转发后的地址：只换主机与端口，保留协议、路径、查询与锚点。
         * 例：`http://localhost:5173/app?x=1` + 本地 41234 → `http://127.0.0.1:41234/app?x=1`。
         */
        fun rewriteToLocal(url: String, localPort: Int): String {
            val scheme = url.substringBefore("://")
            val rest = url.substringAfter("://")
            val cut = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            val tail = if (cut < 0) "" else rest.substring(cut)
            return "$scheme://127.0.0.1:$localPort$tail"
        }
    }
}
