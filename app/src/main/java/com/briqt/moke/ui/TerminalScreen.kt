/* Modified for Resume Terminal (personal Moke fork), 2026-10-01.
 * Original copyright and licenses retained; see COPYRIGHT.md. */
package com.briqt.moke.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.provider.Settings
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.material.icons.filled.Link
import androidx.compose.ui.text.style.TextOverflow
import com.briqt.moke.terminal.TerminalLinks
import com.briqt.moke.terminal.PortForwards
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.KeyboardAlt
import androidx.compose.material.icons.filled.KeyboardDoubleArrowDown
import androidx.compose.material.icons.filled.KeyboardDoubleArrowUp
import androidx.compose.material.icons.filled.KeyboardHide
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.layout.layout
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.core.view.doOnLayout
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.briqt.moke.R
import com.briqt.moke.data.KeyboardMode
import com.briqt.moke.data.ScrollMode
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.terminal.ComposerInput
import com.briqt.moke.terminal.QuickShortcut
import com.briqt.moke.terminal.KeySeq
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.channels.Channel
import com.briqt.moke.terminal.KeyId
import com.briqt.moke.terminal.ModKind
import com.briqt.moke.terminal.ModState
import com.briqt.moke.terminal.Modifiers
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.terminal.TerminalController
import com.briqt.moke.terminal.TerminalThemes
import com.briqt.moke.terminal.TerminalWorkspace
import com.briqt.moke.terminal.TmuxPhase
import com.briqt.moke.terminal.TmuxSession
import com.briqt.moke.terminal.ZmxPhase
import com.briqt.moke.ui.theme.MokeDimens
import com.briqt.moke.ui.theme.MokeMono
import com.briqt.moke.ui.theme.MokeShapes
import com.termux.view.TerminalView
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TerminalScreen(
    ts: TermSession,
    primaryFontId: String,
    fallbackFontId: String,
    fontSizeSp: Float,
    lineSpacing: Float,
    letterSpacing: Float,
    cursorStyle: Int,
    cursorBlink: Boolean,
    schemeId: String,
    extraKeysVisible: Boolean,
    keyboardMode: KeyboardMode,
    scrollMode: ScrollMode,
    confirmClose: Boolean,
    keepScreenOn: Boolean,
    resolveTypeface: (String, String) -> android.graphics.Typeface,
    onBack: () -> Unit,
    onReconnect: () -> Unit,
    onClose: () -> Unit,
    onEditHost: () -> Unit,
    onFontSize: (Float) -> Unit,
    onKeyboardMode: (KeyboardMode) -> Unit,
    onScrollMode: (ScrollMode) -> Unit,
    onToggleExtraKeys: () -> Unit,
    onTmuxRefresh: () -> Unit,
    onTmuxNew: (String) -> Unit,
    onTmuxRename: (String, String) -> Unit,
    onTmuxDetach: (String) -> Unit,
    onTmuxKill: (String) -> Unit,
    onTmuxAttach: (TmuxSession) -> Unit,
    onTmuxTakeOver: (TmuxSession) -> Unit,
    onZmxRefresh: () -> Unit,
    onZmxOpen: (String) -> Unit,
    onZmxKill: (String) -> Unit,
    onOpenFiles: () -> Unit,
    quickShortcut: QuickShortcut = QuickShortcut.SHIFT_LEFT,
    onQuickShortcut: (QuickShortcut) -> Unit = {},
    onZmxInstall: () -> Unit = {},
    onSaveForwards: suspend (PortForwards.Settings) -> Boolean = { false },
    pickerVisible: Boolean = false,
) {
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val alive by ts.alive.collectAsState()
    val connectFailed by ts.connectFailed.collectAsState()
    val zmxRunning by ts.remoteZmxRunning.collectAsState()
    val tmuxState by ts.tmuxState.collectAsState()
    val zmxState by ts.zmxState.collectAsState()
    val online by ts.connected.collectAsState()
    val remoteTmuxName by ts.remoteTmuxName.collectAsState()
    val remoteZmxName by ts.remoteZmxName.collectAsState()
    // 只有侧通道确认过"确实附加上了"才敢说「已离开 tmux」；tmux 缺失/启动失败会回落普通 shell，
    // 那种情况必须说清没附上，否则 UI 在撒谎。
    val tmuxAttached by ts.tmuxAttached.collectAsState()
    val tmuxRoute = if (ts.jumpHost != null) {
        stringResource(R.string.tmux_via_jump, ts.jumpHost.displayName)
    } else {
        ""
    }
    val tmuxTargetLabel = buildString {
        append(ts.host.protocol)
        append(" · ")
        if (ts.host.username.isNotBlank()) {
            append(ts.host.username)
            append('@')
        }
        append(ts.host.host)
        if (ts.host.port != 22) {
            append(':')
            append(ts.host.port)
        }
        if (tmuxRoute.isNotEmpty()) {
            append(" · ")
            append(tmuxRoute)
        }
    }
    var showTmux by remember(ts.id) { mutableStateOf(false) }
    var showZmx by remember(ts.id) { mutableStateOf(false) }
    val setupSnackbar = remember(ts.id) { SnackbarHostState() }
    var setupHintShown by rememberSaveable(ts.id) { mutableStateOf(false) }
    val setupHint = stringResource(R.string.zmx_plain_hint)
    val setupAction = stringResource(if (zmxState.check?.blocked == true || zmxState.phase == ZmxPhase.ERROR)
        R.string.zmx_host_status else R.string.zmx_setup)
    LaunchedEffect(zmxState.phase, online, showZmx) {
        if (online && !setupHintShown && !showZmx && remoteZmxName == null &&
            (zmxState.phase == ZmxPhase.NOT_INSTALLED || zmxState.phase == ZmxPhase.ERROR ||
                (zmxState.phase == ZmxPhase.READY && !zmxState.exclusiveReady))) {
            setupHintShown = true
            if (setupSnackbar.showSnackbar(setupHint, setupAction, withDismissAction = true,
                    duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed) showZmx = true
        }
    }
    var showForwards by remember(ts.id) { mutableStateOf(false) }
    val forwardEntries by (ts.forwards?.entries ?: NO_FORWARDS).collectAsState()
    // 键盘模式选择弹窗 / 关闭会话二次确认弹窗。
    var showKeyboardModeDialog by remember(ts.id) { mutableStateOf(false) }
    var showCloseConfirm by remember(ts.id) { mutableStateOf(false) }
    // 进入会话后探测远端 tmux；SSH 复用现有连接，mosh 走独立 SSH 控制连接。
    // 已有确定结论（装了 / 没装）就不再重探：从文件页返回、来回切会话都会重跑这个 effect，
    // 而 mosh 上一次探测就是一次完整 SSH 登录。列表在打开面板与每次管理动作后仍会实时刷新。
    LaunchedEffect(ts.id) {
        if (ts.host.persistence == SessionPersistence.ZMX) {
            val phase = ts.zmxState.value.phase
            // New shells are already checked by requestZmxPickerWhenReady.
            if ((phase == ZmxPhase.IDLE && remoteZmxName != null) || phase == ZmxPhase.ERROR) onZmxRefresh()
        } else if (ts.host.persistence == SessionPersistence.TMUX) {
            val phase = ts.tmuxState.value.phase
            if (phase == TmuxPhase.IDLE || phase == TmuxPhase.ERROR) onTmuxRefresh()
        }
    }
    // 修饰键三态（一次性/锁定/关）：附加键与面板共用一份状态，并同步给 controller 供 IME 输入使用。
    var mods by remember(ts.id) { mutableStateOf(Modifiers()) }
    // 全键盘面板是否展开（浮在终端之上，不挤压终端 → 不触发远端 resize）。
    var showQuickShortcut by remember(ts.id) { mutableStateOf(false) }
    var panelOpen by remember(ts.id) { mutableStateOf(false) }

    val workspace = ts.workspace
    var showComposer by workspace.composerOpen
    var reading by workspace.readerOpen
    // 顶栏 ⋮ 里的「修改标题」弹窗开关。
    var showTitleDialog by remember(ts.id) { mutableStateOf(false) }
    // 文本段草稿：提升到此，关闭 sheet 保留、发送后清空。
    var composerText by workspace.draft
    // 捏合缩放提示（持有当前 sp，非空即显示；2 秒后自动消失）。
    var zoomHintSp by remember(ts.id) { mutableStateOf<Float?>(null) }
    // 「无处可滚」提示：滑动落到既没有历史、也判不出方向键是否安全的状态时说明原因。
    // 不能只提示一次（之后就变回静默，用户以为坏了），也不能每次都弹（滑一下弹一次是噪音）：
    // 显示期间随滑动续期，隐藏后有一段静默窗口期，过了窗口再滑又会提示。
    var scrollHint by remember(ts.id) { mutableStateOf(false) }
    // 触发时间戳：每次滑动刷新它以续期；同时作为 LaunchedEffect 的 key 重置倒计时。
    var scrollHintAt by remember(ts.id) { mutableLongStateOf(0L) }
    var scrollHintHiddenAt by remember(ts.id) { mutableLongStateOf(0L) }
    // 当前滚屏位置（0 = 底部）：翻进历史时给一个「跳到底部」入口。
    // 此前回到底部只有两条路——反复滑，或随便敲个键（那会真的把字节发给远端）。
    var scrolledBack by remember(ts.id) { mutableStateOf(false) }
    // 单击命中的链接：非空即显示底部操作条（打开 / 复制），一段时间不操作自动收起。
    var tappedLink by remember(ts.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(tappedLink) {
        if (tappedLink != null) { delay(LINK_BAR_VISIBLE_MS); tappedLink = null }
    }

    val controller = ts.controller
    val scope = rememberCoroutineScope()
    // View 按会话 id 记忆：切换会话得到全新 View，attach 到既有 session 后滚屏/连接保留。
    val view = remember(ts.id) { TerminalView(context, null) }
    val imeTarget = WindowInsets.imeAnimationTarget
    val liveIme = WindowInsets.ime
    val viewportMotion = remember(view) { TerminalViewportMotion() }
    var inputAreaHeight by remember(view) { mutableIntStateOf(0) }
    var inputAreaTargetHeight by remember(view) { mutableIntStateOf(0) }
    var selectingText by remember(ts.id) { mutableStateOf(false) }
    var savedCommandDraft by workspace.savedDraft
    val composerFocusRequester = remember(ts.id) { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val imeVisible by rememberUpdatedState(WindowInsets.isImeVisible)
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val softwareKeyboardExpected = remember(configuration.keyboard, configuration.hardKeyboardHidden) {
        configuration.keyboard == Configuration.KEYBOARD_NOKEYS ||
            configuration.hardKeyboardHidden != Configuration.HARDKEYBOARDHIDDEN_NO ||
            Settings.Secure.getInt(context.contentResolver, "show_ime_with_hard_keyboard", 0) != 0
    }
    LaunchedEffect(workspace) {
        snapshotFlow { workspace.snapshot() }.collectLatest { state ->
            delay(250)
            workspace.persist(state)
        }
    }
    fun openReader() {
        keyboard?.hide()
        panelOpen = false
        tappedLink = null
        scrollHint = false
        zoomHintSp = null
        view.stopTextSelectionMode(true)
        workspace.readerText.value = terminalHistoryText(view)
        workspace.readerLine = 0
        workspace.readerOffset = 0
        reading = true
    }
    // Output taps should not switch IME routes while an unsent local draft exists.
    SideEffect {
        view.isFocusable = !showComposer
        view.isFocusableInTouchMode = !showComposer
        controller.onKeyboardRequested = {
            if (!reading && (!ts.alive.value || !ts.connected.value) && !showComposer) {
                showComposer = true
                true
            } else if (showComposer && !reading) {
                composerFocusRequester.requestFocus()
                keyboard?.show()
                true
            } else false
        }
    }
    fun closeComposer(showKeyboard: Boolean = true, requestKeyboardHide: Boolean = true) {
        showComposer = false
        focusManager.clearFocus(force = true)
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        if (showKeyboard) controller.showKeyboard() else {
            if (requestKeyboardHide) keyboard?.hide()
            view.requestFocus()
        }
    }
    // Each newly opened editor must first observe its own open IME. A lingering
    // closing target from the previous editor must not dismiss a fresh request.
    LaunchedEffect(view, density, showComposer, reading) {
        if (!showComposer || reading) return@LaunchedEffect
        var opened = false
        snapshotFlow { Triple(imeTarget.getBottom(density), liveIme.getBottom(density), imeVisible) }
            .collect { (target, current, visible) ->
                if (target > 0 && current > 0 && visible) opened = true
                if (opened && target == 0 && (current > 0 || !visible)) {
                    opened = false
                    closeComposer(showKeyboard = false, requestKeyboardHide = false)
                }
            }
    }
    DisposableEffect(lifecycleOwner, ts.id) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    ts.session.setOutputFramePacing(false)
                    showComposer = false
                    panelOpen = false
                    keyboard?.hide()
                    focusManager.clearFocus(force = true)
                    view.clearFocus()
                }
                Lifecycle.Event.ON_RESUME -> {
                    ts.session.setOutputFramePacing(!reading)
                    if (!showComposer && !reading) view.requestFocus()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    fun handleBack() {
        mods = Modifiers().also { syncMods(controller, it) }
        when {
            reading -> reading = false
            panelOpen -> panelOpen = false
            view.isSelectingText -> view.stopTextSelectionMode(true)
            showComposer -> closeComposer(showKeyboard = false)
            else -> { keyboard?.hide(); onBack() }
        }
    }
    BackHandler(enabled = reading || panelOpen || selectingText || showComposer) { handleBack() }

    fun prepareCommand(command: String) {
        val current = composerText.text
        if (current.isNotEmpty() && current !in listOf("/model", "/resume")) {
            if (savedCommandDraft.text.isNotEmpty()) {
                Toast.makeText(context, R.string.command_draft_busy, Toast.LENGTH_SHORT).show()
                return
            }
            savedCommandDraft = composerText
        }
        composerText = TextFieldValue(command, selection = androidx.compose.ui.text.TextRange(command.length))
        panelOpen = false
        showComposer = true
        mods = Modifiers().also { syncMods(controller, it) }
    }

    // Serialize text + key pairs so rapid Tab/Enter taps cannot overtake an earlier draft.
    val inputQueue = remember(ts.id) { Channel<ComposerInput.Dispatch>(Channel.UNLIMITED) }
    LaunchedEffect(ts.id) {
        for (input in inputQueue) {
            if (input.text.isNotEmpty() || input.key.isNotEmpty()) controller.scrollToBottom()
            if (input.text.isNotEmpty()) {
                // Honor bracketed paste for Codex prompts and multiline shell input.
                val emulator = ts.session.emulator
                if (emulator != null) emulator.paste(input.text) else ts.session.write(input.text)
            }
            if (input.key.isNotEmpty()) {
                if (input.text.isNotEmpty()) delay(40)
                ts.session.write(input.key)
            }
        }
    }
    fun pasteClipboard() {
        mods = Modifiers().also { syncMods(controller, it) }
        val raw = controller.clipboardText()
        val text = raw?.let { com.termux.terminal.TerminalEmulator.sanitizePasteText(it) }
            ?.replace("\r\n", "\n")?.replace('\r', '\n')
        if (text.isNullOrEmpty()) {
            Toast.makeText(context, R.string.clipboard_empty, Toast.LENGTH_SHORT).show()
            return
        }
        view.stopTextSelectionMode(true)
        // A multiline clipboard opens a draft for review even when bracketed paste is unavailable.
        if (showComposer || '\n' in text) {
            val selection = composerText.selection
            val start = selection.min
            val end = selection.max
            val next = composerText.text.replaceRange(start, end, text)
            composerText = TextFieldValue(next, selection = androidx.compose.ui.text.TextRange(start + text.length))
            panelOpen = false
            showComposer = true
        } else {
            inputQueue.trySend(ComposerInput.send(text))
        }
    }
    fun copySelection() {
        if (view.isSelectingText) view.copySelectedTextToClipboard()
        else if (showComposer && !composerText.selection.collapsed) {
            val selection = composerText.selection
            copyText(context, composerText.text.substring(selection.min, selection.max))
        }
        mods = Modifiers().also { syncMods(controller, it) }
    }
    // Read current draft state for hardware shortcuts and the floating selection toolbar.
    SideEffect { controller.onPasteRequested = { pasteClipboard() } }
    fun dispatchKey(key: KeyId, ctrl: Boolean = false, alt: Boolean = false, shift: Boolean = false) {
        val bytes = KeySeq.encode(key, ctrl || mods.ctrlOn, alt || mods.altOn, shift || mods.shiftOn)
        if (bytes == "\u0016") {
            pasteClipboard()
            return
        }
        if (bytes == "\u0003" && (view.isSelectingText ||
            (showComposer && !composerText.selection.collapsed) || shift || mods.shiftOn)) {
            copySelection()
            return
        }
        if (!ts.alive.value || !ts.connected.value) return
        val input = ComposerInput.shortcut(if (showComposer) composerText.text else "", bytes)
        if (showComposer && input.remainingDraft != composerText.text) composerText = TextFieldValue(input.remainingDraft)
        inputQueue.trySend(input)
        mods = mods.consumeOnce().also { syncMods(controller, it) }
    }


    DisposableEffect(ts.id) {
        val savedTopRow = workspace.topRow
        val savedHistoryRows = workspace.historyRows
        controller.view = view
        view.setTerminalViewClient(controller)
        // 必须可在触摸模式获焦，否则按键/IME 输入会落到其它可聚焦控件。
        view.isFocusable = !showComposer
        view.isFocusableInTouchMode = !showComposer
        view.keepScreenOn = keepScreenOn
        controller.cursorStyle = cursorStyle
        controller.cursorBlink = cursorBlink
        controller.keyboardMode = keyboardMode
        view.mokeScrollMode = scrollMode.ordinal
        // mosh 会话里的备用屏是 mosh-client 自己的，不能当作「远端在跑全屏程序」的判据。
        view.mokeMoshSession = ts.host.useMosh
        // Only crossing the bottom changes the overlay. Individual history rows
        // belong to TerminalView and must not recompose the whole screen.
        view.mokeOnTopRowChanged = java.util.function.IntConsumer { row ->
            workspace.topRow = row
            scrolledBack = row < 0
        }
        view.mokeOnScrollUnavailable = Runnable {
            val now = android.os.SystemClock.elapsedRealtime()
            // 静默窗口期：提示消失后 SCROLL_HINT_COOLDOWN_MS 内不再打扰；之后再滑仍会提示。
            if (!scrollHint && now - scrollHintHiddenAt < SCROLL_HINT_COOLDOWN_MS) return@Runnable
            scrollHint = true
            scrollHintAt = now
        }
        controller.fontSizeSp = fontSizeSp
        controller.onFontSizeSp = { sp -> onFontSize(sp); zoomHintSp = sp }
        // one-shot 粘滞修饰被输入法按键消费后，熄灭高亮（用一次即取消）；锁定态不受影响。
        controller.onModifiersConsumed = { mods = mods.consumeOnce() }
        controller.onLinkTapped = { url -> tappedLink = url }
        controller.onCopyModeChanged = { active ->
            selectingText = active
            // Entering/leaving selection must not leave a sticky Ctrl armed for the next letter.
            mods = Modifiers().also { syncMods(controller, it) }
        }
        // 终端底色必须由 View 自己铺：vendored TerminalRenderer 只在"单元格背景 ≠ 调色板默认背景"时
        // 才画矩形，默认背景那片区域完全不画 → 露出的是 View/窗口背景。此前应用恒深色才碰巧看着对，
        // 一旦浅色主题（或选了 Nord 这类非纯黑方案）就会串色。
        view.setBackgroundColor(schemeBgColor(schemeId))
        // 注意顺序：先 setTextSize 创建 renderer，再 setTypeface（其读取 mRenderer 不判空）。
        val px = Math.round(fontSizeSp * context.resources.displayMetrics.density)
        view.setTextSize(px)
        view.setTypeface(resolveTypeface(primaryFontId, fallbackFontId))
        view.setFontSpacing(lineSpacing, letterSpacingEm(letterSpacing))
        view.attachSession(ts.session)
        view.doOnLayout {
            val historyRows = view.mEmulator?.screen?.activeTranscriptRows ?: 0
            view.topRow = if (savedTopRow == 0) 0
                else (savedTopRow + savedHistoryRows - historyRows).coerceIn(-historyRows, 0)
            scrolledBack = view.topRow < 0
            view.invalidate()
        }
        onDispose {
            workspace.composerOpen.value = false
            workspace.topRow = view.topRow
            workspace.historyRows = view.mEmulator?.screen?.activeTranscriptRows ?: 0
            workspace.persist()
            // 仅解绑 View——会话保持存活以支持多会话跨页；真正结束由会话列表关闭或传输结束触发。
            if (controller.view === view) {
                controller.view = null
                controller.onFontSizeSp = null
                controller.onModifiersConsumed = null
                controller.onLinkTapped = null
                controller.onKeyboardRequested = null
                controller.onPasteRequested = null
                controller.onCopyModeChanged = null
            }
            view.mokeOnScrollUnavailable = null
            view.mokeOnTopRowChanged = null
        }
    }

    // 进终端页就把键盘焦点交给终端本身（不弹软键盘——那是点击/键盘键的事）。
    // 少了这一步，焦点会停在顶栏返回键上：外接键盘打字全落空，第一次回车激活的是返回键
    // ——用户以为自己在敲命令，实际是退出了会话。isFocusable 只是"能被聚焦"，不等于"已聚焦"。
    LaunchedEffect(ts.id) {
        view.requestFocus()
    }

    // 热切换：设置变更时对当前活动终端即时生效（含空闲会话——强制重绘，不必等新输出）。
    LaunchedEffect(ts.id, primaryFontId, fallbackFontId) {
        view.setTypeface(resolveTypeface(primaryFontId, fallbackFontId))
        view.onScreenUpdated()
    }
    LaunchedEffect(ts.id, fontSizeSp) {
        val px = Math.round(fontSizeSp * context.resources.displayMetrics.density)
        view.setTextSize(px)
        controller.fontSizeSp = fontSizeSp
        view.onScreenUpdated()
    }
    LaunchedEffect(ts.id, lineSpacing, letterSpacing) {
        view.setFontSpacing(lineSpacing, letterSpacingEm(letterSpacing))
        view.onScreenUpdated()
    }
    LaunchedEffect(ts.id, cursorStyle) {
        controller.cursorStyle = cursorStyle
        ts.session.emulator?.setCursorStyle()
        view.onScreenUpdated()
    }
    LaunchedEffect(ts.id, cursorBlink) {
        controller.cursorBlink = cursorBlink
        view.setTerminalCursorBlinkerState(cursorBlink, true)
    }
    // 常亮开关热生效（不必退出会话重进）。
    LaunchedEffect(ts.id, keepScreenOn) { view.keepScreenOn = keepScreenOn }
    // 键盘模式热切换：restartInput 让输入法立刻按新 EditorInfo 重建（否则要退出会话再进才生效）。
    LaunchedEffect(ts.id, scrollMode) { view.mokeScrollMode = scrollMode.ordinal }

    LaunchedEffect(ts.id) {
        ts.latency.collect { view.mokeRemoteLatencyMillis = it ?: -1 }
    }

    LaunchedEffect(ts.id, keyboardMode) {
        controller.keyboardMode = keyboardMode
        controller.restartInput()
    }
    // 配色热切换：全局调色板已由 VM 应用，这里刷新本会话 emulator 的调色板并重绘（不清屏）。
    LaunchedEffect(ts.id, schemeId) {
        ts.session.emulator?.mColors?.reset()
        view.setBackgroundColor(schemeBgColor(schemeId))
        view.onScreenUpdated()
    }
    // 缩放提示 2 秒后消失（每次新的缩放会重置计时）。
    LaunchedEffect(zoomHintSp) {
        if (zoomHintSp != null) {
            delay(2000)
            zoomHintSp = null
        }
    }
    // 「无处可滚」提示比缩放提示信息量大，留久一点；key 含时间戳，滑动期间每次触发都会续期。
    LaunchedEffect(scrollHint, scrollHintAt) {
        if (scrollHint) {
            delay(SCROLL_HINT_VISIBLE_MS)
            scrollHint = false
            scrollHintHiddenAt = android.os.SystemClock.elapsedRealtime()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(setupSnackbar) },
        topBar = {
            // 双行顶栏：主标题（会话名）+ 细小副标题（user@host · 协议 · 延迟）。
            // 连接信息收进顶栏，不再单独占用终端区域。
            TerminalTopBar(
                titleState = ts.displayTitle,
                // 副标题第 2 行的身份：连接名（设备名），未命名则回落 user@host。
                deviceName = ts.host.displayName.ifBlank { stringResource(R.string.unnamed) },
                useMosh = ts.host.useMosh,
                alive = alive,
                exit = sessionExit(alive, remoteZmxName, zmxRunning, remoteTmuxName),
                persistentDetached = remoteTmuxName != null && tmuxAttached == true,
                latency = ts.latency,
                connected = ts.connected,
                showLatency = !ts.host.useMosh,
                fontSizeSp = fontSizeSp,
                extraKeysVisible = extraKeysVisible,
                keyboardMode = keyboardMode,
                sessionAvailable = if (ts.host.persistence == SessionPersistence.ZMX) true
                    else ts.host.persistence == SessionPersistence.TMUX &&
                        tmuxState.phase != TmuxPhase.IDLE && tmuxState.phase != TmuxPhase.NOT_INSTALLED,
                sessionCount = if (ts.host.persistence == SessionPersistence.ZMX)
                    zmxState.sessions.size else tmuxState.sessions.size,
                sessionTitle = if (ts.host.persistence == SessionPersistence.ZMX)
                    stringResource(R.string.zmx_open) else stringResource(R.string.tmux_open),
                onOpenSessions = {
                    keyboard?.hide()
                    if (ts.host.persistence == SessionPersistence.ZMX) {
                        setupHintShown = true
                        if (!zmxState.busy) onZmxRefresh()
                        showZmx = true
                    } else {
                        if (!tmuxState.busy) onTmuxRefresh()
                        showTmux = true
                    }
                },
                forwardCount = forwardEntries.count { it.state == PortForwards.State.ACTIVE },
                forwardAvailable = ts.forwards != null && alive,
                onOpenForwards = { keyboard?.hide(); showForwards = true },
                onFontSize = onFontSize,
                onPickKeyboardMode = { showKeyboardModeDialog = true },
                onToggleExtraKeys = onToggleExtraKeys,
                onSetTitle = { showTitleDialog = true },
                onOpenFiles = { keyboard?.hide(); onOpenFiles() },
                onShowKeyboard = { controller.showKeyboard() },
                reading = reading,
                onRead = { if (reading) reading = false else openReader() },
                compactKeys = workspace.compactKeys.value,
                onToggleCompactKeys = { workspace.compactKeys.value = !workspace.compactKeys.value },
                // 离开终端页前先收起软键盘（否则返回列表页键盘残留）。
                onClose = { keyboard?.hide(); if (confirmClose) showCloseConfirm = true else onClose() },
                onBack = { handleBack() },
            )
        },
    ) { padding ->
        // A sheet owns its own keyboard. Resizing the PTY underneath a port
        // edit or a search would pull unrelated scrollback into the live grid.
        val sheetVisible = showForwards || showZmx || showTmux || pickerVisible
        val terminalIme = if (sheetVisible) WindowInsets(0, 0, 0, 0) else liveIme
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                // Follow the system animation without reflowing the remote grid each frame.
                .consumeWindowInsets(padding)
                .windowInsetsPadding(terminalIme),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth().clipToBounds(),
            ) {
                AndroidView(
                    factory = { view },
                    update = { it.visibility = if (reading) android.view.View.INVISIBLE else android.view.View.VISIBLE },
                    modifier = Modifier.fillMaxSize().layout { measurable, constraints ->
                        val currentIme = terminalIme.getBottom(density)
                        val targetIme = if (sheetVisible) 0 else imeTarget.getBottom(density)
                        val consumedBottom = padding.calculateBottomPadding().roundToPx()
                        val keyboardDelta = (currentIme - consumedBottom).coerceAtLeast(0) -
                            (targetIme - consumedBottom).coerceAtLeast(0)
                        val awaitingEditorIme = !sheetVisible && showComposer && !reading &&
                            !imeVisible && targetIme == 0 && softwareKeyboardExpected
                        // Insets can announce the closing target one frame before
                        // the composer folds. Wait for that layout before sending
                        // the remote endpoint, which also excludes the composer.
                        val awaitingEditorFold = showComposer && !reading && targetIme == 0 &&
                            currentIme > 0
                        val awaitingInputTarget = viewportMotion.awaitingInputTarget(showComposer, inputAreaTargetHeight)
                        val targetDelta = keyboardDelta + inputAreaHeight - inputAreaTargetHeight
                        val moving = currentIme != targetIme || inputAreaHeight != inputAreaTargetHeight
                        // An alternate screen has no scrollback to fill a viewport
                        // taller than its target grid. Keep its old rows until a
                        // shrinking viewport reaches the endpoint; expansion is immediate.
                        val awaitingAlternateShrink = view.mEmulator?.isAlternateBufferActive == true && moving &&
                            viewportMotion.isShrinking(constraints.maxHeight + targetDelta)
                        val waitingForTarget = awaitingEditorIme || awaitingEditorFold || awaitingInputTarget || awaitingAlternateShrink
                        val terminalHeight = viewportMotion.measure(constraints.maxWidth, constraints.maxHeight,
                            targetDelta, waitingForTarget)
                        view.setMokeViewportHeight(terminalHeight)
                        view.setMokeImeAnimationRunning(waitingForTarget)
                        // The visible Android View follows the system animation. The
                        // terminal grid uses one endpoint; TerminalView fills the extra
                        // visible space from received history without moving the View.
                        val placeable = measurable.measure(constraints)
                        layout(constraints.maxWidth, constraints.maxHeight) {
                            placeable.place(0, 0)
                        }
                    },
                )
                if (reading) {
                    TerminalReader(workspace, onClose = { reading = false },
                        onRefresh = { workspace.readerText.value = terminalHistoryText(view) })
                }
                // 缩放提示浮层：字号 + 百分比，非默认给「恢复默认」。
                zoomHintSp?.takeIf { !reading }?.let { sp ->
                    ZoomHint(
                        sp = sp,
                        onResetDefault = { onFontSize(TerminalController.DEFAULT_FONT_SIZE_SP) },
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp),
                    )
                }
                // 「无处可滚」提示：说明原因（mosh 不传滚动历史 / 全屏程序自己占着屏幕），
                // 而不是让滑动看起来像坏了。
                if (scrollHint && !reading) {
                    ScrollUnavailableHint(
                        text = stringResource(
                            if (ts.host.useMosh) R.string.scroll_none_mosh else R.string.scroll_none_alt
                        ),
                        // 直接给出可执行的出路：翻页器（less/vim）用方向键就能滚。已经是方向键模式
                        // 却还走到这里是不可能的（那条分支不经过提示），故仅在非方向键模式下提供。
                        onUseArrows = if (scrollMode != ScrollMode.ARROWS) {
                            { onScrollMode(ScrollMode.ARROWS); scrollHint = false }
                        } else {
                            null
                        },
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 10.dp, start = 12.dp, end = 12.dp),
                    )
                }
                // 「跳到底部」：只在真的翻进历史时出现。翻到几百行深处后，回底部原本只能反复滑动，
                // 或者随便敲个键——但敲键会把字节真发给远端，在别人的 shell 里不是无害动作。
                JumpToBottomButton(
                    visible = scrolledBack && !reading && !panelOpen && !showComposer && tappedLink == null,
                    onClick = { controller.scrollToBottom() },
                    modifier = Modifier.align(Alignment.BottomEnd).padding(end = 12.dp, bottom = 12.dp),
                )
                // 单击命中链接后的操作条：一步可达，但不直接跳走（误触一下就离开终端太粗暴）。
                tappedLink?.takeIf { !reading }?.let { url ->
                    LinkActionBar(
                        url = url,
                        onOpen = if (TerminalLinks.isLocal(url)) null else {
                            { tappedLink = null; openUrl(context, url) }
                        },
                        // 本机链接：先把远端端口转到手机，再打开改写后的地址（一步完成，转发会留在面板里）。
                        onForwardOpen = run {
                            val forwards = ts.forwards
                            val remotePort = PortForwards.remotePortOf(url)
                            if (forwards == null || remotePort == null || !alive) null else {
                                {
                                    tappedLink = null
                                    scope.launch {
                                        val local = withContext(Dispatchers.IO) { forwards.start(remotePort) }
                                        if (local != null) {
                                            openUrl(context, PortForwards.rewriteToLocal(url, local))
                                        } else {
                                            Toast.makeText(context, context.getString(R.string.fwd_open_failed, remotePort), Toast.LENGTH_LONG).show()
                                        }
                                    }
                                }
                            }
                        },
                        onCopy = { tappedLink = null; copyText(context, url) },
                        onDismiss = { tappedLink = null },
                        modifier = Modifier.align(Alignment.BottomCenter).padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
                    )
                }
                // 全键盘面板：**浮在终端上**而不是插进 Column——插进去会改变终端行数，
                // 每次展开/收起都触发远端 SIGWINCH，全屏 TUI 会整屏重绘。
                // 只对"整块从下方滑入/滑出"做动画：面板自身高度恒定，动画期间没有内容重排，
                // 因此不会出现 rc.2 那种边框与内容各走各的。
                KeyboardPanelOverlay(
                    visible = !reading && panelOpen && (extraKeysVisible || showComposer),
                    quickShortcut = quickShortcut,
                    onConfigureShortcut = { showQuickShortcut = true },
                    onCommand = { prepareCommand(it) },
                    mods = mods,
                    onKey = { key -> dispatchKey(key) },
                    onToggleMod = { kind -> mods = toggleMod(controller, mods, kind) },
                    onDismiss = { panelOpen = false },
                    modifier = Modifier.align(Alignment.BottomCenter),
                )
            }

            if (!alive) {
                Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            stringResource(
                                when {
                                    connectFailed -> R.string.session_connect_failed
                                    remoteZmxName != null && zmxRunning == false -> R.string.zmx_remote_ended
                                    remoteZmxName != null -> R.string.zmx_disconnected
                                    remoteTmuxName != null && tmuxAttached == true -> R.string.tmux_left
                                    remoteTmuxName == null && tmuxAttached == false ->
                                        R.string.tmux_attach_unconfirmed
                                    else -> R.string.session_ended
                                },
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            // 连不上多半是地址 / 凭据填错：直接给出改配置的入口。
                            if (connectFailed) {
                                TextButton(onClick = onEditHost) {
                                    Icon(Icons.Filled.Edit, contentDescription = null)
                                    Text("  " + stringResource(R.string.host_edit))
                                }
                            }
                            TextButton(onClick = {
                                if (view.topRow < 0 && !reading) openReader()
                                workspace.persist()
                                onReconnect()
                            }) {
                                Icon(Icons.Filled.Refresh, contentDescription = null)
                                Text("  " + stringResource(R.string.reconnect))
                            }
                            TextButton(onClick = onClose) {
                                Icon(Icons.Filled.Close, contentDescription = null)
                                Text("  " + stringResource(R.string.action_close))
                            }
                        }
                    }
                }
            }

            if (!reading) TerminalInputArea(
                workspace = workspace, extraKeysVisible = extraKeysVisible, quickShortcut = quickShortcut,
                composerVisible = showComposer,
                // Column measures the fixed input area before the weighted terminal.
                // Publish both sizes during measurement so the terminal never sees
                // a one-frame stale endpoint at the start of an animation.
                modifier = Modifier.layout { measurable, constraints ->
                    val child = measurable.measure(constraints)
                    inputAreaHeight = child.height
                    layout(child.width, child.height) { child.place(0, 0) }
                }
                    .animateContentSize(tween(180, easing = FastOutSlowInEasing))
                    .layout { measurable, constraints ->
                        val child = measurable.measure(constraints)
                        inputAreaTargetHeight = child.height
                        layout(child.width, child.height) { child.place(0, 0) }
                    },
                alive = ts.alive, connected = ts.connected,
                selectingText = selectingText, mods = mods, panelOpen = panelOpen,
                composerFocusRequester = composerFocusRequester,
                onDismissComposer = { closeComposer() }, onSend = { inputQueue.trySend(ComposerInput.send(it)) },
                onKey = { key, ctrl, alt, shift -> dispatchKey(key, ctrl, alt, shift) },
                onPaste = { pasteClipboard() }, onCopy = { copySelection() },
                onToggleMod = { kind -> mods = toggleMod(controller, mods, kind) },
                onLockMod = { kind ->
                    mods = mods.lock(kind).also { syncMods(controller, it) }
                    Toast.makeText(context, context.getString(R.string.modifier_lock_feedback, kind.name), Toast.LENGTH_SHORT).show()
                },
                onAction = { id -> when (id) {
                    ACTION_COMPOSER -> { if (showComposer) closeComposer() else showComposer = true }
                    ACTION_MODEL -> prepareCommand("/model")
                    ACTION_RESUME -> prepareCommand("/resume")
                    ACTION_PASTE -> pasteClipboard()
                    ACTION_COPY -> copySelection()
                    ACTION_PANEL -> panelOpen = !panelOpen
                } },
                onRestoreKeys = onToggleExtraKeys,
            )
        }
    }

    if (showTitleDialog) {
        SessionTitleDialog(
            dialogTitle = stringResource(R.string.session_set_title),
            hint = stringResource(R.string.session_title_hint),
            initial = ts.customTitle.value ?: "",
            onConfirm = { ts.setCustomTitle(it); showTitleDialog = false },
            onDismiss = { showTitleDialog = false },
        )
    }

    if (showKeyboardModeDialog) {
        KeyboardModeDialog(
            current = keyboardMode,
            onPick = { onKeyboardMode(it); showKeyboardModeDialog = false },
            onDismiss = { showKeyboardModeDialog = false },
        )
    }

    if (showCloseConfirm) {
        SessionExitDialog(
            ts,
            onConfirm = { showCloseConfirm = false; onClose() },
            onDismiss = { showCloseConfirm = false },
        )
    }

    if (showForwards) {
        ts.forwards?.let { forwards ->
            ForwardPanel(
                forwards = forwards,
                onSave = onSaveForwards,
                onOpen = { openUrl(context, it) },
                onCopy = { copyText(context, it) },
                onDismiss = { showForwards = false },
            )
        }
    }

    if (showTmux) {
        TmuxPanel(
            state = tmuxState,
            currentTmuxName = remoteTmuxName,
            targetLabel = tmuxTargetLabel,
            onDismiss = { showTmux = false },
            onRefresh = onTmuxRefresh,
            onAttach = onTmuxAttach,
            onTakeOver = onTmuxTakeOver,
            onRename = { s, name -> onTmuxRename(s.id, name) },
            onDetach = { onTmuxDetach(it.id) },
            onKill = { onTmuxKill(it.id) },
            onNew = { onTmuxNew(it) },
        )
    }
    if (showQuickShortcut) {
        QuickShortcutDialog(quickShortcut, onDismiss = { showQuickShortcut = false }, onSelect = {
            onQuickShortcut(it)
            showQuickShortcut = false
        })
    }
    if (showZmx) {
        val currentTitle by ts.displayTitle.collectAsState()
        ZmxPanel(
            state = zmxState,
            currentName = remoteZmxName,
            onDismiss = { showZmx = false },
            onRefresh = onZmxRefresh,
            onOpen = onZmxOpen,
            onKill = onZmxKill,
            onInstall = onZmxInstall,
            canInstall = alive,
            currentTitle = currentTitle,
        )
    }
}

