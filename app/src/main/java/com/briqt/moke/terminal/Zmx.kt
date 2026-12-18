/* Added for Resume Terminal, a personal Moke fork, 2026-09-30 to 2026-10-01.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.briqt.moke.terminal

import java.net.URLDecoder
import org.bouncycastle.util.encoders.Base64
import org.json.JSONObject

data class ZmxOccupancy(val name: String, val device: String, val token: String)

sealed interface ZmxNotice {
    data class Busy(val occupancy: ZmxOccupancy) : ZmxNotice
    data object Attached : ZmxNotice
    data class Taken(val device: String) : ZmxNotice
}

/** A running PTY on the remote machine. zmx keeps it alive after SSH disconnects. */
data class ZmxSession(
    val name: String,
    val pid: Long,
    val clients: Int,
    val created: Long,
    val cwd: String,
    val title: String? = null,
)

enum class ZmxPhase { IDLE, CHECKING, INSTALLING, READY, NOT_INSTALLED, ERROR }

data class ZmxUiState(
    val phase: ZmxPhase = ZmxPhase.IDLE,
    val check: HostCheck? = null,
    val sessions: List<ZmxSession> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
    val notice: String? = null,
    val exclusiveReady: Boolean = false,
    val hostId: String? = null,
    val titleTrackingReady: Boolean = false,
)

sealed interface ZmxDiscovery {
    data object NotInstalled : ZmxDiscovery
    data class Ready(val sessions: List<ZmxSession>, val exclusiveReady: Boolean = false,
        val hostId: String? = null, val titleTrackingReady: Boolean = false) : ZmxDiscovery
    data object Malformed : ZmxDiscovery
    data class Failed(val output: String) : ZmxDiscovery
}

data class ZmxActionResult(val ok: Boolean, val output: String)

/** Commands use only the existing SSH connection; the phone never exposes a zmx socket. */
object Zmx {
    // A startup fallback reports through the existing OSC title callback, before starting the shell.
    const val FALLBACK_TITLE = "__RESUME_ZMX_TEMPORARY_SHELL__"
    private const val READY = "__MOKE_ZMX__:ready"
    private const val EXCLUSIVE_READY = "__MOKE_ZMX__:exclusive"
    private const val MISSING = "__MOKE_ZMX__:missing"
    private const val FAILED = "__MOKE_ZMX__:error"
    private const val ACTION = "__MOKE_ZMX_RC__:"
    private const val HOST = "__MOKE_ZMX_HOST__:"
    private const val TITLES_READY = "__MOKE_ZMX_TITLES__:ready"

    // The running Linux instance, account and socket directory identify a host
    // independently of SSH addresses, saved entries, ports and jump hosts.
    private val HOST_COMMAND = "python3 -I -B -c " + quote(
        "import hashlib,os; " +
            "boot=open('/proc/sys/kernel/random/boot_id').read().strip(); " +
            "machine=open('/etc/machine-id').read().strip() if os.path.isfile('/etc/machine-id') else ''; " +
            "identity='\\0'.join((machine,boot,str(os.getuid()),os.path.realpath(os.environ['ZMX_DIR']))); " +
            "print('$HOST'+hashlib.sha256(identity.encode()).hexdigest())"
    ) + " 2>/dev/null || true; "

    // SSH exec uses a non-interactive shell, which often omits ~/.local/bin from PATH.
    private const val RESOLVE =
        "export ZMX_DIR=\"\$HOME/.local/state/resume-terminal/zmx\" ZMX_NO_DETACH_KEY=1; " +
        "unset ZMX_SESSION_PREFIX ZMX_SESSION; " +
        "Z=\"\$HOME/.local/share/resume-terminal/bin/zmx\"; " +
        "if [ ! -x \"\$Z\" ]; then Z=\$(command -v zmx 2>/dev/null || true); " +
        "[ -n \"\$Z\" ] || Z=\"\$HOME/.local/bin/zmx\"; fi; "

