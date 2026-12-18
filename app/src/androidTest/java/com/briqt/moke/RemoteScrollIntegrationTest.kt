/* Added for Resume Terminal, 2026-10-11. SPDX-License-Identifier: GPL-3.0-or-later */
package com.briqt.moke

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.inputmethod.EditorInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.data.Host
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.terminal.TermSession
import com.briqt.moke.ui.MokeApp
import com.briqt.moke.ui.MokeViewModel
import com.briqt.moke.ui.theme.MokeTheme
import com.termux.view.TerminalView
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Real touch gestures and SSH PTY output, with delayed input and repaint batches. */
class RemoteScrollIntegrationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun weakNetworkStopsRemoteScrollAndKeepsLocalHistoryAndTyping() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Run scripts/test-scroll-ssh.py for the isolated SSH fixture", args.containsKey("scroll_fixture_port"))
        val context = instrumentation.targetContext
        val host = Host(id = "remote-scroll-fixture", label = "Weak network scrolling",
            host = args.getString("scroll_fixture_host")!!,
            port = args.getString("scroll_fixture_port")!!.toInt(), username = "fixture",
            password = args.getString("scroll_fixture_password")!!, startupCommand = "scroll-fixture")
        val known = KnownHosts(context)
        known.store(KnownHosts.idOf(host.host, host.port), args.getString("scroll_fixture_fingerprint")!!)
        val models = ViewModelStore()
        val drafts = context.getSharedPreferences("terminal-workspaces", android.content.Context.MODE_PRIVATE)
        val recentBefore = drafts.getString("recent", null)?.takeUnless {
            JSONObject(it).optString("host") == host.id
        }
        lateinit var vm: MokeViewModel
        lateinit var session: TermSession
        lateinit var view: TerminalView
        var created = false
        val observations = JSONObject()
        fun await(condition: () -> Boolean) = compose.waitUntil(20_000, condition)
        fun text(): String {
            var result = ""
            instrumentation.runOnMainSync { result = session.session.emulator?.screen?.transcriptText.orEmpty() }
            return result
        }
        fun position(): Int = Regex("SCROLL_POSITION: (\\d+)").find(text())!!.groupValues[1].toInt()
        fun screenshot(name: String) {
            instrumentation.waitForIdleSync()
            val bitmap = instrumentation.uiAutomation.takeScreenshot()
            File(context.getExternalFilesDir(null), name).outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
        fun event(action: Int, downTime: Long, y: Float) {
            instrumentation.runOnMainSync {
                val touch = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, view.width / 2f, y, 0)
                touch.source = InputDevice.SOURCE_TOUCHSCREEN
                view.onTouchEvent(touch)
                touch.recycle()
            }
        }
        fun drag(start: Float, end: Float, steps: Int = 24, interval: Long = 14) {
            val down = SystemClock.uptimeMillis()
            event(MotionEvent.ACTION_DOWN, down, view.height * start)
            for (step in 1..steps) {
                Thread.sleep(interval)
                event(MotionEvent.ACTION_MOVE, down, view.height * (start + (end - start) * step / steps))
            }
            event(MotionEvent.ACTION_UP, down, view.height * end)
        }
        fun type(value: String) {
            instrumentation.runOnMainSync {
                assertTrue(view.onCreateInputConnection(EditorInfo()).commitText(value, 1))
            }
        }
        fun sampleAfterLift(prefix: String, expectedDirection: Int): Int {
            val before = position()
            if (expectedDirection < 0) drag(.24f, .74f) else drag(.74f, .24f)
            val released = SystemClock.uptimeMillis()
            observations.put(prefix + "_before", before)
            Thread.sleep(450)
            observations.put(prefix + "_450ms", position())
            Thread.sleep((released + 1_000 - SystemClock.uptimeMillis()).coerceAtLeast(1))
            val settled = position()
            observations.put(prefix + "_1000ms", settled)
            screenshot("scroll-" + prefix + "-stopped.png")
            Thread.sleep((released + 2_500 - SystemClock.uptimeMillis()).coerceAtLeast(1))
            val later = position()
            observations.put(prefix + "_2500ms", later)
            screenshot("scroll-" + prefix + "-later.png")
            assertTrue("the real remote TUI must respond in the dragged direction",
                (settled - before) * expectedDirection > 0)
            assertEquals("after the in-flight repaint arrives, a lifted finger must not leave scrolling queued", settled, later)
            return later
        }
        try {
            instrumentation.runOnMainSync {
                vm = MokeViewModel(context.applicationContext as MokeApplication)
                models.put("fixture", vm)
                created = true
            }
            lateinit var save: kotlinx.coroutines.Job
            instrumentation.runOnMainSync { save = vm.save(host) }
            kotlinx.coroutines.runBlocking { save.join() }
            compose.setContent { MokeTheme { MokeApp(vm) } }
            compose.onNode(hasText(host.label) and hasText(host.protocol) and
                hasText("${host.username}@${host.host}:${host.port}") and hasClickAction())
                .performScrollTo().performClick()
            await { vm.sessions.sessions.value.any { it.host.id == host.id && it.connected.value } }
            session = vm.sessions.sessions.value.single { it.host.id == host.id }
            await { session.controller.view != null && text().contains("SCROLL_POSITION:") }
            view = session.controller.view!!
            screenshot("scroll-remote-ready.png")
            sampleAfterLift("up", -1)
            sampleAfterLift("reverse", 1)
            type("PHONE_INPUT_123")
            await { text().contains("TYPED: PHONE_INPUT_123") }
            screenshot("scroll-input-preserved.png")

            // The same real remote process now exits its mouse TUI and prints history.
            type("HISTORY\n")
            await { !view.mEmulator.isMouseTrackingActive &&
                view.mEmulator.screen.activeTranscriptRows > 500 && text().contains("HISTORY_READY") }
            drag(.26f, .39f, steps = 6, interval = 10)
            val afterDrag = view.topRow
            Thread.sleep(90)
            val duringFling = view.topRow
            assertTrue("local history still supports inertia", duringFling < afterDrag)
            val down = SystemClock.uptimeMillis()
            event(MotionEvent.ACTION_DOWN, down, view.height * .6f)
            val stopped = view.topRow
            Thread.sleep(450)
            assertEquals("touching local history stops its inertia immediately", stopped, view.topRow)
            event(MotionEvent.ACTION_CANCEL, down, view.height * .6f)
            observations.put("local_after_drag", afterDrag).put("local_during_fling", duringFling)
                .put("local_touch_stopped", stopped)
            screenshot("scroll-local-history-stopped.png")
            type("AFTER_HISTORY_456")
            await { text().contains("HISTORY_INPUT: AFTER_HISTORY_456") }
            observations.put("typing_preserved", true)
            File(context.getExternalFilesDir(null), "scroll-observations.json").writeText(observations.toString(2))
        } catch (failure: Throwable) {
            observations.put("failure", failure.toString())
            runCatching {
                screenshot("scroll-failed.png")
                var diagnostics = "No fixture session"
                if (created) instrumentation.runOnMainSync {
                    val active = vm.sessions.sessions.value.firstOrNull { it.host.id == host.id }
                    if (active != null) diagnostics = "alive=${active.alive.value} connected=${active.connected.value}\n" +
                        active.session.emulator?.screen?.transcriptText.orEmpty()
                }
                File(context.getExternalFilesDir(null), "scroll-failure.txt").writeText(diagnostics)
            }
            throw failure
        } finally {
            if (created) {
                File(context.getExternalFilesDir(null), "scroll-observations.json").writeText(observations.toString(2))
                instrumentation.runOnMainSync {
                    vm.sessions.sessions.value.filter { it.host.id == host.id }.forEach { vm.closeSession(it.id) }
                }
                lateinit var deletion: kotlinx.coroutines.Job
                instrumentation.runOnMainSync { deletion = vm.delete(host) }
                kotlinx.coroutines.runBlocking { deletion.join() }
                instrumentation.runOnMainSync { models.clear() }
            }
            drafts.edit().apply {
                drafts.all.keys.filter { it.startsWith(host.id + "/") }.forEach { remove(it) }
                if (recentBefore == null) remove("recent") else putString("recent", recentBefore)
            }.commit()
            known.forget(KnownHosts.idOf(host.host, host.port))
        }
    }
}