/** Draft edits invalidate this area, without rebuilding the terminal viewport or top bar. */
@Composable
private fun TerminalInputArea(
    workspace: TerminalWorkspace, extraKeysVisible: Boolean, quickShortcut: QuickShortcut,
    composerVisible: Boolean,
    modifier: Modifier = Modifier,
    alive: kotlinx.coroutines.flow.StateFlow<Boolean>, connected: kotlinx.coroutines.flow.StateFlow<Boolean>,
    selectingText: Boolean, mods: Modifiers, panelOpen: Boolean, composerFocusRequester: FocusRequester,
    onDismissComposer: () -> Unit, onSend: (String) -> Unit,
    onKey: (KeyId, Boolean, Boolean, Boolean) -> Unit, onPaste: () -> Unit, onCopy: () -> Unit,
    onToggleMod: (ModKind) -> Unit, onLockMod: (ModKind) -> Unit, onAction: (String) -> Unit,
    onRestoreKeys: () -> Unit,
) {
    val running by alive.collectAsState()
    val ready by connected.collectAsState()
    var composerText by workspace.draft
    var savedCommandDraft by workspace.savedDraft
    Column(modifier) {
    if (composerVisible) {
        if (savedCommandDraft.text.isNotEmpty()) {
            TextButton(enabled = composerText.text.isEmpty() || composerText.text in listOf("/model", "/resume"),
                onClick = { composerText = savedCommandDraft; savedCommandDraft = TextFieldValue() },
                modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.command_restore_draft)) }
        }
        TextBlockComposer(
            value = composerText,
            onValueChange = { next ->
                val character = if (mods.ctrlOn || mods.altOn) ComposerInput.modifiedInsertion(composerText.text, next.text) else null
                if (character != null) onKey(KeyId.Chars(character), false, false, false) else composerText = next
            },
            onDismiss = onDismissComposer,
            onSend = { val text = composerText.text; composerText = TextFieldValue(); onSend(text) },
            onKey = onKey, focusRequester = composerFocusRequester, isDraftEmpty = { composerText.text.isEmpty() },
            onPaste = onPaste, onCopy = onCopy, outputSelected = selectingText,
            canSend = running && ready,
        )
    }
    if (extraKeysVisible || composerVisible) {
        ExtraKeys(
            rows = if (workspace.compactKeys.value) compactExtraKeyRows(selectingText || (composerVisible && !composerText.selection.collapsed))
                else extraKeyRows(quickShortcut, selectingText || (composerVisible && !composerText.selection.collapsed)),
            mods = mods, panelOpen = panelOpen, composerOpen = composerVisible,
            hasDraft = composerText.text.isNotEmpty() || savedCommandDraft.text.isNotEmpty(),
            onKey = { onKey(it, false, false, false) }, onToggleMod = onToggleMod,
            onLockMod = onLockMod, onAction = onAction,
        )
    } else ExtraKeysRestoreHandle(onRestore = onRestoreKeys)
    }
}

