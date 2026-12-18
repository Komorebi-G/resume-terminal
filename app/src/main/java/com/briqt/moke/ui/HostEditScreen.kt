/* Modified for Resume Terminal (personal Moke fork), 2026-10-01.
 * Original copyright and licenses retained; see COPYRIGHT.md. */
package com.briqt.moke.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Switch
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.briqt.moke.R
import com.briqt.moke.data.AuthType
import com.briqt.moke.data.Host
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.PortForwards
import com.briqt.moke.ui.theme.MokeDimens

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostEditScreen(
    initial: Host?,
    allHosts: List<Host>,
    onSave: (Host) -> Unit,
    onCancel: () -> Unit,
    /** 该 host:port 已记录的指纹（null=无记录），用于「清除已保存的主机指纹」。 */
    savedFingerprint: String? = null,
    onSaveAndConnect: ((Host) -> Unit)? = null,
    onClearFingerprint: (String, Int) -> Unit = { _, _ -> },
) {
    val base = remember(initial) { initial ?: Host(persistence = SessionPersistence.ZMX, confirmPorts = true) }
    var advanced by remember { mutableStateOf(false) }
    var showForwards by remember { mutableStateOf(false) }
    var label by remember { mutableStateOf(base.label) }
    var host by remember { mutableStateOf(normalizeAddress(base.host)) }
    var port by remember { mutableStateOf(base.port.toString()) }
    var username by remember { mutableStateOf(base.username) }
    var authType by remember { mutableStateOf(base.authType) }
    var password by remember { mutableStateOf(base.password) }
    var privateKey by remember { mutableStateOf(base.privateKeyPem) }
    var passphrase by remember { mutableStateOf(base.passphrase) }
    // 凭据默认遮蔽，由眼睛开关逐个揭示（新建时私钥为空，直接展开编辑框）。
    var showPassword by remember { mutableStateOf(false) }
    var showPassphrase by remember { mutableStateOf(false) }
    var showPrivateKey by remember { mutableStateOf(base.privateKeyPem.isBlank()) }
    var useMosh by remember { mutableStateOf(base.useMosh) }
    var jumpHostId by remember { mutableStateOf(base.jumpHostId) }
    var startupCommand by remember { mutableStateOf(base.startupCommand) }
    var loginCommand by remember { mutableStateOf(base.loginCommand) }
    var forwardPorts by remember { mutableStateOf(base.forwardPorts) }
    var mode by remember { mutableStateOf(PortForwards.Settings.from(base).mode) }
    var ignoredPorts by remember { mutableStateOf(base.ignoredPorts) }
    // 非法项不静默丢弃：列出来并禁止保存，免得用户以为配好了、连上却什么都没转。
    val fixed = remember(forwardPorts) { PortForwards.parseRules(forwardPorts) }
    val ignored = remember(ignoredPorts) { PortForwards.parsePorts(ignoredPorts) }
    val invalidRules = fixed.invalid.isNotEmpty() || ignored.invalid.isNotEmpty()
    val validPort = PortForwards.port(port) != null
    var group by remember { mutableStateOf(base.group) }
    var persistence by remember { mutableStateOf(base.persistence) }
    var fingerprintCleared by remember { mutableStateOf(false) }
    var confirmClearFingerprint by remember { mutableStateOf(false) }

    // 跳板机候选：其它主机（排除自身，避免自引用）。
    val jumpOptions = listOf(DropdownOption(id = "", title = stringResource(R.string.jump_none))) +
        allHosts.filter { it.id != base.id }.map { h ->
            DropdownOption(id = h.id, title = h.displayName, subtitle = "${h.username}@${h.host}:${h.port}")
        }
    // 已有分组（动态枚举：来自各主机的 group 字段，无独立管理；无主机使用的分组自然不出现）。
    val existingGroups = allHosts.mapNotNull { it.group.trim().ifBlank { null } }.distinct().sorted()

    val canSave = host.isNotBlank() && username.isNotBlank() && validPort && !invalidRules &&
        (authType != AuthType.KEY || privateKey.isNotBlank())
    fun save(action: (Host) -> Unit) {
        if (!canSave) return
        action(base.copy(
            label = label.trim(), host = host.trim(), port = port.toInt(), username = username.trim(),
            authType = authType, password = password, privateKeyPem = privateKey, passphrase = passphrase,
            useMosh = useMosh, jumpHostId = jumpHostId, startupCommand = startupCommand.trim(),
            loginCommand = loginCommand.trim(), group = group.trim(),
            discoverPorts = mode != PortForwards.Mode.OFF, confirmPorts = mode == PortForwards.Mode.LIST,
            forwardPorts = fixed.items.joinToString(", "), ignoredPorts = ignored.ports.joinToString(", "),
            tmuxSessionName = base.tmuxSessionName.takeIf { persistence == SessionPersistence.TMUX }.orEmpty(),
            zmxSessionName = base.zmxSessionName.takeIf { persistence == SessionPersistence.ZMX }.orEmpty(),
            persistence = persistence,
        ))
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(if (initial == null) R.string.add_host else R.string.host_edit_title),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back))
                    }
                },
                actions = {
                    TextButton(enabled = canSave, onClick = { save(onSave) }) {
                        Text(stringResource(R.string.action_save), fontWeight = FontWeight.SemiBold)
                    }
                },
                expandedHeight = MokeDimens.topBarHeight,
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                    navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
                ),
            )
        },
    ) { padding ->
        // 输入密集页：整体输入文字收一档到 bodyMedium（14sp）更精致；标签/按钮各用其默认排版，不受影响。
        CompositionLocalProvider(LocalTextStyle provides MaterialTheme.typography.bodyMedium) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                // Keep the edited field above the IME. Save stays in the top bar.
                .consumeWindowInsets(padding)
                .imePadding()
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            OutlinedTextField(
                value = label, onValueChange = { label = it },
                label = { Text(stringResource(R.string.field_name)) }, singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = host, onValueChange = { host = normalizeAddress(it) },
                    label = { Text(stringResource(R.string.field_host)) }, singleLine = true,
                    placeholder = { Text("192.168.1.20") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    modifier = Modifier.weight(2f),
                )
                OutlinedTextField(
                    value = port, onValueChange = { port = it.trim() },
                    isError = !validPort,
                    label = { Text(stringResource(R.string.field_port)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f),
                )
            }
            if (!validPort) Text(stringResource(R.string.host_port_invalid),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = username, onValueChange = { username = it },
                label = { Text(stringResource(R.string.field_username)) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                modifier = Modifier.fillMaxWidth(),
            )

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = authType == AuthType.PASSWORD,
                    onClick = { authType = AuthType.PASSWORD },
                    label = { Text(stringResource(R.string.field_password)) },
                )
                FilterChip(
                    selected = authType == AuthType.KEY,
                    onClick = { authType = AuthType.KEY },
                    label = { Text(stringResource(R.string.auth_key)) },
                )
            }

            if (authType == AuthType.PASSWORD) {
                OutlinedTextField(
                    value = password, onValueChange = { password = it },
                    label = { Text(stringResource(R.string.field_password)) }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { RevealToggle(showPassword) { showPassword = !showPassword } },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                // 私钥默认不明文显示（旁人一瞥即泄），只给一行摘要 + 眼睛开关；点开才显示可编辑的多行文本框。
                if (!showPrivateKey && privateKey.isNotBlank()) {
                    OutlinedTextField(
                        value = keySummary(privateKey),
                        onValueChange = {},
                        readOnly = true,
                        label = { Text(stringResource(R.string.field_private_key)) },
                        singleLine = true,
                        trailingIcon = { RevealToggle(false) { showPrivateKey = true } },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    OutlinedTextField(
                        value = privateKey, onValueChange = { privateKey = it },
                        label = { Text(stringResource(R.string.field_private_key)) },
                        trailingIcon = if (privateKey.isNotBlank()) {
                            { RevealToggle(true) { showPrivateKey = false } }
                        } else null,
                        modifier = Modifier.fillMaxWidth(),
                        minLines = 3, maxLines = 6,
                    )
                }
                OutlinedTextField(
                    value = passphrase, onValueChange = { passphrase = it },
                    label = { Text(stringResource(R.string.field_passphrase)) }, singleLine = true,
                    visualTransformation = if (showPassphrase) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { RevealToggle(showPassphrase) { showPassphrase = !showPassphrase } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            // 会话持久化：选 tmux 后，连接这台主机即进入 tmux 会话（记住过会话名就直接进）。
            RichDropdown(
                label = stringResource(R.string.host_persistence),
                options = listOf(
                    DropdownOption(
                        id = SessionPersistence.NONE.name,
                        title = stringResource(R.string.persistence_none),
                    ),
                    DropdownOption(
                        id = SessionPersistence.ZMX.name,
                        title = stringResource(R.string.persistence_zmx),
                    ),
                ) + if (base.persistence == SessionPersistence.TMUX) listOf(
                    DropdownOption(
                        id = SessionPersistence.TMUX.name,
                        title = stringResource(R.string.persistence_tmux),
                    ),
                ) else emptyList(),
                selectedId = persistence.name,
                onSelect = { persistence = SessionPersistence.valueOf(it) },
            )
            if (persistence == SessionPersistence.TMUX) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Icon(
                        Icons.Outlined.Info,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(R.string.host_persistence_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (persistence == SessionPersistence.ZMX) {
                Text(
                    stringResource(R.string.host_zmx_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (initial == null && onSaveAndConnect != null) {
                Button(onClick = { save(onSaveAndConnect) }, enabled = canSave, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.host_save_connect))
                }
            }
            OptionsHeader(stringResource(R.string.host_forward_settings), showForwards, invalidRules) {
                showForwards = !showForwards
            }
            if (showForwards) {
                ForwardModePicker(mode) { mode = it }
                PortField(forwardPorts, { forwardPorts = it }, fixed.invalid,
                    stringResource(R.string.field_forward_ports), stringResource(R.string.field_forward_ports_hint))
                PortField(ignoredPorts, { ignoredPorts = it }, ignored.invalid,
                    stringResource(R.string.field_ignored_ports), stringResource(R.string.field_ignored_ports_hint))
            }
            OptionsHeader(stringResource(R.string.host_connection_settings), advanced) { advanced = !advanced }
            if (advanced) {
                // 分组：可编辑下拉——点箭头列出已有分组、输入即可新建（动态枚举，无独立管理）。
                EditableDropdownField(
                    label = stringResource(R.string.field_group),
                    value = group,
                    onValueChange = { group = it },
                    options = existingGroups,
                    modifier = Modifier.fillMaxWidth(),
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(stringResource(R.string.label_protocol), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        SegmentedButton(
                            selected = !useMosh,
                            onClick = { useMosh = false },
                            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                        ) { Text("SSH") }
                        SegmentedButton(
                            selected = useMosh,
                            onClick = { useMosh = true },
                            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                        ) { Text("mosh") }
                    }
                }

                // 跳板机（可选）：仅在已有其它主机时展示。
                if (jumpOptions.size > 1) {
                    RichDropdown(
                        label = stringResource(R.string.field_jump_host),
                        options = jumpOptions,
                        selectedId = jumpHostId,
                        onSelect = { jumpHostId = it },
                    )
                    // mosh + 跳板机：跳板机只接引导那段 SSH，数据面(UDP)仍需目标从本机直达。
                    // 友好说明（info 图标 + 中性色），不硬禁、不吞——那个"UDP 直达、仅 SSH 受限"的窄场景仍成立。
                    if (useMosh && jumpHostId.isNotBlank()) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(
                                Icons.Outlined.Info,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                stringResource(R.string.mosh_jump_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }


                val startupEnabled = persistence == SessionPersistence.NONE
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    OutlinedTextField(
                        value = startupCommand, onValueChange = { startupCommand = it },
                        label = { Text(stringResource(R.string.field_startup_command)) },
                        placeholder = { Text(stringResource(R.string.startup_command_hint)) },
                        enabled = startupEnabled,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        stringResource(
                            if (startupEnabled) R.string.startup_command_help
                            else R.string.startup_command_persistence_note
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // 登录后自动执行：支持多行（每行一条命令，按序执行）；传输层按 "命令+\n" 原样下发。
                OutlinedTextField(
                    value = loginCommand, onValueChange = { loginCommand = it },
                    enabled = persistence == SessionPersistence.NONE,
                    label = { Text(stringResource(R.string.field_login_command)) },
                    placeholder = { Text(stringResource(R.string.login_command_hint)) },
                    minLines = 1, maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )

                // 主机指纹：服务器换过密钥时的自救路径。指纹按 host:port 存、与本条目无关，
                // 删除重建连接不会清除它——社区实报有人因此彻底连不上、只能清应用数据。
                if (host.isNotBlank()) {
                    if (confirmClearFingerprint) {
                        val target = KnownHosts.idOf(host.trim(), port.toIntOrNull() ?: 22)
                        ConfirmDialog(
                            title = stringResource(R.string.hostkey_clear),
                            message = stringResource(R.string.hostkey_clear_confirm, target),
                            confirmLabel = stringResource(R.string.action_clear_fingerprint),
                            destructive = true,
                            onConfirm = {
                                confirmClearFingerprint = false
                                onClearFingerprint(host.trim(), port.toIntOrNull() ?: 22)
                                fingerprintCleared = true
                            },
                            onDismiss = { confirmClearFingerprint = false },
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        TextButton(
                            // 清除后下次连接要重新确认指纹，属于安全相关的不可逆操作：二次确认。
                            onClick = { confirmClearFingerprint = true },
                            enabled = savedFingerprint != null && !fingerprintCleared,
                            contentPadding = PaddingValues(0.dp),
                        ) { Text(stringResource(R.string.hostkey_clear)) }
                        Text(
                            when {
                                fingerprintCleared -> stringResource(R.string.hostkey_cleared)
                                savedFingerprint != null ->
                                    stringResource(R.string.hostkey_clear_hint, savedFingerprint)
                                else -> stringResource(R.string.hostkey_none)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

            }

        }
        }
    }
}

@Composable
private fun OptionsHeader(label: String, expanded: Boolean, invalid: Boolean = false, onClick: () -> Unit) {
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f),
            color = if (invalid) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        Icon(if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
            stringResource(if (expanded) R.string.group_collapse else R.string.group_expand),
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PortField(value: String, change: (String) -> Unit, invalid: List<String>, label: String, hint: String) {
    OutlinedTextField(
        value = value, onValueChange = change,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingText = {
            Text(if (invalid.isEmpty()) hint else stringResource(R.string.field_forward_ports_invalid, invalid.joinToString(", ")))
        },
        isError = invalid.isNotEmpty(), singleLine = true, modifier = Modifier.fillMaxWidth(),
    )
}

/** 凭据字段尾部的「眼睛」开关：[revealed] 为真表示当前明文可见，点击即切换。 */
@Composable
private fun RevealToggle(revealed: Boolean, onToggle: () -> Unit) {
    IconButton(onClick = onToggle) {
        Icon(
            if (revealed) Icons.Filled.VisibilityOff else Icons.Filled.Visibility,
            contentDescription = stringResource(if (revealed) R.string.action_hide else R.string.action_reveal),
        )
    }
}

/**
 * 遮蔽态下私钥的一行摘要：从 PEM 头识别类型 + 长度，让人确认"存的是哪把钥匙"而不暴露内容。
 * 只做字符串匹配，不解析密钥本体（避免为一行 UI 文案引入解析开销与失败分支）。
 */
private fun keySummary(pem: String): String {
    val kind = when {
        pem.contains("OPENSSH PRIVATE KEY") -> "OpenSSH"
        pem.contains("RSA PRIVATE KEY") -> "RSA"
        pem.contains("EC PRIVATE KEY") -> "EC"
        pem.contains("DSA PRIVATE KEY") -> "DSA"
        pem.contains("ENCRYPTED PRIVATE KEY") -> "PKCS#8 (encrypted)"
        pem.contains("PRIVATE KEY") -> "PKCS#8"
        else -> "?"
    }
    return "•••••••• $kind · ${pem.trim().length} chars"
}

// Chinese keyboards may emit an ideographic full stop even in a URL field.
internal fun normalizeAddress(value: String) = value.replace('。', '.').replace('．', '.')
    .replace('｡', '.').replace('：', ':')