    val DISCOVER_CMD = "sh -c " + quote("printf '\\n'; " + RESOLVE +
        "if [ ! -x \"\$Z\" ]; then printf '$MISSING\\n'; " +
        "else O=\$(\"\$Z\" list 2>/dev/null); R=\$?; " +
        "if [ \"\$R\" = 0 ]; then " +
        "H=\"\$HOME/.local/bin/remote-work\"; " +
        "if [ -x \"\$H\" ] && command -v python3 >/dev/null 2>&1 && " +
        "grep -Fq 'RESUME_SINGLE_DEVICE_V1' \"\$H\" && " +
        "grep -Fq 'RESUME_TERMINAL_RESET_V1' \"\$H\"; then printf '$EXCLUSIVE_READY\\n'; " +
        "else printf '$READY\\n'; fi; " + HOST_COMMAND +
        "if [ -x \"\$H\" ] && command -v python3 >/dev/null 2>&1 && " +
        "grep -Fq 'RESUME_TERMINAL_TITLE_V1' \"\$H\"; then printf '$TITLES_READY\\n'; fi; " +
        "else printf '$FAILED\\n'; O=\$(\"\$Z\" list 2>&1); fi; printf '%s' \"\$O\"; fi")

    fun parseDiscovery(output: String): ZmxDiscovery {
        val lines = output.lineSequence().filter { it.isNotBlank() }
            .dropWhile { !it.trimStart().startsWith("__MOKE_ZMX__:") }.toList()
        if (lines.isEmpty()) return ZmxDiscovery.Malformed
        return when (lines.first().trim()) {
            MISSING -> ZmxDiscovery.NotInstalled
            FAILED -> ZmxDiscovery.Failed(lines.drop(1).joinToString("\n"))
            READY, EXCLUSIVE_READY -> {
                val identityLine = lines.getOrNull(1)?.takeIf { it.startsWith(HOST) }
                val hostId = identityLine?.removePrefix(HOST)
                if (hostId != null && !hostId.matches(Regex("[0-9a-f]{64}")))
                    return ZmxDiscovery.Malformed
                val afterIdentity = lines.drop(if (identityLine != null) 2 else 1)
                val titleTrackingReady = afterIdentity.firstOrNull() == TITLES_READY
                val entries = afterIdentity.drop(if (titleTrackingReady) 1 else 0)
                val sessions = entries.mapNotNull(::parseSession)
                if (sessions.size == entries.size) ZmxDiscovery.Ready(
                    sessions.distinctBy { it.name }, lines.first().trim() == EXCLUSIVE_READY, hostId,
                    titleTrackingReady)
                else ZmxDiscovery.Malformed
            }
            else -> ZmxDiscovery.Malformed
        }
    }