/** Resolve one grid endpoint while the visible View follows IME/editor animation. */
private class TerminalViewportMotion {
    private var width = 0
    private var targetHeight = 0
    private var composer = false
    private var committedComposer = false
    private var inputTarget = 0
    private var previousInputTarget = 0
    private var awaitingInput = false

    fun awaitingInputTarget(newComposer: Boolean, targetHeight: Int): Boolean {
        if (composer != newComposer) {
            composer = newComposer
            previousInputTarget = inputTarget
            awaitingInput = newComposer != committedComposer
        }
        if (awaitingInput && targetHeight != previousInputTarget) {
            awaitingInput = false
            committedComposer = newComposer
        }
        if (!awaitingInput) inputTarget = targetHeight
        return awaitingInput
    }

    fun isShrinking(height: Int) = height < targetHeight

    fun measure(newWidth: Int, visibleHeight: Int, targetDelta: Int, awaitingTarget: Boolean): Int {
        if (width != newWidth) {
            width = newWidth
            targetHeight = visibleHeight
        }
        // The state flag can change before the child reports its new height.
        // Wait for IME/editor measurement, then apply the final grid exactly once.
        if (!awaitingTarget || targetHeight <= 0)
            targetHeight = (visibleHeight + targetDelta).coerceAtLeast(1)
        return targetHeight
    }
}

