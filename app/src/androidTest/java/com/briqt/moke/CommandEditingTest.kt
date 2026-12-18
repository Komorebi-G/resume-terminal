/* Added for Resume Terminal, a personal Moke fork, 2026-09-30 to 2026-10-01.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.briqt.moke

import android.graphics.Typeface
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.data.*
import com.briqt.moke.terminal.*
import com.briqt.moke.ui.TerminalScreen
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalTransport
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Real TerminalScreen, IME editor and transport boundary, without external SSH credentials. */
@OptIn(ExperimentalComposeUiApi::class, ExperimentalTestApi::class)
class CommandEditingTest {
    @Volatile private var inputConnection: InputConnection? = null
    @get:Rule val compose = createComposeRule()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val captured = StringBuffer()
    private lateinit var terminalController: TerminalController
    private lateinit var activeSession: TermSession
    private val terminalVisible = androidx.compose.runtime.mutableStateOf(true)
    private var navigationBacks = 0
    private val resizeEvents = java.util.concurrent.CopyOnWriteArrayList<Pair<Int, Int>>()
    private var tuiFixture: FullscreenFixture? = null
    private fun output() = captured.toString()
    private fun field() = compose.onNode(hasSetTextAction())
    private fun SemanticsNodeInteraction.assertDraft(text: String) =
        assert(SemanticsMatcher("EditableText equals '$text'") {
            it.config[SemanticsProperties.EditableText].text == text
        })
    private fun key(label: String) = when (label) {
        "^V" -> compose.onNodeWithContentDescription(context.getString(R.string.key_paste)).performClick()
        "^C" -> compose.onNodeWithContentDescription(context.getString(R.string.key_interrupt)).performClick()
        context.getString(R.string.keys_show_all), context.getString(R.string.keys_show_less) ->
            compose.onNodeWithText(label).performScrollTo().performClick()
        else -> compose.onNodeWithText(label, substring = false).performClick()
    }

    private fun openTerminal(workspace: TerminalWorkspace = TerminalWorkspace(), fullscreenInline: Boolean? = null) {
        tuiFixture = fullscreenInline?.let { FullscreenFixture(it) }
        lateinit var terminal: TerminalSession
        compose.setContent {
            val quick = remember { androidx.compose.runtime.mutableStateOf(QuickShortcut.SHIFT_LEFT) }
            val controller = androidx.compose.runtime.remember { TerminalController(context).also { terminalController = it } }
            val ts = androidx.compose.runtime.remember {
                val transport = object : TerminalTransport {
                    override fun start(session: TerminalSession, columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
                        val fixture = tuiFixture
                        if (fixture != null) fixture.start(session, columns, rows) else {
                            val bytes = "\u001b[?2004h\u001b[38;2;40;180;240m┌ 中文命令 ┐\u001b[0m\r\n$ ".toByteArray()
                            session.processToEmulator(bytes, bytes.size)
                        }
                    }
                    override fun write(data: ByteArray, offset: Int, count: Int) {
                        val input = String(data, offset, count, Charsets.UTF_8)
                        captured.append(input)
                        tuiFixture?.input(input)
                    }
                    override fun updateSize(columns: Int, rows: Int, cellWidthPixels: Int, cellHeightPixels: Int) {
                        resizeEvents.add(columns to rows)
                        tuiFixture?.resize(columns, rows)
                    }
                    override fun close() { tuiFixture?.close() }
                }
                terminal = TerminalSession(transport, 2000, controller)
                TermSession("input-test", Host(label = "Editing test", host = "isolated"), controller, terminal, transport,
                    null, null, MutableStateFlow("Editing test"), "Editing test", MutableStateFlow(null),
                    MutableStateFlow("Editing test"), MutableStateFlow(true), MutableStateFlow(if (fullscreenInline == null) null else 35),
                    remoteTmuxId = MutableStateFlow(null), remoteTmuxName = MutableStateFlow(null),
                    remoteZmxName = MutableStateFlow(null), startedAt = 0, workspace = workspace).also { activeSession = it }
            }
            val recordInput = remember {
                PlatformTextInputInterceptor { request, nextHandler ->
                    nextHandler.startInputMethod(object : PlatformTextInputMethodRequest {
                        override fun createInputConnection(outAttributes: EditorInfo): InputConnection =
                            request.createInputConnection(outAttributes).also { inputConnection = it }
                    })
                }
            }
            InterceptPlatformTextInput(recordInput) {
                MaterialTheme {
                    if (terminalVisible.value) {
                    TerminalScreen(ts, "", "", 14f, 1f, 1f, 0, false, "default", true,
                        KeyboardMode.IME, ScrollMode.SMART, false, false, { _, _ -> Typeface.MONOSPACE },
                        { navigationBacks++ }, {}, {}, {}, {}, {}, {}, {}, {}, { _ -> }, { _, _ -> }, { _ -> }, { _ -> }, { _ -> }, { _ -> },
                        {}, { _ -> }, { _ -> }, {}, quickShortcut = quick.value, onQuickShortcut = { quick.value = it })
                    } else androidx.compose.material3.Text("Other page")
                }
            }
        }
        compose.waitUntil(10_000) { terminal.emulator != null && terminal.emulator.isBracketedPasteMode }
        compose.runOnIdle {
            // The fixture Activity uses the same IME policy as MainActivity's manifest.
            terminalActivity().window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
        }
    }

    private fun terminalActivity(): androidx.activity.ComponentActivity {
        var context = terminalController.view!!.context
        while (context is android.content.ContextWrapper && context !is android.app.Activity) context = context.baseContext
        return context as androidx.activity.ComponentActivity
    }