    private fun parseSession(line: String): ZmxSession? {
        val fields = line.trim().split('\t').associate { field ->
            val index = field.indexOf('=')
            if (index < 1) return null
            field.substring(0, index).trim() to field.substring(index + 1)
        }
        val name = fields["name"]?.takeIf { it.isNotBlank() } ?: return null
        return ZmxSession(
            name = name,
            pid = fields["pid"]?.toLongOrNull() ?: return null,
            clients = fields["clients"]?.toIntOrNull() ?: return null,
            created = fields["created"]?.toLongOrNull() ?: return null,
            cwd = fields["cwd"].orEmpty(),
            title = fields["resume_title"]?.let { encoded ->
                val padded = encoded.replace('-', '+').replace('_', '/')
                    .padEnd((encoded.length + 3) / 4 * 4, '=')
                runCatching { String(Base64.decode(padded), Charsets.UTF_8) }
                    .getOrNull()?.filterNot(Character::isISOControl)?.trim()?.take(256)
                    ?.takeIf { it.isNotEmpty() }
            },
        )
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    fun validName(name: String): Boolean = name.isNotBlank() &&
        name.toByteArray(Charsets.UTF_8).size <= 64 && !name.startsWith('-') && name !in setOf(".", "..") &&
        name.none { it == '/' || it == '\\' || Character.isISOControl(it) }

    /** Control notices use the SSH terminal stream, separate from task input. */
    fun parseNotice(rawTitle: String?): ZmxNotice? = runCatching {
        val title = rawTitle?.removePrefix("[mosh] ") ?: return null
        if (!title.startsWith("__RESUME_ZMX_") || title.length > 4096)
            return null
        val kind = listOf("BUSY", "ATTACHED", "TAKEN").firstOrNull {
            title.startsWith("__RESUME_ZMX_" + it + "__")
        } ?: return null
        val payload = JSONObject(URLDecoder.decode(
            title.removePrefix("__RESUME_ZMX_" + kind + "__"), "UTF-8"))
        when (kind) {
            "BUSY" -> {
                val name = payload.getString("name")
                val device = payload.getString("device")
                val token = payload.getString("token")
                if (!validName(name) || device.isBlank() || device.length > 160 ||
                    token.isBlank() || token.length > 128) return null
                ZmxNotice.Busy(ZmxOccupancy(name, device, token))
            }
            "TAKEN" -> payload.getString("device").takeIf { it.isNotBlank() && it.length <= 160 }
                ?.let(ZmxNotice::Taken)
            else -> ZmxNotice.Attached
        }
    }.getOrNull()

    fun takeoverReply(occupancy: ZmxOccupancy): String = JSONObject()
        .put("action", "takeover").put("expected", occupancy.token).toString() + "\n"

    /** Attach by stable name. Saved sessions can require an existing PTY to avoid false restoration. */
    fun attachCommand(name: String, existingOnly: Boolean = false): String {
        val script = RESOLVE +
            "plain_shell() { printf '\\033]0;$FALLBACK_TITLE\\007'; " +
            "exec \"\${SHELL:-/bin/sh}\" -l; }; " +
            "if [ ! -x \"\$Z\" ] || ! \"\$Z\" version >/dev/null 2>&1; then " +
            "echo 'zmx is unavailable. Using a temporary shell.'; " +
            "plain_shell; fi; " +
            (if (existingOnly) {
                "if ! \"\$Z\" list --short | grep -Fqx -- \"\$1\"; then " +
                    "echo 'Saved terminal no longer exists. Choose another from the terminal list.'; " +
                    "plain_shell; fi; "
            } else "") +
            "H=\"\$HOME/.local/bin/remote-work\"; " +
            "if [ ! -x \"\$H\" ] || ! command -v python3 >/dev/null 2>&1 || " +
            "! grep -Fq 'RESUME_SINGLE_DEVICE_V1' \"\$H\" || " +
            "! grep -Fq 'RESUME_TERMINAL_RESET_V1' \"\$H\"; then " +
            "echo 'Update the Linux companion from the terminal list to enable single-device access.'; " +
            "plain_shell; fi; " +
            "python3 -I -B \"\$H\" --app --device '手机' " +
            (if (existingOnly) "--existing-only " else "") +
            "\"\$1\"; R=\$?; exit \"\$R\""
        return "sh -c ${quote(script)} sh ${quote(name)}"
    }

    fun killCommand(name: String): String = actionCommand("\"\$Z\" kill ${quote(name)}")

    private fun actionCommand(command: String): String = "sh -c " + quote(RESOLVE +
        "O=\$({ if [ -x \"\$Z\" ]; then $command; else echo 'zmx is not installed'; exit 127; fi; } 2>&1); " +
        "R=\$?; printf '\\n$ACTION%s\\n' \"\$R\"; printf '%s' \"\$O\"")

    fun parseAction(output: String): ZmxActionResult? {
        val lines = output.lineSequence().dropWhile { !it.trimStart().startsWith(ACTION) }.iterator()
        if (!lines.hasNext()) return null
        val code = lines.next().trim().removePrefix(ACTION).toIntOrNull() ?: return null
        val body = lines.asSequence().joinToString("\n").trim()
        return ZmxActionResult(code == 0, body)
    }
}