private fun terminalHistoryText(view: TerminalView): String {
    val emulator = view.mEmulator ?: return ""
    return emulator.screen.getSelectedText(0, -emulator.screen.activeTranscriptRows,
        emulator.mColumns, emulator.mRows - 1).trimEnd('\n')
}

/**
 * 全键盘面板的进出场：整块从下方滑入/滑出。面板自身高度恒定，动画期间没有内容重排，
 * 不会出现边框与内容各走各的。
 *
 * 单独拆一个 composable 而不是就地写 `AnimatedVisibility`：终端页外层是 Column、内层是 Box，
 * `ColumnScope.AnimatedVisibility` 这个重载会被优先选中，而 DslMarker 又不允许隐式用外层
 * 的 ColumnScope——在这里没有作用域接收者，直接落到顶层重载。
 */
@Composable
private fun KeyboardPanelOverlay(
    visible: Boolean,
    quickShortcut: QuickShortcut,
    onConfigureShortcut: () -> Unit,
    onCommand: (String) -> Unit,
    mods: Modifiers,
    onKey: (KeyId) -> Unit,
    onToggleMod: (ModKind) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(animationSpec = tween(160)) { it } + fadeIn(tween(120)),
        exit = slideOutVertically(animationSpec = tween(140)) { it } + fadeOut(tween(100)),
        modifier = modifier,
    ) {
        KeyboardPanel(
            sections = KEY_SECTIONS,
            quickShortcut = quickShortcut,
            onConfigureShortcut = onConfigureShortcut,
            onCommand = onCommand,
            mods = mods,
            onKey = onKey,
            onToggleMod = onToggleMod,
            onDismiss = onDismiss,
        )
    }
}