    private fun backgroundAndReturn() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = compose.runOnIdle { terminalActivity() }
        instrumentation.uiAutomation.executeShellCommand("input keyevent KEYCODE_HOME").use { descriptor ->
            java.io.FileInputStream(descriptor.fileDescriptor).use { it.readBytes() }
        }
        compose.waitUntil(5_000) { activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.CREATED }
        instrumentation.runOnMainSync {
            activity.startActivity(android.content.Intent(activity, activity.javaClass)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
        compose.waitUntil(5_000) {
            activity.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.RESUMED && activity.hasWindowFocus()
        }
        waitForKeyboard(false)
        field().assertDoesNotExist()
    }

    private fun openEditor(requireInputConnection: Boolean = true) {
        openTerminal()
        compose.onNodeWithContentDescription(context.getString(R.string.key_text)).performClick()
        field().assertIsDisplayed().assertIsFocused()
        key("TAB") // Confirm keyboard row remains usable before typing.
        compose.waitUntil(5_000) { output().endsWith("\t") }
        captured.setLength(0)
        if (requireInputConnection) compose.waitUntil(5_000) { inputConnection != null }
    }

    private fun tapTerminal() {
        val point = compose.runOnIdle {
            val view = terminalController.view!!
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            floatArrayOf(location[0] + view.width / 2f, location[1] + view.height / 2f)
        }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val now = android.os.SystemClock.uptimeMillis()
        for ((action, time) in listOf(android.view.MotionEvent.ACTION_DOWN to now, android.view.MotionEvent.ACTION_UP to now + 50)) {
            val event = android.view.MotionEvent.obtain(now, time, action, point[0], point[1], 0)
            event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            automation.injectInputEvent(event, true)
            event.recycle()
        }
        compose.waitForIdle()
    }

    private fun waitForKeyboard(visible: Boolean) {
        compose.waitUntil(5_000) {
            androidx.core.view.ViewCompat.getRootWindowInsets(terminalController.view!!)
                ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == visible
        }
        compose.waitForIdle()
    }

    private fun settleKeyboardAnimation() {
        val deadline = android.os.SystemClock.uptimeMillis() + 750
        // Keep Compose frames advancing while the system IME animates in real time.
        compose.waitUntil(2_000) { android.os.SystemClock.uptimeMillis() >= deadline }
        compose.waitForIdle()
    }

    private fun hideKeyboard() {
        val hadComposer = activeSession.workspace.composerOpen.value
        compose.runOnIdle {
            val view = terminalController.view!!
            val imm = view.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        }
        waitForKeyboard(false)
        if (hadComposer) compose.waitUntilDoesNotExist(hasSetTextAction(), 5_000)
    }

    /** ANSI fixtures for both Codex's inline history and alternate-screen mouse programs. */
    private class FullscreenFixture(val inline: Boolean) {
        private val output = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "fullscreen-fixture-output").apply { isDaemon = true }
        }
        private val handler = android.os.Handler(android.os.Looper.getMainLooper())
        @Volatile private var terminal: TerminalSession? = null
        @Volatile private var columns = 80
        @Volatile private var rows = 30
        @Volatile var holdRepaint = false
        @Volatile var position = 1980
        private var cursorRedraw = false
        private val cursorTick = object : Runnable {
            override fun run() {
                if (!cursorRedraw) return
                output.execute {
                    feed("\u001b[?25l")
                    Thread.sleep(20)
                    feed("\u001b[?25h")
                }
                handler.postDelayed(this, 65)
            }
        }
        private fun feed(text: String) {
            val bytes = text.toByteArray()
            terminal?.processToEmulator(bytes, bytes.size)
        }
        fun start(session: TerminalSession, newColumns: Int, newRows: Int) {
            terminal = session
            columns = newColumns
            rows = newRows
            output.execute {
                feed("\u001b[?2004h" + if (inline) "" else "\u001b[?1049h\u001b[?1000h\u001b[?1006h")
                if (inline) {
                    // Real scrollback, with a filled background that makes a clipped blank visible.
                    for (chunk in 0 until 19) feed(buildString {
                        append("\u001b[48;2;18;52;68m\u001b[38;2;220;230;240m")
                        repeat(100) { row ->
                            append(("INLINE_HISTORY_%04d reviewed source output ".format(chunk * 100 + row))
                                .padEnd(columns - 1, '·').take(columns - 1)).append("\r\n")
                        }
                    })
                }
                paint()
            }
        }
        fun resize(newColumns: Int, newRows: Int) {
            columns = newColumns
            rows = newRows
            if (terminal != null) repaint()
        }
        fun input(text: String) {
            Regex("\u001b\\[<(64|65);\\d+;\\d+[mM]").findAll(text).forEach {
                position += if (it.groupValues[1] == "64") -1 else 1
            }
            if (!holdRepaint && !inline) repaint()
        }
        private fun paint() {
            val width = columns.coerceAtLeast(2)
            val height = rows.coerceAtLeast(2)
            feed(buildString {
                append("\u001b[?25l\u001b[?2026h\u001b[48;2;18;52;68m\u001b[38;2;220;230;240m")
                for (row in 1..height) {
                    val label = when {
                        row == height -> "CODEX_BOTTOM position=$position rows=$height"
                        inline && row > height - 8 -> "CODEX_INLINE live composer row=$row /model /resume"
                        inline -> "INLINE_VIEW_%04d source review text".format(position + row)
                        else -> "FULLSCREEN_%04d source review text".format(position + row)
                    }
                    append("\u001b[$row;1H").append(label.padEnd(width - 1, '·').take(width - 1))
                }
                // Inline Codex temporarily hides the cursor during a redraw; this is
                // deliberately delivered separately from restoring the editing cursor.
                append("\u001b[${(height - 2).coerceAtLeast(1)};3H\u001b[?2026l")
            })
            Thread.sleep(20)
            feed("\u001b[?25h")
        }
        fun repaint() { output.execute { paint() } }
        fun startCursorRedraw() {
            cursorRedraw = true
            handler.post(cursorTick)
        }
        fun stopCursorRedraw() {
            cursorRedraw = false
            handler.removeCallbacks(cursorTick)
        }
        fun close() { stopCursorRedraw(); output.shutdown() }
    }

    @Test fun codexInlineComposerScrollAndCloseKeepViewportPaintedAndMotionStable() =
        checkFullscreenComposerMotion(inline = true)

    @Test fun alternateComposerScrollAndCloseKeepViewportPaintedAndHealthyInputResponsive() =
        checkFullscreenComposerMotion(inline = false)

    private fun checkFullscreenComposerMotion(inline: Boolean) {
        openTerminal(fullscreenInline = inline)
        val fixture = tuiFixture!!
        val view = terminalController.view!!
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val prefix = if (inline) "codex-inline" else "codex-alternate"
        compose.waitUntil(20_000) {
            view.mEmulator.screen.transcriptText.contains("CODEX_BOTTOM") &&
                (!inline || view.mEmulator.screen.activeTranscriptRows > 1800)
        }
        val initialRect = android.graphics.Rect()
        instrumentation.runOnMainSync { view.getGlobalVisibleRect(initialRect) }
        val frames = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        val gestures = java.util.concurrent.CopyOnWriteArrayList<org.json.JSONObject>()
        var stage = "ready"
        val nativePosition = IntArray(2)
        val drawListener = android.view.ViewTreeObserver.OnPreDrawListener {
            view.getLocationInWindow(nativePosition)
            frames.add(org.json.JSONObject().put("time_ms", android.os.SystemClock.uptimeMillis())
                .put("stage", stage).put("x", nativePosition[0]).put("y", nativePosition[1])
                .put("height", view.height).put("grid_rows", view.mEmulator.mRows)
                .put("top_row", view.topRow).put("render_top_row", view.renderTopRow)
                .put("cursor_visible", view.mEmulator.isCursorEnabled).put("selecting_text", view.isSelectingText))
            true
        }
        instrumentation.runOnMainSync { view.viewTreeObserver.addOnPreDrawListener(drawListener) }
        fun drag(start: Float, end: Float, duringMotion: Boolean = false) {
            val down = android.os.SystemClock.uptimeMillis()
            val gestureHeight = view.height
            val finished = java.util.concurrent.CountDownLatch(1)
            instrumentation.runOnMainSync {
                val handler = android.os.Handler(android.os.Looper.getMainLooper())
                for (step in 0..25) handler.postAtTime({
                    val action = when (step) {
                        0 -> android.view.MotionEvent.ACTION_DOWN
                        25 -> android.view.MotionEvent.ACTION_UP
                        else -> android.view.MotionEvent.ACTION_MOVE
                    }
                    val actual = android.os.SystemClock.uptimeMillis()
                    val event = android.view.MotionEvent.obtain(down, actual, action,
                        view.width / 2f, gestureHeight * (start + (end - start) * minOf(step, 24) / 24f), 0)
                    event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                    view.onTouchEvent(event)
                    gestures.add(org.json.JSONObject().put("stage", stage).put("step", step)
                        .put("planned_ms", step * 14).put("actual_ms", actual - down)
                        .put("selecting_text", view.isSelectingText))
                    event.recycle()
                    if (step == 25) finished.countDown()
                }, down + step * 14L)
            }
            if (duringMotion) {
                val deadline = android.os.SystemClock.uptimeMillis() + 5_000
                while (finished.count > 0 && android.os.SystemClock.uptimeMillis() < deadline) {
                    compose.mainClock.advanceTimeBy(14)
                    Thread.sleep(8)
                }
            } else finished.await(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("scheduled real touch gesture must finish", 0, finished.count.toInt())
        }
        try {
            saveScreenshot("$prefix-ready.png")
            if (inline) fixture.startCursorRedraw()
            stage = "opening"
            // Avoid a semantics wait completing Compose's animation before frame capture.
            compose.mainClock.autoAdvance = false
            instrumentation.runOnMainSync { activeSession.workspace.composerOpen.value = true }
            repeat(5) { frame ->
                compose.mainClock.advanceTimeBy(70)
                Thread.sleep(70)
                if (inline && frame == 0) {
                    stage = "opening-scroll"
                    // Scroll before the IME and editor motion settle, as in the
                    // reported gesture. The screen coordinates follow the finger,
                    // rather than shrinking with the changing native View height.
                    val renderedBefore = view.renderTopRow
                    drag(.15f, .4f, duringMotion = true)
                    assertEquals("a short scrolling gesture must not become a long-press selection", false, view.isSelectingText)
                    org.junit.Assert.assertTrue("scrolling during editor opening must enter actual history", view.topRow < 0)
                    org.junit.Assert.assertTrue("the first history gesture must move from its visible anchor, not an unseen grid origin: before=$renderedBefore after=${view.renderTopRow}",
                        view.renderTopRow <= renderedBefore - 3)
                    saveScreenshot("$prefix-opening-scrolled.png")
                    stage = "opening"
                }
                saveScreenshot("$prefix-opening-$frame.png")
            }
            compose.mainClock.autoAdvance = true
            waitForKeyboard(true)
            settleKeyboardAnimation()
            field().performTextInput("继续核对源码🙂")
            saveScreenshot("$prefix-editor-open.png")
            stage = "scrolling"
            captured.setLength(0)
            if (!inline) fixture.holdRepaint = true
            drag(.2f, .78f)
            if (inline) {
                org.junit.Assert.assertTrue("inline Codex scrolls actual local history", view.topRow < -5)
                assertEquals("history scrolling does not send command keys", "", output())
            } else {
                Thread.sleep(70)
                val reports = Regex("\u001b\\[<(64|65);\\d+;\\d+[mM]").findAll(output()).count()
                org.junit.Assert.assertTrue("healthy TUI scrolling must send more than one gated 3-row batch: $reports", reports >= 9)
                fixture.holdRepaint = false
                fixture.repaint()
            }
            saveScreenshot("$prefix-editor-scrolled.png")
            stage = "closing"
            compose.mainClock.autoAdvance = false
            instrumentation.runOnMainSync {
                val controller = androidx.core.view.WindowCompat.getInsetsController(terminalActivity().window, view)
                controller.hide(androidx.core.view.WindowInsetsCompat.Type.ime())
            }
            repeat(5) { frame ->
                compose.mainClock.advanceTimeBy(70)
                Thread.sleep(70)
                saveScreenshot("$prefix-closing-$frame.png")
            }
            compose.mainClock.autoAdvance = true
            waitForKeyboard(false)
            settleKeyboardAnimation()
            fixture.stopCursorRedraw()
            stage = "closed"
            saveScreenshot("$prefix-editor-closed.png")
            val finalRect = android.graphics.Rect()
            instrumentation.runOnMainSync { view.getGlobalVisibleRect(finalRect) }
            assertEquals("closing the composer restores the original viewport top", initialRect.top, finalRect.top)
            assertEquals("closing after scrolling restores the entire terminal viewport", initialRect.bottom, finalRect.bottom)
            val screenshot = instrumentation.uiAutomation.takeScreenshot()
            try {
                val spacing = view.mRenderer.fontLineSpacing
                var painted = 0
                var sampled = 0
                for (y in (initialRect.bottom - spacing * 3)..(initialRect.bottom - spacing) step 3) {
                    for (x in (initialRect.left + initialRect.width() / 5)..(initialRect.right - initialRect.width() / 5) step 4) {
                        val color = screenshot.getPixel(x.coerceIn(0, screenshot.width - 1), y.coerceIn(0, screenshot.height - 1))
                        sampled++
                        if (android.graphics.Color.green(color) in 45..85 && android.graphics.Color.blue(color) in 60..115) painted++
                    }
                }
                org.junit.Assert.assertTrue("actual lower viewport must retain output background instead of a black gap: painted=$painted sampled=$sampled rect=$finalRect",
                    painted > sampled * .4)
            } finally { screenshot.recycle() }
            val xs = frames.map { it.getInt("x") }
            val ys = frames.map { it.getInt("y") }
            org.junit.Assert.assertTrue("native output must not jump horizontally during editor motion: $xs", xs.max() - xs.min() <= 1)
            org.junit.Assert.assertTrue("cursor hide/show during editor motion must not change the terminal's top position: $ys", ys.max() - ys.min() <= 1)
            assertEquals("继续核对源码🙂", activeSession.workspace.draft.value.text)
        } finally {
            compose.mainClock.autoAdvance = true
            fixture.stopCursorRedraw()
            instrumentation.runOnMainSync { view.viewTreeObserver.removeOnPreDrawListener(drawListener) }
            val report = org.json.JSONObject().put("inline", inline).put("frames", org.json.JSONArray(frames))
                .put("gestures", org.json.JSONArray(gestures))
                .put("resizes", org.json.JSONArray(resizeEvents.map { "${it.first}x${it.second}" }))
            java.io.File(context.getExternalFilesDir(null), "$prefix-motion.json").writeText(report.toString(2))
            fixture.close()
        }
    }

    /** A real zmx 0.8.1 snapshot from a larger client, parsed by the app's terminal. */
    @Test fun restoredPersistentScreenScrollsAndKeepsUpdatingAcrossKeyboardTransitions() {
        openTerminal()
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets
            .open("zmx-0.8.1-reattach.vt").use { it.readBytes() }
        activeSession.session.processToEmulator(bytes, bytes.size)
        compose.waitUntil(5_000) { terminalController.view!!.mEmulator.screen.activeTranscriptRows > 20 }
        val view = terminalController.view!!
        repeat(3) { round ->
            compose.onNodeWithContentDescription(context.getString(R.string.key_text)).performClick()
            waitForKeyboard(true)
            settleKeyboardAnimation()
            field().performTextInput(if (round == 0) "继续写" else "🙂")
            hideKeyboard()
            settleKeyboardAnimation()
            val marker = "\r\nRESTORED LIVE $round\r\n".toByteArray()
            activeSession.session.processToEmulator(marker, marker.size)
            compose.waitUntil(5_000) { view.mEmulator.screen.transcriptText.contains("RESTORED LIVE $round") }
        }
        compose.runOnIdle {
            val now = android.os.SystemClock.uptimeMillis()
            for (i in 0..12) {
                val event = android.view.MotionEvent.obtain(now, now + i * 20L,
                    when (i) { 0 -> android.view.MotionEvent.ACTION_DOWN; 12 -> android.view.MotionEvent.ACTION_UP
                        else -> android.view.MotionEvent.ACTION_MOVE },
                    view.width / 2f, view.height * (0.2f + i * 0.05f), 0)
                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                view.onTouchEvent(event)
                event.recycle()
            }
            org.junit.Assert.assertTrue("restored history must respond to a swipe toward older output", view.topRow < 0)
        }
        assertEquals("继续写🙂🙂", activeSession.workspace.draft.value.text)
        assertEquals("local reading and keyboard transitions must not send input", "", output())
    }

    /** Actual touch/IME visibility, native input connection and local draft are distinct routes. */
    @Test fun terminalTapShowsKeyboardAndComposerStillBuffers() {
        openTerminal()
        for (mouseTracking in listOf(false, true)) {
            compose.runOnIdle {
                val mode = if (mouseTracking) "h" else "l"
                val bytes = "\u001b[?1000$mode\u001b[?1006$mode".toByteArray()
                terminalController.view!!.mEmulator.append(bytes, bytes.size)
            }
            hideKeyboard()
            field().assertDoesNotExist()
            tapTerminal()
            waitForKeyboard(true)
            captured.setLength(0) // A mouse-aware program also receives the tap.
            compose.runOnIdle {
                val view = terminalController.view!!
                val imm = view.context.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
                org.junit.Assert.assertTrue("Android must serve the native terminal input route", view.hasFocus() && imm.isActive(view))
                view.onCreateInputConnection(EditorInfo()).commitText("direct🙂", 1)
            }
            compose.waitUntil(5_000) { output() == "direct🙂" }
        }

        captured.setLength(0)
        compose.onNodeWithContentDescription(context.getString(R.string.key_text)).performClick()
        field().assertIsDisplayed().assertIsFocused()
        compose.waitUntil(5_000) { inputConnection != null }
        field().performTextInput("缓冲草稿")
        assertEquals("", output())
        hideKeyboard()
        field().assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.key_text))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, context.getString(R.string.composer_draft_saved)))
            .performClick()
        waitForKeyboard(true)
        field().assertDraft("缓冲草稿").assertIsFocused()
        tapTerminal() // An open draft keeps its input route and unsent text.
        field().assertDraft("缓冲草稿").assertIsFocused()
        captured.setLength(0)
        compose.runOnIdle { inputConnection!!.commitText("x", 1) }
        field().assertDraft("缓冲草稿x")
        assertEquals("", output())
    }

    /** Real Home/return transitions must keep both input routes hidden until a tap. */
    @Test fun backgroundReturnDoesNotOpenKeyboardAndKeepsDraft() {
        openTerminal()
        tapTerminal()
        waitForKeyboard(true)
        backgroundAndReturn()
        tapTerminal()
        waitForKeyboard(true)
        compose.runOnIdle {
            terminalController.view!!.onCreateInputConnection(EditorInfo()).commitText("direct", 1)
        }
        compose.waitUntil(5_000) { output() == "direct" }
        captured.setLength(0)
        compose.onNodeWithContentDescription(context.getString(R.string.key_text)).performClick()
        field().performTextInput("回来继续写🙂")
        waitForKeyboard(true)
        backgroundAndReturn()
        assertEquals("回来继续写🙂", activeSession.workspace.draft.value.text)
        assertEquals("", output())
        compose.onNodeWithContentDescription(context.getString(R.string.key_text)).performClick()
        waitForKeyboard(true)
        field().assertDraft("回来继续写🙂").assertIsFocused()
        compose.onNodeWithContentDescription(context.getString(R.string.composer_send)).performClick()
        compose.waitUntil(5_000) { output().contains("回来继续写🙂") }
        org.junit.Assert.assertFalse("Send must not submit a terminal Enter", output().contains('\r'))
    }

    @Test fun completeAndSendWithoutClosingEditor() {
        openEditor()
        field().performTextInput("cd /home/l")
        compose.waitForIdle()
        val screenshot = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        java.io.File(context.getExternalFilesDir(null), "command-editor.png").outputStream().use {
            screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        screenshot.recycle()
        // Tapping output must keep the local editor/IME route active.
        val outputPoint = compose.runOnIdle {
            val view = terminalController.view!!
            val location = IntArray(2)
            view.getLocationOnScreen(location)
            floatArrayOf(location[0] + view.width / 2f, location[1] + view.height / 2f)
        }
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val now = android.os.SystemClock.uptimeMillis()
        for ((action, time) in listOf(android.view.MotionEvent.ACTION_DOWN to now, android.view.MotionEvent.ACTION_UP to now + 50)) {
            val event = android.view.MotionEvent.obtain(now, time, action, outputPoint[0], outputPoint[1], 0)
            automation.injectInputEvent(event, true)
            event.recycle()
        }
        field().assertIsFocused()
        field().assertDraft("cd /home/l")
        assertEquals("", output())
        key("TAB")
        key("TAB")
        compose.runOnIdle { assertEquals(true, inputConnection!!.deleteSurroundingText(1, 0)) }
        field().performImeAction()
        compose.waitForIdle()
        assertEquals("\u001b[200~cd /home/l\u001b[201~\t\t\u007f", output())
        field().assertIsFocused().assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
        captured.setLength(0)
        field().performTextInput("ls")
        compose.onNodeWithContentDescription(context.getString(R.string.composer_send)).performClick()
        compose.waitUntil(5_000) { output().endsWith("\u001b[201~") }
        assertEquals("\u001b[200~ls\u001b[201~", output())
        compose.onNodeWithContentDescription("Enter").performClick()
        compose.waitUntil(5_000) { output().endsWith("\r") }
        assertEquals("\u001b[200~ls\u001b[201~\r", output())
        captured.setLength(0)
        field().performTextInput("第一行\n第二行")
        compose.onNodeWithContentDescription(context.getString(R.string.composer_send)).performClick()
        compose.waitUntil(5_000) { output().endsWith("\u001b[201~") }
        assertEquals("\u001b[200~第一行\r第二行\u001b[201~", output())
        field().assertIsFocused().assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }

    @Test fun workspaceKeepsDraftModeAndHistoryWhenReturningToPage() {
        val name = "ui-${java.util.UUID.randomUUID()}"
        val workspace = TerminalWorkspaceStore(context).workspace("input-test", SessionPersistence.NONE, name)
        openTerminal(workspace)
        compose.onNodeWithContentDescription(context.getString(R.string.action_more)).performClick()
        compose.onNodeWithText(context.getString(R.string.keys_compact)).performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.key_text)).performClick()
        waitForKeyboard(true)
        field().performTextInput("继续写的草稿🙂")
        key("^C")
        compose.waitUntil(5_000) { output() == "\u0003" }
        field().assertDraft("继续写的草稿🙂")
        captured.setLength(0)
        val top = compose.runOnIdle {
            val view = terminalController.view!!
            val bytes = (1..120).joinToString("\r\n") { "history $it" }.toByteArray()
            view.mEmulator.append(bytes, bytes.size)
            view.onScreenUpdated()
            view.topRow = -22
            view.invalidate()
            view.topRow
        }
        compose.runOnIdle { terminalVisible.value = false }
        compose.onNodeWithText("Other page").assertIsDisplayed()
        val restored = TerminalWorkspaceStore(context).workspace("input-test", SessionPersistence.NONE, name)
        assertEquals("继续写的草稿🙂", restored.draft.value.text)
        assertEquals(false, restored.composerOpen.value)
        assertEquals(true, restored.compactKeys.value)
        compose.runOnIdle { terminalVisible.value = true }
        field().assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.key_text)).performClick()
        waitForKeyboard(true)
        field().assertDraft("继续写的草稿🙂").assertIsFocused()
        compose.waitUntil(5_000) { terminalController.view?.topRow == top }
        assertEquals("", output())
        context.getSharedPreferences("terminal-workspaces", 0).edit().remove("input-test/NONE/$name").apply()
    }

    @Test fun historyReaderSearchRefreshCopyAndScrollStayLocal() {
        openEditor()
        field().performTextInput("保留的问题")
        compose.runOnIdle {
            val view = terminalController.view!!
            val bytes = ((0..119).joinToString("\r\n") { "marker-%03d detail 中文".format(it) } + "\r\n").toByteArray()
            view.mEmulator.append(bytes, bytes.size)
            view.onScreenUpdated()
        }
        compose.onNodeWithContentDescription(context.getString(R.string.reader_open)).performClick()
        field().performTextInput("marker-040")
        field().performImeAction()
        compose.onNodeWithText(context.getString(R.string.reader_match_count, 1, 1)).assertIsDisplayed()
        saveScreenshot("history-reader.png")
        compose.onNodeWithContentDescription(context.getString(R.string.reader_copy_all)).performClick()
        compose.runOnIdle {
            org.junit.Assert.assertTrue(terminalController.clipboardText()!!.contains("marker-040"))
            val view = terminalController.view!!
            val bytes = "after-snapshot\r\n".toByteArray()
            view.mEmulator.append(bytes, bytes.size)
            view.onScreenUpdated()
        }
        field().performTextClearance()
        field().performTextInput("after-snapshot")
        compose.onNodeWithText(context.getString(R.string.reader_match_count, 0, 0)).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.reader_refresh)).performClick()
        compose.onNodeWithText(context.getString(R.string.reader_match_count, 1, 1)).assertIsDisplayed()
        compose.onNodeWithContentDescription(context.getString(R.string.reader_clear_search)).performClick()
        field().performImeAction()
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeUp() }
        compose.waitForIdle()
        compose.runOnIdle { terminalVisible.value = false }
        compose.waitForIdle()
        org.junit.Assert.assertTrue(activeSession.workspace.readerLine > 0)
        val firstVisible = activeSession.workspace.readerText.value.lines()[activeSession.workspace.readerLine]
        compose.runOnIdle { terminalVisible.value = true }
        compose.onNodeWithText(firstVisible).assertIsDisplayed()
        compose.onAllNodesWithContentDescription(context.getString(R.string.reader_live))[0].performClick()
        field().assertDoesNotExist()
        compose.onNodeWithContentDescription(context.getString(R.string.key_text)).performClick()
        waitForKeyboard(true)
        field().assertDraft("保留的问题").assertIsFocused()
        assertEquals("", output())
    }

    @Test fun disconnectedDraftRemainsEditableAndCannotBeSent() {
        openEditor()
        compose.runOnIdle {
            activeSession.connected.value = false
            (activeSession.alive as MutableStateFlow).value = false
        }
        field().performTextInput("断线时继续写")
        compose.onNodeWithContentDescription(context.getString(R.string.composer_send)).assertIsNotEnabled()
        compose.onNodeWithContentDescription("Enter").assertIsNotEnabled()
        field().performImeAction()
        field().assertDraft("断线时继续写")
        assertEquals("", output())
        compose.runOnIdle {
            (activeSession.alive as MutableStateFlow).value = true
            activeSession.connected.value = true
        }
        compose.onNodeWithContentDescription(context.getString(R.string.composer_send)).performClick()
        compose.waitUntil(5_000) { output().endsWith("\u001b[201~") }
        assertEquals("\u001b[200~断线时继续写\u001b[201~", output())
        field().assertDraft("")
    }

    /** Exercise actual IME transitions with idle output, independently of SSH latency. */
    @Test fun idleKeyboardTransitionsKeepDraftAndReportResizeWork() {
        openEditor(requireInputConnection = false)
        field().performTextInput("保留草稿🙂")
        compose.waitForIdle()
        val view = compose.runOnIdle { terminalController.view!! }
        compose.waitUntil(5_000) {
            androidx.core.view.ViewCompat.getRootWindowInsets(view)
                ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
        }
        // The initial editor/IME transition is outside the six measured transitions.
        settleKeyboardAnimation()
        val durations = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val nativeHeights = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val positions = java.util.concurrent.CopyOnWriteArrayList<String>()
        val screenPosition = IntArray(2)
        val framePositions = android.view.ViewTreeObserver.OnPreDrawListener {
            view.getLocationInWindow(screenPosition)
            val position = "${screenPosition[1]}:${view.height}"
            if (positions.lastOrNull() != position) positions.add(position)
            true
        }
        view.viewTreeObserver.addOnPreDrawListener(framePositions)
        val layoutListener = android.view.View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) nativeHeights.add(bottom - top)
        }
        view.addOnLayoutChangeListener(layoutListener)
        val metricsThread = android.os.HandlerThread("terminal-frame-metrics").apply { start() }
        var activityContext: android.content.Context = view.context
        while (activityContext !is android.app.Activity && activityContext is android.content.ContextWrapper)
            activityContext = activityContext.baseContext
        val window = (activityContext as android.app.Activity).window
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            durations.add(metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION))
        }
        window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(metricsThread.looper))
        resizeEvents.clear()
        try {
            repeat(3) {
                for (visible in listOf(false, true)) {
                    compose.runOnIdle {
                        val controller = androidx.core.view.WindowCompat.getInsetsController(window, view)
                        if (!visible) controller.hide(androidx.core.view.WindowInsetsCompat.Type.ime())
                    }
                    if (visible) compose.onNodeWithContentDescription(context.getString(R.string.key_text)).performClick()
                    compose.waitUntil(5_000) {
                        androidx.core.view.ViewCompat.getRootWindowInsets(view)
                            ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == visible
                    }
                    // Allow the real system IME animation to finish before the next transition.
                    settleKeyboardAnimation()
                    compose.runOnIdle {
                        val settledCount = resizeEvents.size
                        view.updateSize()
                        assertEquals("terminal geometry must already match the final layout", settledCount, resizeEvents.size)
                    }
                    if (visible) field().assertIsFocused().assertDraft("保留草稿🙂")
                    else field().assertDoesNotExist()
                    assertEquals("保留草稿🙂", activeSession.workspace.draft.value.text)
                    android.util.Log.i("TerminalUiPerf", "visible=$visible sizes=$resizeEvents heights=$nativeHeights")
                }
            }
            assertEquals("", output())
            org.junit.Assert.assertTrue("each completed IME transition should send at most one resize: $resizeEvents",
                resizeEvents.size <= 6)
            val topPositions = positions.map { it.substringBefore(':').toInt() }
            org.junit.Assert.assertTrue("native viewport follows height changes without shifting its top: $positions",
                topPositions.isEmpty() || topPositions.max() - topPositions.min() <= 1)
            val framesMs = durations.sorted().map { it / 1_000_000.0 }
            android.util.Log.i("TerminalUiPerf", "sixTransitions resizeEvents=${resizeEvents.size} " +
                "frames=${framesMs.size} p50Ms=${framesMs.getOrNull(framesMs.size / 2)} " +
                "p95Ms=${framesMs.getOrNull((framesMs.size * 0.95).toInt())} maxMs=${framesMs.lastOrNull()}")
        } finally {
            val frames = durations.sorted().map { it / 1_000_000.0 }
            val report = org.json.JSONObject().put("frames", frames.size)
                .put("p50_ms", frames.getOrNull(frames.size / 2))
                .put("p95_ms", frames.getOrNull((frames.size * .95).toInt()))
                .put("resizes", resizeEvents.size).put("native_heights", org.json.JSONArray(nativeHeights))
                .put("viewport_positions", org.json.JSONArray(positions))
            java.io.File(context.getExternalFilesDir(null), "ime-motion.json").writeText(report.toString(2))
            view.viewTreeObserver.removeOnPreDrawListener(framePositions)
            view.removeOnLayoutChangeListener(layoutListener)
            window.removeOnFrameMetricsAvailableListener(listener)
            metricsThread.quitSafely()
        }
    }

    @Test fun historyFlingAndSelectionRemainResponsiveWithLargeScrollback() {
        openTerminal()
        val view = terminalController.view!!
        val data = buildString {
            append("\u001b[?25l")
            repeat(1600) { row ->
                append("HISTORY_%04d ".format(row))
                append("\u001b[36m中文历史 e\u0301 🙂 ─│\u001b[0m abcdefghijklmnop\r\n")
            }
        }.toByteArray()
        val outputThread = Thread {
            for (offset in data.indices step 8192) {
                val chunk = data.copyOfRange(offset, minOf(data.size, offset + 8192))
                activeSession.session.processToEmulator(chunk, chunk.size)
            }
        }.apply { start() }
        compose.waitUntil(30_000) {
            view.mEmulator.screen.getSelectedText(0, 0, view.mEmulator.mColumns, view.mEmulator.mRows)
                .contains("HISTORY_1599")
        }
        outputThread.join(5_000)
        val durations = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val metricsThread = android.os.HandlerThread("history-frame-metrics").apply { start() }
        val window = terminalActivity().window
        val listener = android.view.Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            durations.add(metrics.getMetric(android.view.FrameMetrics.TOTAL_DURATION))
        }
        window.addOnFrameMetricsAvailableListener(listener, android.os.Handler(metricsThread.looper))
        fun event(action: Int, down: Long, y: Float) =
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val motion = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(),
                    action, view.width / 2f, view.height * y, 0)
                motion.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                view.onTouchEvent(motion)
                motion.recycle()
            }
        try {
            repeat(3) {
                val down = android.os.SystemClock.uptimeMillis()
                event(android.view.MotionEvent.ACTION_DOWN, down, .2f)
                for (step in 1..20) {
                    Thread.sleep(12)
                    event(android.view.MotionEvent.ACTION_MOVE, down, .2f + step * .025f)
                }
                event(android.view.MotionEvent.ACTION_UP, down, .7f)
                Thread.sleep(100)
                val stop = android.os.SystemClock.uptimeMillis()
                event(android.view.MotionEvent.ACTION_DOWN, stop, .6f)
                val stopped = view.topRow
                Thread.sleep(180)
                assertEquals("a new touch must stop local inertia", stopped, view.topRow)
                event(android.view.MotionEvent.ACTION_CANCEL, stop, .6f)
            }
            org.junit.Assert.assertTrue("real gestures must move through history", view.topRow < -20)
            assertEquals("history gestures send no remote input", "", output())
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val terminalPosition = IntArray(2)
            instrumentation.runOnMainSync { view.getLocationOnScreen(terminalPosition) }
            val pressDown = android.os.SystemClock.uptimeMillis()
            for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
                val press = android.view.MotionEvent.obtain(pressDown, android.os.SystemClock.uptimeMillis(), action,
                    terminalPosition[0] + view.width * .25f,
                    terminalPosition[1] + view.mRenderer.fontLineSpacing * 4f, 0)
                press.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                instrumentation.uiAutomation.injectInputEvent(press, true)
                press.recycle()
                if (action == android.view.MotionEvent.ACTION_DOWN) Thread.sleep(800)
            }
            compose.waitUntil(5_000) { view.isSelectingText }
            org.junit.Assert.assertTrue(!view.selectedText.isNullOrEmpty())
            // Drag the actual popup handle through the system input dispatcher.
            val controller = view.javaClass.getDeclaredField("mTextSelectionCursorController").apply {
                isAccessible = true
            }.get(view) as com.termux.view.textselection.TextSelectionCursorController
            val handle = controller.javaClass.getDeclaredField("mEndHandle").apply {
                isAccessible = true
            }.get(controller) as android.view.View
            instrumentation.runOnMainSync {
                val selection = IntArray(4)
                controller.getSelectors(selection)
                val visibleRect = android.graphics.Rect()
                view.getGlobalVisibleRect(visibleRect)
                android.util.Log.i("TerminalUiPerf", "selection initial=${selection.toList()} top=${view.topRow} " +
                    "point=${view.getPointY(selection[1] + 1)} visible=$visibleRect height=${view.height} " +
                    "handleAttached=${handle.isAttachedToWindow} selected=${view.selectedText.take(30)}")
            }
            saveScreenshot("history-selection-before.png")
            compose.waitUntil(5_000) {
                var shown = false
                instrumentation.runOnMainSync {
                    shown = handle.isAttachedToWindow && handle.width > 0 && handle.height > 0 && handle.isShown
                }
                shown
            }
            instrumentation.waitForIdleSync()
            compose.waitForIdle()
            saveScreenshot("history-selection-before.png")
            val originalSelection = IntArray(4)
            val handlePosition = IntArray(2)
            instrumentation.runOnMainSync {
                controller.getSelectors(originalSelection)
                handle.getLocationOnScreen(handlePosition)
            }
            val handleX = handlePosition[0] + handle.width / 2f
            val handleY = handlePosition[1] + handle.height / 2f
            val dragDown = android.os.SystemClock.uptimeMillis()
            fun drag(action: Int, progress: Float) {
                val motion = android.view.MotionEvent.obtain(dragDown, android.os.SystemClock.uptimeMillis(),
                    action, handleX + view.mRenderer.fontWidth * 4 * progress,
                    handleY + view.mRenderer.fontLineSpacing * 2 * progress, 0)
                motion.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                instrumentation.uiAutomation.injectInputEvent(motion, true)
                motion.recycle()
            }
            drag(android.view.MotionEvent.ACTION_DOWN, 0f)
            instrumentation.runOnMainSync {
                org.junit.Assert.assertTrue("system touch must hit the actual end handle at ${handlePosition.toList()}",
                    (handle as com.termux.view.textselection.TextSelectionHandleView).isDragging)
            }
            for (step in 1..8) {
                Thread.sleep(20)
                drag(android.view.MotionEvent.ACTION_MOVE, step / 8f)
            }
            drag(android.view.MotionEvent.ACTION_UP, 1f)
            instrumentation.waitForIdleSync()
            val draggedSelection = IntArray(4)
            instrumentation.runOnMainSync { controller.getSelectors(draggedSelection) }
            android.util.Log.i("TerminalUiPerf", "selection before=${originalSelection.toList()} " +
                "after=${draggedSelection.toList()} handle=${handlePosition.toList()} size=${handle.width}x${handle.height}")
            saveScreenshot("history-selection.png")
            assertEquals("dragging the end handle keeps the start row", originalSelection[0], draggedSelection[0])
            org.junit.Assert.assertTrue("the actual handle must expand selection into following rows",
                draggedSelection[1] > originalSelection[1])
            org.junit.Assert.assertTrue(view.selectedText.contains('\n'))
            val bitmap = instrumentation.uiAutomation.takeScreenshot()
            java.io.File(context.getExternalFilesDir(null), "history-selection.png").outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        } finally {
            window.removeOnFrameMetricsAvailableListener(listener)
            metricsThread.quitSafely()
            val frames = durations.sorted().map { it / 1_000_000.0 }
            java.io.File(context.getExternalFilesDir(null), "history-motion.json").writeText(
                org.json.JSONObject().put("frames", frames.size)
                    .put("p50_ms", frames.getOrNull(frames.size / 2))
                    .put("p95_ms", frames.getOrNull((frames.size * .95).toInt()))
                    .put("top_row", view.topRow).toString(2))
        }
    }

    @Test fun codexPickerKeepsDraftAndInterruptDoesNotPasteIt() {
        openEditor()
        field().performTextInput("中文问题😀")
        key("⇧←")
        compose.waitUntil(5_000) { output().endsWith("D") }
        assertEquals("\u001b[1;2D", output())
        key("ALT")
        key("↑")
        compose.waitUntil(5_000) { output().endsWith("A") }
        field().assertDraft("中文问题😀")
        key("SHIFT")
        key("TAB")
        compose.waitUntil(5_000) { output().endsWith("Z") }
        assertEquals("\u001b[1;2D\u001b[1;3A\u001b[Z", output())
        key("^C")
        compose.waitUntil(5_000) { output().endsWith("\u0003") }
        field().assertIsFocused().assertDraft("中文问题😀")
        assertEquals("\u001b[1;2D\u001b[1;3A\u001b[Z\u0003", output())
    }

    @Test fun stickyCtrlAndMultilinePromptReachActualTransport() {
        openEditor()
        field().performTextInput("unsent draft")
        key("CTRL")
        field().performTextInput("c")
        compose.waitUntil(5_000) { output().endsWith("\u0003") }
        assertEquals("\u0003", output())
        field().assertDraft("unsent draft")
        field().performTextClearance()
        captured.setLength(0)
        field().performTextInput("检查代码\n中文与英文")
        key("TAB")
        compose.waitUntil(5_000) { output().endsWith("\t") }
        assertEquals("\u001b[200~检查代码\r中文与英文\u001b[201~\t", output())
        field().assertIsFocused().assert(SemanticsMatcher.expectValue(SemanticsProperties.EditableText, AnnotatedString("")))
    }
    @Test fun batchedChinesePreeditDeletionDoesNotBackspaceRemoteCommand() {
        openEditor()
        waitForKeyboard(true)
        settleKeyboardAnimation()
        compose.runOnIdle {
            inputConnection!!.beginBatchEdit()
            inputConnection!!.setComposingText("中文候选", 1)
            inputConnection!!.deleteSurroundingText(1, 0)
            // Commit this programmatically supplied candidate before Gboard
            // receives selection updates for a composition it did not create.
            inputConnection!!.finishComposingText()
            inputConnection!!.endBatchEdit()
        }
        compose.waitUntil(5_000) { activeSession.workspace.draft.value.text == "中文候" }
        field().assertDraft("中文候")
        assertEquals("", output())
        field().performImeAction()
        compose.waitUntil(5_000) { output().endsWith("\u001b[201~") }
        assertEquals("\u001b[200~中文候\u001b[201~", output())
    }

    @Test fun imeCommitThenSendInSameFrameKeepsTheLastCharacter() {
        openEditor()
        val text = "echo pasted-last-character中文"
        compose.runOnIdle {
            inputConnection!!.commitText(text, 1)
            inputConnection!!.performEditorAction(EditorInfo.IME_ACTION_SEND)
        }
        compose.waitUntil(5_000) { output().endsWith("\u001b[201~") }
        assertEquals("\u001b[200~" + text + "\u001b[201~", output())
        field().assertIsFocused()
    }

    /** Only run explicitly while an ADB operator taps the actual vendor keyboard. */
    @Test fun physicalKeyboardChineseCandidateReachesTransport() {
        org.junit.Assume.assumeTrue(
            InstrumentationRegistry.getArguments().getString("physicalImeProbe") == "true")
        openEditor()
        val status = android.os.Bundle().apply { putString("stream", "PHYSICAL_IME_READY\n") }
        InstrumentationRegistry.getInstrumentation().sendStatus(1, status)
        compose.waitUntil(90_000) { output().endsWith("\u001b[201~") }
        assertEquals("\u001b[200~你好\u001b[201~", output())
        saveScreenshot("physical-ime-sent.png")
    }

    private fun saveScreenshot(name: String) {
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        java.io.File(context.getExternalFilesDir(null), name).outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }

    @Test fun moreKeysAndModifiedEnterAreReachable() {
        openEditor()
        compose.onNodeWithContentDescription(context.getString(R.string.key_more)).performClick()
        compose.waitForIdle()
        saveScreenshot("quick-key-panel.png")
        compose.onNodeWithText("HOME").performScrollTo().performClick()
        key("SHIFT")
        compose.onNodeWithText("Enter").performScrollTo().performClick()
        key("CTRL")
        key(context.getString(R.string.keys_show_all))
        compose.onNodeWithText("F12").performScrollTo().performClick()
        compose.waitUntil(5_000) { output().endsWith("~") }
        assertEquals("\u001b[H\u001b[13;2u\u001b[24;5~", output())
    }

    @Test fun pinnedCommandsPreserveDraftUntilExplicitSubmission() {
        openEditor()
        field().performTextInput("保留的问题😀")
        compose.onNodeWithContentDescription(context.getString(R.string.key_more)).performClick()
        key(context.getString(R.string.keys_show_all))
        compose.onNodeWithText(context.getString(R.string.quick_shortcut_configure, "Shift+←")).performScrollTo().performClick()
        compose.waitForIdle()
        saveScreenshot("quick-key-chooser.png")
        compose.onNodeWithText("/model").performScrollTo().performClick()
        compose.onNodeWithContentDescription(context.getString(R.string.key_more)).performClick()
        key("MODEL")
        field().assertDraft("/model")
        assertEquals("", output())
        key(context.getString(R.string.command_restore_draft))
        field().assertDraft("保留的问题😀")
        key("MODEL")
        field().performImeAction()
        compose.waitUntil(5_000) { output().endsWith("\u001b[201~") }
        assertEquals("\u001b[200~/model\u001b[201~", output())
        key(context.getString(R.string.command_restore_draft))
        field().assertDraft("保留的问题😀")
        captured.setLength(0)
        compose.onNodeWithContentDescription(context.getString(R.string.key_more)).performClick()
        key(context.getString(R.string.codex_resume_command))
        field().assertDraft("/resume")
        assertEquals("", output())
        field().performImeAction()
        compose.waitUntil(5_000) { output().endsWith("\u001b[201~") }
        assertEquals("\u001b[200~/resume\u001b[201~", output())
        key(context.getString(R.string.command_restore_draft))
        field().assertDraft("保留的问题😀")
    }

    private fun clipboard(text: String) {
        compose.runOnIdle {
            val manager = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            manager.setPrimaryClip(android.content.ClipData.newPlainText("test", text))
        }
    }

    @Test fun pasteReplacesDraftSelectionAndDoesNotSendOrInterrupt() {
        openEditor()
        field().performTextInput("echo old tail")
        field().performTextInputSelection(androidx.compose.ui.text.TextRange(5, 8))
        clipboard("新🙂\u0003")
        key("CTRL")
        key("^V")
        field().assertDraft("echo 新🙂 tail")
        assertEquals("", output())
        field().performTextInput("x") // Sticky Ctrl was cleared by paste.
        field().assertDraft("echo 新🙂x tail")
        assertEquals("", output())
    }

    @Test fun directSingleLinePasteAndMultilineReview() {
        openEditor()
        compose.onNodeWithContentDescription(context.getString(R.string.action_close)).performClick()
        clipboard("echo 中文\u0003")
        key("^V")
        compose.waitUntil(5_000) { output().isNotEmpty() }
        assertEquals("\u001b[200~echo 中文\u001b[201~", output())
        captured.setLength(0)
        clipboard("echo one\necho two\n")
        key("^V")
        field().assertDraft("echo one\necho two\n")
        assertEquals("", output())
        field().assertIsFocused()
        saveScreenshot("clipboard-multiline-review.png")
    }

    @Test fun hardwareClipboardShortcutsStayInDraftAndCtrlCCopiesSelection() {
        openEditor()
        field().performTextInput("copy this")
        field().performTextInputSelection(androidx.compose.ui.text.TextRange(0, 4))
        field().performKeyInput {
            keyDown(androidx.compose.ui.input.key.Key.CtrlLeft)
            pressKey(androidx.compose.ui.input.key.Key.C)
            keyUp(androidx.compose.ui.input.key.Key.CtrlLeft)
        }
        compose.runOnIdle { assertEquals("copy", terminalController.clipboardText()) }
        assertEquals("", output())
        clipboard("粘贴")
        field().performKeyInput {
            keyDown(androidx.compose.ui.input.key.Key.CtrlLeft)
            pressKey(androidx.compose.ui.input.key.Key.V)
            keyUp(androidx.compose.ui.input.key.Key.CtrlLeft)
        }
        field().assertDraft("粘贴 this")
        assertEquals("", output())
    }

    @Test fun hardwareSelectAllAndCopyOperateOnLocalDraft() {
        openEditor()
        field().performTextInput("local draft 中文")
        field().performKeyInput {
            keyDown(androidx.compose.ui.input.key.Key.CtrlLeft)
            pressKey(androidx.compose.ui.input.key.Key.A)
            pressKey(androidx.compose.ui.input.key.Key.C)
            keyUp(androidx.compose.ui.input.key.Key.CtrlLeft)
        }
        compose.runOnIdle { assertEquals("local draft 中文", terminalController.clipboardText()) }
        field().assertDraft("local draft 中文")
        assertEquals("", output())
    }

    @Test fun outputSelectionWhileDraftOpenTurnsInterruptIntoCopy() {
        openEditor()
        field().performTextInput("保留草稿")
        var selected = ""
        compose.runOnIdle {
            val view = terminalController.view!!
            val event = android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_DOWN, 24f, 12f, 0)
            view.startTextSelectionMode(event)
            event.recycle()
            assertEquals(true, view.isSelectingText)
            selected = view.selectedText
            org.junit.Assert.assertTrue(selected.isNotEmpty())
        }
        compose.waitForIdle()
        saveScreenshot("clipboard-selection-before-copy.png")
        compose.runOnIdle { assertEquals("Selection should survive recomposition", true, terminalController.view!!.isSelectingText) }
        key(context.getString(R.string.copy_text))
        compose.runOnIdle { assertEquals(selected, terminalController.clipboardText()) }
        field().assertDraft("保留草稿")
        assertEquals("", output())
        compose.onNodeWithContentDescription(context.getString(R.string.key_interrupt)).assertExists()
        saveScreenshot("clipboard-copy-keeps-draft.png")
    }

    @Test fun heldHardwareCopyOfOutputWithEditorFocusedNeverInterrupts() {
        openEditor()
        field().performTextInput("keep draft")
        var selected = ""
        compose.runOnIdle {
            val view = terminalController.view!!
            val event = android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_DOWN, 24f, 12f, 0)
            view.startTextSelectionMode(event)
            event.recycle()
            selected = view.selectedText
        }
        compose.waitForIdle()
        compose.runOnIdle {
            val root = terminalController.view!!.rootView
            root.dispatchKeyEvent(android.view.KeyEvent(0, 0, android.view.KeyEvent.ACTION_DOWN,
                android.view.KeyEvent.KEYCODE_C, 0, android.view.KeyEvent.META_CTRL_ON))
        }
        compose.waitForIdle() // The selection has gone, but C is still held.
        compose.runOnIdle {
            val root = terminalController.view!!.rootView
            root.dispatchKeyEvent(android.view.KeyEvent(0, 500, android.view.KeyEvent.ACTION_DOWN,
                android.view.KeyEvent.KEYCODE_C, 1, android.view.KeyEvent.META_CTRL_ON))
            root.dispatchKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_C))
            assertEquals(selected, terminalController.clipboardText())
        }
        assertEquals("", output())
        field().assertDraft("keep draft")
    }

    @Test fun modifierTapCancelsAndLongPressLocksUntilExplicitlyCancelled() {
        openEditor()
        key("CTRL")
        key("CTRL")
        field().performTextInput("c")
        field().assertDraft("c")
        assertEquals("", output())
        field().performTextClearance()
        compose.onNodeWithText("CTRL").performTouchInput { longClick() }
        compose.runOnIdle { assertEquals(true, terminalController.ctrlLocked) }
        saveScreenshot("simple-modifier-locked.png")
        key("←")
        key("←")
        compose.waitUntil(5_000) { output() == "\u001b[1;5D\u001b[1;5D" }
        key("CTRL")
        compose.runOnIdle { assertEquals(false, terminalController.ctrlActive) }
        key("←")
        compose.waitUntil(5_000) { output().endsWith("\u001b[D") }
        assertEquals("\u001b[1;5D\u001b[1;5D\u001b[D", output())
    }

    @Test fun compactPanelKeepsAdvancedKeysReachableAndBackPreservesDraft() {
        openEditor()
        field().performTextInput("keep draft")
        compose.onNodeWithContentDescription(context.getString(R.string.key_more)).performClick()
        compose.onNodeWithText("F12").assertDoesNotExist()
        compose.onNodeWithText("^D").assertDoesNotExist()
        saveScreenshot("simple-common-keys.png")
        key(context.getString(R.string.keys_show_all))
        compose.onNodeWithText("F12").performScrollTo().assertIsDisplayed()
        saveScreenshot("simple-all-keys.png")
        key("CTRL")
        compose.onNodeWithContentDescription(context.getString(R.string.action_back)).performClick()
        compose.runOnIdle { assertEquals(false, terminalController.ctrlActive) }
        compose.onNodeWithText("F12").assertDoesNotExist()
        field().assertDraft("keep draft")
        assertEquals(0, navigationBacks)
        compose.onNodeWithContentDescription(context.getString(R.string.action_back)).performClick()
        field().assertDoesNotExist()
        assertEquals(0, navigationBacks)
        compose.onNodeWithContentDescription(context.getString(R.string.key_text)).performClick()
        field().assertDraft("keep draft")
        compose.onNodeWithContentDescription(context.getString(R.string.key_more)).performClick()
        compose.onNodeWithText("F12").assertDoesNotExist() // Compact each time the panel opens.
        assertEquals("", output())
    }
}
