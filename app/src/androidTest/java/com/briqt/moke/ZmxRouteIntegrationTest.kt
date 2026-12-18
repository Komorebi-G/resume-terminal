/* Added for Resume Terminal, 2026-10-07. SPDX-License-Identifier: GPL-3.0-or-later */
package com.briqt.moke

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.data.Host
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.terminal.*
import com.briqt.moke.ui.MokeApp
import com.briqt.moke.ui.MokeViewModel
import com.briqt.moke.ui.theme.MokeTheme
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Actual app dialogs, two SSH entry points and sequential owners of one real zmx PTY. */
class ZmxRouteIntegrationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun singleOwnerHandoffAndRouteChangeKeepTheSameTaskAndDraft() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Run scripts/test-reconnect-ssh.py for the isolated SSH fixture", args.containsKey("route_fixture_port_a"))
        val context = instrumentation.targetContext
        val original = Host(id = "real-route-fixture", label = "Single-device SSH check",
            host = args.getString("route_fixture_host")!!,
            port = args.getString("route_fixture_port_a")!!.toInt(), username = "fixture",
            password = args.getString("route_fixture_password")!!, persistence = SessionPersistence.ZMX,
            zmxSessionName = "route-work")
        val changed = original.copy(port = args.getString("route_fixture_port_b")!!.toInt())
        val aliasHost = changed.copy(id = "real-route-alias-fixture", label = "Same host via another address")
        val known = KnownHosts(context)
        for (host in listOf(original, changed)) known.store(KnownHosts.idOf(host.host, host.port),
            args.getString("route_fixture_fingerprint")!!)
        lateinit var vm: MokeViewModel
        lateinit var source: TermSession
        lateinit var restored: TermSession
        lateinit var peer: TermSession
        val peerSessions = SessionManager(context)
        val models = ViewModelStore()
        val drafts = context.getSharedPreferences("terminal-workspaces", android.content.Context.MODE_PRIVATE)
        val recentBefore = drafts.getString("recent", null)
        var created = false
        fun await(condition: () -> Boolean) = compose.waitUntil(20_000, condition)
        fun text(session: TermSession): String {
            var result = ""
            instrumentation.runOnMainSync { result = session.session.emulator?.screen?.transcriptText.orEmpty() }
            return result
        }
        fun save(host: Host) {
            lateinit var job: kotlinx.coroutines.Job
            instrumentation.runOnMainSync { job = vm.save(host) }
            kotlinx.coroutines.runBlocking { job.join() }
            await { vm.hosts.value.any { it.id == host.id && it.port == host.port } }
        }
        fun screenshot(name: String) {
            compose.waitForIdle()
            instrumentation.waitForIdleSync()
            Thread.sleep(350)
            val bitmap = instrumentation.uiAutomation.takeScreenshot()
            java.io.File(context.getExternalFilesDir(null), name).outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
        fun openHost() {
            compose.onNodeWithText(context.getString(R.string.nav_connections)).performClick()
            compose.onNodeWithText(original.label).performScrollTo().performClick()
        }
        try {
            instrumentation.runOnMainSync {
                vm = MokeViewModel(context.applicationContext as MokeApplication)
                models.put("fixture", vm)
                created = true
            }
            save(original)
            compose.setContent { MokeTheme { MokeApp(vm) } }
            compose.onNodeWithText(original.label).performScrollTo().performClick()
            await { vm.sessions.sessions.value.any { it.host.id == original.id && it.zmxOccupancy.value != null } }
            source = vm.sessions.sessions.value.single { it.host.id == original.id }
            assertFalse(source.connected.value)
            val before = Zmx.parseDiscovery(source.transport.exec(Zmx.DISCOVER_CMD)!!) as ZmxDiscovery.Ready
            val pid = before.sessions.single { it.name == "route-work" }.pid
            assertTrue(before.exclusiveReady)
            assertTrue(before.titleTrackingReady)
            assertEquals("服务日志 · 中文🙂", before.sessions.single { it.name == "route-work" }.title)
            assertEquals(4, before.sessions.size)
            assertNotNull(before.hostId)
            assertEquals(1, before.sessions.single { it.name == "route-work" }.clients)
            compose.onNodeWithText(context.getString(R.string.zmx_takeover_title)).assertIsDisplayed()
            compose.onNodeWithText("电脑验证", substring = true).assertIsDisplayed()
            screenshot("handoff-busy.png")
            compose.onNodeWithText(context.getString(R.string.zmx_choose_other)).performClick()
            compose.onNodeWithText(context.getString(R.string.zmx_picker_prompt)).assertIsDisplayed()
            assertTrue("declining takeover keeps SSH available for selection", source.alive.value)
            await { !source.zmxState.value.busy }
            compose.onNodeWithText("服务日志 · 中文🙂").assertIsDisplayed()
            compose.onNodeWithText("课程实验 · 中文🙂").assertIsDisplayed()
            screenshot("choose-other.png")
            compose.onNodeWithText(context.getString(R.string.action_cancel)).performClick()
            await { vm.sessions.get(source.id) == null }
            openHost()
            await { vm.sessions.sessions.value.any { it.host.id == original.id && it.zmxOccupancy.value != null } }
            source = vm.sessions.sessions.value.single { it.remoteZmxName.value == "route-work" }
            compose.onNodeWithText(context.getString(R.string.zmx_choose_other)).performClick()
            await { !source.zmxState.value.busy }
            compose.onNodeWithText("terminal-2").performClick()
            await { vm.sessions.sessions.value.any { it.remoteZmxName.value == "terminal-2" && it.connected.value } }
            val second = vm.sessions.sessions.value.single { it.remoteZmxName.value == "terminal-2" }
            assertNull(vm.sessions.get(source.id))
            val afterChoice = Zmx.parseDiscovery(second.transport.exec(Zmx.DISCOVER_CMD)!!) as ZmxDiscovery.Ready
            assertEquals(pid, afterChoice.sessions.single { it.name == "route-work" }.pid)
            assertEquals("desktop terminal 4 remains attached", 1,
                afterChoice.sessions.single { it.name == "route-work" }.clients)
            screenshot("chosen-terminal-2.png")
            compose.onNodeWithContentDescription(context.getString(R.string.zmx_open)).performClick()
            await { !second.zmxState.value.busy && second.zmxState.value.sessions.size == 4 }
            compose.onNodeWithText("terminal-2").assertIsDisplayed()
            compose.onAllNodesWithText("课程实验 · 中文🙂").onLast().assertIsDisplayed()
            compose.onNodeWithText("服务日志 · 中文🙂").assertIsDisplayed()
            compose.onNodeWithText("后台任务监控").assertIsDisplayed()
            screenshot("terminal-titles.png")
            instrumentation.runOnMainSync { second.session.write("TITLE_UPDATE") }
            await { second.title.value == "课程实验 · 新标题🙂" }
            compose.onNodeWithContentDescription(context.getString(R.string.tmux_retry)).performClick()
            await { !second.zmxState.value.busy && second.zmxState.value.sessions
                .single { it.name == "terminal-2" }.title == "课程实验 · 新标题🙂" }
            compose.onAllNodesWithText("课程实验 · 新标题🙂").onLast().assertIsDisplayed()
            screenshot("terminal-title-updated.png")
            androidx.test.espresso.Espresso.pressBack()
            compose.onNodeWithContentDescription(context.getString(R.string.action_back)).performClick()
            save(original)
            openHost()
            await { vm.sessions.sessions.value.any { it.host.id == original.id && it.zmxOccupancy.value != null } }
            source = vm.sessions.sessions.value.single { it.remoteZmxName.value == "route-work" }
            compose.onNodeWithText(context.getString(R.string.zmx_takeover)).performClick()
            await { source.connected.value && text(source).contains("ROUTE_HISTORY_000") }
            source.workspace.draft.value = androidx.compose.ui.text.input.TextFieldValue("接管与换入口保留草稿")
            screenshot("handoff-phone.png")

            // A second, differently sized device cannot attach until it confirms.
            instrumentation.runOnMainSync {
                peer = peerSessions.open(original, remoteZmxName = "route-work",
                    startupCommand = Zmx.attachCommand("route-work", existingOnly = true))
                peer.session.updateSize(110, 45, 8, 16)
            }
            await { peer.zmxOccupancy.value != null }
            assertFalse(peer.connected.value)
            assertTrue(source.alive.value)
            instrumentation.runOnMainSync { peer.session.write(Zmx.takeoverReply(peer.zmxOccupancy.value!!)) }
            await { peer.connected.value && !source.alive.value }
            assertEquals("手机", source.takenBy.value)
            assertTrue(text(source).contains("task still running") || text(source).contains("任务仍在运行"))
            screenshot("handoff-revoked.png")
            assertEquals(1, (Zmx.parseDiscovery(peer.transport.exec(Zmx.DISCOVER_CMD)!!)
                as ZmxDiscovery.Ready).sessions.single { it.name == "route-work" }.clients)

            save(changed)
            compose.onNode(hasText(context.getString(R.string.reconnect), substring = true) and hasClickAction())
                .performClick()
            await { vm.sessions.sessions.value.any { it.host.id == original.id &&
                it.host.port == changed.port && it.zmxOccupancy.value != null } }
            restored = vm.sessions.sessions.value.single { it.remoteZmxName.value == "route-work" }
            compose.onNodeWithText(context.getString(R.string.zmx_takeover)).performClick()
            await { restored.connected.value && text(restored).contains("ROUTE_HISTORY_000") && !peer.alive.value }
            assertEquals(changed.port, restored.host.port)
            assertSame(source.workspace, restored.workspace)
            assertEquals("接管与换入口保留草稿", restored.workspace.draft.value.text)
            screenshot("handoff-returned.png")
            repeat(3) { round ->
                instrumentation.runOnMainSync {
                    restored.session.updateSize(71, 27, 8, 16)
                    restored.session.write("PHONE_" + round)
                }
                await { text(restored).contains("ACK_PHONE_" + round) }
                instrumentation.runOnMainSync {
                    restored.session.updateSize(71, 55, 8, 16)
                    restored.session.write("PHONE_OPEN_" + round)
                }
                await { text(restored).contains("ACK_PHONE_OPEN_" + round) }
            }
            val after = Zmx.parseDiscovery(restored.transport.exec(Zmx.DISCOVER_CMD)!!) as ZmxDiscovery.Ready
            assertEquals(pid, after.sessions.single { it.name == "route-work" }.pid)
            assertEquals(1, after.sessions.single { it.name == "route-work" }.clients)

            // A separate saved entry reaching the same account and socket
            // directory must replace the local route, without another list row.
            save(aliasHost)
            compose.onNodeWithContentDescription(context.getString(R.string.action_back)).performClick()
            compose.onNodeWithText(context.getString(R.string.nav_connections)).performClick()
            compose.onNodeWithText(aliasHost.label).performScrollTo().performClick()
            await { vm.sessions.sessions.value.any { it.host.id == aliasHost.id && it.remoteZmxHostId.value != null } }
            val alias = vm.sessions.sessions.value.single { it.host.id == aliasHost.id }
            assertEquals(after.hostId, alias.remoteZmxHostId.value)
            await { vm.sessions.get(restored.id) == null }
            assertEquals(1, vm.sessions.sessions.value.count { it.remoteZmxName.value == "route-work" })
            assertEquals("接管与换入口保留草稿", alias.workspace.draft.value.text)
            await { alias.connected.value || alias.zmxOccupancy.value != null }
            if (alias.zmxOccupancy.value != null)
                compose.onNodeWithText(context.getString(R.string.zmx_takeover)).performClick()
            await { alias.connected.value && text(alias).contains("ROUTE_HISTORY_000") }
            compose.onNodeWithContentDescription(context.getString(R.string.action_back)).performClick()
            compose.onNodeWithText(context.getString(R.string.nav_sessions)).performClick()
            screenshot("alias-sessions.png")

            alias.transport.close()
            await { !alias.alive.value }
            compose.onNodeWithText("· " + context.getString(R.string.session_disconnected_short)).assertIsDisplayed()
            compose.onNodeWithText("· " + context.getString(R.string.session_ended_short)).assertDoesNotExist()
            val running = Zmx.parseDiscovery(second.transport.exec(Zmx.DISCOVER_CMD)!!) as ZmxDiscovery.Ready
            assertEquals(pid, running.sessions.single { it.name == "route-work" }.pid)
            screenshot("disconnected-sessions.png")

            // Reopening via the host card used to accumulate dead entries even
            // when its address never changed.
            compose.onNodeWithText(context.getString(R.string.nav_connections)).performClick()
            compose.onNodeWithText(aliasHost.label).performScrollTo().performClick()
            await { vm.sessions.sessions.value.any { it.host.id == aliasHost.id && it.id != alias.id && it.connected.value } }
            assertNull(vm.sessions.get(alias.id))
            assertEquals(1, vm.sessions.sessions.value.count { it.remoteZmxName.value == "route-work" })
            val reopened = vm.sessions.sessions.value.single { it.remoteZmxName.value == "route-work" }
            assertTrue(Zmx.parseAction(second.transport.exec(Zmx.killCommand("route-work"))!!)!!.ok)
            await { !reopened.alive.value }
            lateinit var refresh: kotlinx.coroutines.Job
            instrumentation.runOnMainSync { refresh = vm.refreshZmx(second) }
            kotlinx.coroutines.runBlocking { refresh.join() }
            assertEquals(false, reopened.remoteZmxRunning.value)
            compose.onNodeWithContentDescription(context.getString(R.string.action_back)).performClick()
            compose.onNodeWithText(context.getString(R.string.nav_sessions)).performClick()
            compose.onNodeWithText("· " + context.getString(R.string.session_ended_short)).assertIsDisplayed()
            screenshot("remote-ended-sessions.png")
        } finally {
            if (created) instrumentation.runOnMainSync {
                vm.sessions.sessions.value.filter { it.host.id in setOf(original.id, aliasHost.id) }
                    .forEach { vm.closeSession(it.id) }
                peerSessions.sessions.value.forEach { peerSessions.close(it.id) }
            }
            if (created) {
                for (host in listOf(original, aliasHost)) {
                    lateinit var job: kotlinx.coroutines.Job
                    instrumentation.runOnMainSync { job = vm.delete(host) }
                    kotlinx.coroutines.runBlocking { job.join() }
                }
                instrumentation.runOnMainSync { models.clear() }
            }
            drafts.edit().apply {
                drafts.all.keys.filter { it.startsWith(original.id + "/") || it.startsWith(aliasHost.id + "/") }
                    .forEach { remove(it) }
                if (recentBefore == null) remove("recent") else putString("recent", recentBefore)
            }.commit()
            for (host in listOf(original, changed)) known.forget(KnownHosts.idOf(host.host, host.port))
        }
    }
}