/** 点按启用/取消，并把 Ctrl/Alt 同步给 controller（输入法打字那条路要用）。 */
private fun toggleMod(controller: TerminalController, mods: Modifiers, kind: ModKind): Modifiers =
    mods.toggle(kind).also { syncMods(controller, it) }

/**
 * 把修饰状态下发给 [TerminalController]（TerminalView 在处理输入法/硬件按键时读它）。
 * Shift 不下发：那条路只影响硬件键盘按 kcm 取字，软键盘的大小写归输入法自己管，
 * moke 的 Shift 只作用于附加键与宏（Shift+Tab、Shift+方向）。
 */
private fun syncMods(controller: TerminalController, mods: Modifiers) {
    controller.ctrlActive = mods.ctrlOn
    controller.altActive = mods.altOn
    controller.ctrlLocked = mods.ctrl == ModState.Locked
    controller.altLocked = mods.alt == ModState.Locked
}

/** 配色方案 id → 终端底色（ARGB int）。方案里存的是 #rrggbb 字符串，解析失败兜底纯黑。 */
private fun schemeBgColor(schemeId: String): Int =
    runCatching { android.graphics.Color.parseColor(TerminalThemes.byId(schemeId).bg) }
        .getOrDefault(android.graphics.Color.BLACK)

/** 字间距倍数（1.0=正常）→ Android Paint 的 letterSpacing（em）。±0.1 倍 ≈ ±0.05em，微调而不过火。 */
fun letterSpacingEm(mul: Float): Float = (mul - 1f) * 0.5f

/** 字号显示：整数省略小数（11），半档保留一位（11.5）。 */
fun fmtFontSize(sp: Float): String =
    if (sp % 1f == 0f) sp.toInt().toString() else String.format("%.1f", sp)

/**
 * 终端双行顶栏：返回 · 第1行动态标题 + 第2行（设备名 · 协议 · 延迟/状态）· ⋮ 菜单。
 * 设备名即连接名（未命名回落 user@host）；不再单列 user@host。延迟仅 SSH 实时探测。
 */
@Composable
private fun TerminalTopBar(
    titleState: kotlinx.coroutines.flow.StateFlow<String>,
    deviceName: String,
    useMosh: Boolean,
    alive: Boolean,
    exit: SessionExit,
    persistentDetached: Boolean = false,
    latency: kotlinx.coroutines.flow.StateFlow<Int?>,
    connected: kotlinx.coroutines.flow.StateFlow<Boolean>,
    showLatency: Boolean,
    fontSizeSp: Float,
    extraKeysVisible: Boolean,
    keyboardMode: KeyboardMode,
    sessionAvailable: Boolean,
    sessionCount: Int,
    sessionTitle: String,
    onOpenSessions: () -> Unit,
    forwardCount: Int,
    forwardAvailable: Boolean,
    onOpenForwards: () -> Unit,
    onFontSize: (Float) -> Unit,
    onPickKeyboardMode: () -> Unit,
    onToggleExtraKeys: () -> Unit,
    onSetTitle: () -> Unit,
    onOpenFiles: () -> Unit,
    onShowKeyboard: () -> Unit,
    onClose: () -> Unit,
    onBack: () -> Unit,
    reading: Boolean,
    onRead: () -> Unit,
    compactKeys: Boolean,
    onToggleCompactKeys: () -> Unit,
) {
    val title by titleState.collectAsState()
    val currentLatency by latency.collectAsState()
    val latencyMs = currentLatency
    val ready by connected.collectAsState()
    Surface(color = MaterialTheme.colorScheme.surface) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                // 与其它页顶栏（TopAppBar expandedHeight）一致，避免详情页顶栏偏高。
                .height(MokeDimens.topBarHeight)
                .padding(start = 4.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    // 第 2 行身份：设备名（连接名，未命名回落 user@host）；不再单列 user@host。
                    Text(
                        deviceName,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    // 协议徽标：与连接列表一致，mosh 用强调色高亮标识。
                    ProtocolBadge(useMosh)
                    when {
                        !alive -> Text(
                            "· " + stringResource(
                                if (persistentDetached) R.string.tmux_left_short else R.string.offline,
                            ),
                            fontFamily = MokeMono,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                        !ready -> Text("· " + stringResource(R.string.connection_connecting),
                            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        latencyMs != null -> Text(
                            "· $latencyMs ms",
                            fontFamily = MokeMono,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = latencyColor(latencyMs),
                            maxLines = 1,
                        )
                        showLatency -> Text("· " + stringResource(R.string.connection_ready), fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.primary, maxLines = 1)
                        else -> {}
                    }
                }
            }
            // Keep manual forwarding one tap away, including before the first service is discovered.
            if (forwardAvailable) {
                IconButton(onClick = onOpenForwards) {
                    BadgedBox(
                        badge = {
                            if (forwardCount > 0) Badge(
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            ) { Text(forwardCount.toString()) }
                        },
                    ) {
                        Icon(Icons.Filled.SwapHoriz, contentDescription = stringResource(R.string.menu_port_forward), tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            IconButton(onClick = onRead) {
                Icon(Icons.AutoMirrored.Filled.MenuBook, contentDescription = stringResource(if (reading) R.string.reader_live else R.string.reader_open),
                    tint = if (reading) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // tmux 入口（⋮ 左侧）：远端**装了 tmux 就常驻**（零会话也能从面板新建），没装则完全不出现。
            // 角标只在有会话时显示会话数，避免挂一个「0」在那里。
            if (sessionAvailable) {
                IconButton(onClick = onOpenSessions) {
                    // 角标是"远端有几个 tmux 会话"这条信息，不是告警：Material 默认的 error 红
                    // 看着像未读消息/出错了，用次要容器色表达"可点进去看"。
                    BadgedBox(
                        badge = {
                            if (sessionCount > 0) {
                                Badge(
                                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                ) { Text(sessionCount.toString()) }
                            }
                        },
                    ) {
                        Icon(Icons.Filled.Dashboard, contentDescription = sessionTitle, tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            // 右上角折叠菜单：底部快捷键显隐 · 字号 ±0.5 · 恢复默认字号。
            var menuOpen by remember { mutableStateOf(false) }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Filled.MoreVert, contentDescription = stringResource(R.string.action_more), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // offset 把菜单右缘推到贴近屏幕右侧（抵消锚点内边距造成的缝隙）。
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    offset = androidx.compose.ui.unit.DpOffset(x = 8.dp, y = 0.dp),
                ) {
                    // 菜单文字统一 bodyMedium、图标 20dp，避免偏大。
                    // 会话标题：自定义标题（覆盖动态标题）。
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.session_set_title), style = MaterialTheme.typography.bodyMedium) },
                        leadingIcon = { Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { menuOpen = false; onSetTitle() },
                    )
                    // 文件：主入口在这里——从会话进才拿得到"终端当前目录"，也才谈得上把路径发回终端。
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.files_open), style = MaterialTheme.typography.bodyMedium) },
                        leadingIcon = { Icon(Icons.Filled.Folder, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { menuOpen = false; onOpenFiles() },
                    )
                    if (forwardAvailable) DropdownMenuItem(
                        text = { Text(stringResource(R.string.menu_port_forward), style = MaterialTheme.typography.bodyMedium) },
                        leadingIcon = { Icon(Icons.Filled.SwapHoriz, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { menuOpen = false; onOpenForwards() },
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(if (compactKeys) R.string.keys_full else R.string.keys_compact)) },
                        leadingIcon = { Icon(Icons.Filled.KeyboardAlt, contentDescription = null) },
                        onClick = { menuOpen = false; onToggleCompactKeys() },
                    )
                    // 字号步进（点 ± 不关闭菜单，便于连续调整）。
                    Row(
                        modifier = Modifier.padding(start = 16.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.font_size), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurface)
                        IconButton(onClick = { onFontSize(fontSizeSp - 0.5f) }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Filled.Remove, contentDescription = stringResource(R.string.decrease), tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                        }
                        Text(fmtFontSize(fontSizeSp), fontFamily = MokeMono, style = MaterialTheme.typography.bodyMedium, maxLines = 1, textAlign = androidx.compose.ui.text.style.TextAlign.Center, modifier = Modifier.width(44.dp))
                        IconButton(onClick = { onFontSize(fontSizeSp + 0.5f) }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Filled.Add, contentDescription = stringResource(R.string.increase), tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                        }
                        // 恢复默认并进同一行：⋮ 保持在 8 项以内（交互原则 P5），给「端口转发」腾位置。
                        IconButton(
                            onClick = { onFontSize(TerminalController.DEFAULT_FONT_SIZE_SP) },
                            enabled = fontSizeSp != TerminalController.DEFAULT_FONT_SIZE_SP,
                            modifier = Modifier.size(36.dp),
                        ) {
                            Icon(Icons.Filled.RestartAlt, contentDescription = stringResource(R.string.reset_font_size), modifier = Modifier.size(18.dp))
                        }
                    }
                    HorizontalDivider()
                    // 弹出软键盘。
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.show_keyboard), style = MaterialTheme.typography.bodyMedium) },
                        leadingIcon = { Icon(Icons.Filled.Keyboard, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        enabled = !reading,
                        onClick = { menuOpen = false; onShowKeyboard() },
                    )
                    // 键盘模式：厂商安全键盘挡住中文候选时，在这里就近换一档（副标题显示当前档）。
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(stringResource(R.string.keyboard_mode), style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    stringResource(keyboardModeLabel(keyboardMode)),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        leadingIcon = { Icon(Icons.Filled.KeyboardAlt, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { menuOpen = false; onPickKeyboardMode() },
                    )
                    // 显示 / 隐藏底部快捷键条（双箭头表意“底部工具条上/下”）。
                    DropdownMenuItem(
                        text = { Text(if (extraKeysVisible) stringResource(R.string.hide_extra_keys) else stringResource(R.string.show_extra_keys), style = MaterialTheme.typography.bodyMedium) },
                        leadingIcon = {
                            Icon(
                                if (extraKeysVisible) Icons.Filled.KeyboardDoubleArrowDown else Icons.Filled.KeyboardDoubleArrowUp,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                        },
                        onClick = { menuOpen = false; onToggleExtraKeys() },
                    )
                    HorizontalDivider()
                    val exitColor = if (exit.destructive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface
                    DropdownMenuItem(
                        text = { Text(stringResource(exit.label), style = MaterialTheme.typography.bodyMedium, color = exitColor) },
                        leadingIcon = { Icon(Icons.Filled.Close, contentDescription = null, tint = exitColor, modifier = Modifier.size(20.dp)) },
                        onClick = { menuOpen = false; onClose() },
                    )
                }
            }
        }
    }
}

private val NO_FORWARDS = kotlinx.coroutines.flow.MutableStateFlow(emptyList<PortForwards.Entry>())

/** 用系统浏览器（或用户选的应用）打开链接；没有能处理的应用时给提示而不是崩溃。 */
private fun openUrl(context: Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure {
        Toast.makeText(context, context.getString(R.string.link_open_failed), Toast.LENGTH_SHORT).show()
    }
}

private fun copyText(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText("moke", text))
    Toast.makeText(context, context.getString(R.string.link_copied), Toast.LENGTH_SHORT).show()
}

/** 链接操作条不操作时的自动收起时长。 */
private const val LINK_BAR_VISIBLE_MS = 8000L

/**
 * 链接操作条：链接（单行截断）+ 打开 + 复制 + 关闭，样式同「跳到底部」浮层。
 * [onOpen] 为 null 表示不提供打开（本机回环地址在手机上打开没有意义）；本机链接改为 [onForwardOpen]「转发并打开」。
 */
@Composable
private fun LinkActionBar(
    url: String,
    onOpen: (() -> Unit)?,
    onForwardOpen: (() -> Unit)?,
    onCopy: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.95f),
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = MokeShapes.floating,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(start = 12.dp, end = 2.dp),
        ) {
            Icon(Icons.Filled.Link, contentDescription = null, modifier = Modifier.size(18.dp))
            Text(
                url,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 8.dp),
            )
            val action = MaterialTheme.colorScheme.inversePrimary
            if (onOpen != null) {
                TextButton(onClick = onOpen) { Text(stringResource(R.string.link_open), color = action) }
            }
            if (onForwardOpen != null) {
                TextButton(onClick = onForwardOpen) { Text(stringResource(R.string.link_forward_open), color = action) }
            }
            TextButton(onClick = onCopy) { Text(stringResource(R.string.copy_text), color = action) }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Filled.Close, contentDescription = stringResource(R.string.action_close), modifier = Modifier.size(18.dp))
            }
        }
    }
}

/** 「无处可滚」提示的可见时长与静默窗口期：滑动期间续期，隐藏后一段时间内不再打扰。 */
private const val SCROLL_HINT_VISIBLE_MS = 3500L
private const val SCROLL_HINT_COOLDOWN_MS = 8000L

@Composable
fun latencyColor(ms: Int): androidx.compose.ui.graphics.Color = when {
    ms < 120 -> MaterialTheme.colorScheme.primary
    ms < 300 -> MaterialTheme.colorScheme.onSurfaceVariant
    else -> MaterialTheme.colorScheme.error
}

/** 「跳到底部」浮动按钮：仅在滚屏离开底部时淡入。 */
@Composable
private fun JumpToBottomButton(visible: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    AnimatedVisibility(visible = visible, enter = fadeIn(tween(120)), exit = fadeOut(tween(120)), modifier = modifier) {
        Surface(
            color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.92f),
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            shape = MokeShapes.floating,
            onClick = onClick,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Icon(
                    Icons.Filled.KeyboardDoubleArrowDown,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    stringResource(R.string.scroll_jump_bottom),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(start = 6.dp),
                )
            }
        }
    }
}

/**
 * 「无处可滚」提示。滑动在这些状态下什么都不发（发方向键会去翻用户的命令历史），
 * 静默会让人以为滑动坏了，所以把原因说清楚。
 */
@Composable
private fun ScrollUnavailableHint(
    text: String,
    onUseArrows: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.92f),
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = MokeShapes.floating,
        modifier = modifier,
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 4.dp)) {
            Text(text, style = MaterialTheme.typography.bodySmall)
            if (onUseArrows != null) {
                TextButton(onClick = onUseArrows, modifier = Modifier.align(Alignment.End)) {
                    Text(
                        stringResource(R.string.scroll_use_arrows),
                        color = MaterialTheme.colorScheme.inversePrimary,
                    )
                }
            }
        }
    }
}

/** 捏合缩放提示：字号 sp + 相对默认的百分比；非默认时提供「恢复默认」。 */
@Composable
private fun ZoomHint(sp: Float, onResetDefault: () -> Unit, modifier: Modifier = Modifier) {
    val pct = Math.round(sp * 100 / TerminalController.DEFAULT_FONT_SIZE_SP)
    Surface(
        color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.92f),
        contentColor = MaterialTheme.colorScheme.inverseOnSurface,
        shape = MokeShapes.floating,
        modifier = modifier,
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(stringResource(R.string.zoom_hint, fmtFontSize(sp), pct), fontFamily = MokeMono, fontWeight = FontWeight.Medium)
            if (sp != TerminalController.DEFAULT_FONT_SIZE_SP) {
                TextButton(onClick = onResetDefault) {
                    Text(stringResource(R.string.reset_default), color = MaterialTheme.colorScheme.inversePrimary)
                }
            }
        }
    }
}
