// SPDX-License-Identifier: GPL-3.0-or-later
package com.briqt.moke

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.data.Host
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.terminal.KnownHosts
import com.briqt.moke.ui.MokeApp
import com.briqt.moke.ui.MokeViewModel
import com.briqt.moke.ui.theme.MokeTheme
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Run with scripts/test-reconnect-ssh.py --ports-only. All HTTP data must cross the SSH connection. */
class PortRouteIntegrationTest {
    @get:Rule val compose = createComposeRule()

    private fun bind(port: Int = 0) = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress("127.0.0.1", port))
    }

    private fun request(port: Int, body: ByteArray? = null) {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 8_000
            val method = if (body == null) "GET" else "POST"
            val header = "$method / HTTP/1.0\r\nHost: localhost\r\nContent-Length: ${body?.size ?: 0}\r\n\r\n"
            socket.getOutputStream().apply { write(header.toByteArray()); if (body != null) write(body); flush() }
            val response = socket.getInputStream().readBytes()
            val headers = String(response, Charsets.ISO_8859_1)
            assertTrue(headers.startsWith("HTTP/1.0 200"))
            val start = headers.indexOf("\r\n\r\n") + 4
            assertArrayEquals(body ?: "FORWARD_OK".toByteArray(), response.copyOfRange(start, response.size))
        }
    }

    @Test fun conflictEditPauseAndLastDisconnectReleaseTheActualSocket() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.containsKey("route_fixture_web"))
        val remote = args.getString("route_fixture_web")!!.toInt()
        val context = instrumentation.targetContext
        val host = Host(id = "port-fixture-$remote", label = "Web preview $remote",
            host = args.getString("route_fixture_host")!!, port = args.getString("route_fixture_port_a")!!.toInt(),
            username = "fixture", password = args.getString("route_fixture_password")!!,
            persistence = SessionPersistence.ZMX, zmxSessionName = "terminal-2", discoverPorts = false)
        val known = KnownHosts(context)
        val endpoint = KnownHosts.idOf(host.host, host.port)
        val previousKey = known.stored(endpoint)
        val models = ViewModelStore()
        val drafts = context.getSharedPreferences("terminal-workspaces", android.content.Context.MODE_PRIVATE)
        val recent = drafts.getString("recent", null)
        lateinit var vm: MokeViewModel
        instrumentation.runOnMainSync {
            vm = MokeViewModel(context.applicationContext as MokeApplication)
            models.put("ports", vm)
        }
        fun waitFor(predicate: () -> Boolean) = compose.waitUntil(25_000, predicate)
        fun submit(change: () -> Job) {
            lateinit var job: Job
            instrumentation.runOnMainSync { job = change() }
            runBlocking { job.join() }
        }
        fun screenshot(name: String) {
            compose.waitForIdle()
            instrumentation.waitForIdleSync()
            Thread.sleep(400)
            val bitmap = instrumentation.uiAutomation.takeScreenshot()
            java.io.File(context.getExternalFilesDir(null), "forward-$name.png").outputStream().use {
                bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            bitmap.recycle()
        }
        fun text(id: Int) = compose.onNodeWithText(context.getString(id))
        fun icon(id: Int) = compose.onNodeWithContentDescription(context.getString(id))
        fun apply() = compose.onAllNodesWithText(context.getString(R.string.fwd_add)).onLast()
            .assertIsEnabled().performClick()
        fun profile() = vm.hosts.value.singleOrNull { it.id == host.id }
        fun sessions() = vm.sessions.sessions.value.filter { it.host.id == host.id }
        try {
            known.store(endpoint, args.getString("route_fixture_fingerprint")!!)
            submit { vm.save(host) }
            waitFor { profile() != null }
            compose.setContent { MokeTheme { MokeApp(vm) } }
            compose.onNodeWithText(host.label).performScrollTo().performClick()
            waitFor { sessions().singleOrNull()?.connected?.value == true }
            val first = sessions().single()
            val group = checkNotNull(first.forwards)
            waitFor { group.connections.value == 1 }
            fun terminalRows(): Int {
                var rows = 0
                instrumentation.runOnMainSync { rows = first.session.emulator!!.mRows }
                return rows
            }
            val originalRows = terminalRows()
            assertTrue(originalRows > 0)
            icon(R.string.menu_port_forward).performClick()
            text(R.string.fwd_add).performClick()
            val local = bind().use { busy ->
                val fields = compose.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog()))
                fields[0].performTextReplacement(remote.toString())
                fields[1].performTextReplacement(busy.localPort.toString())
                text(R.string.fwd_remember).performClick()
                apply()
                waitFor { compose.onAllNodesWithText(context.getString(R.string.fwd_in_use)).fetchSemanticsNodes().isNotEmpty() }
                assertTrue(group.entries.value.isEmpty())
                assertTrue(profile()!!.forwardPorts.isBlank())
                screenshot("conflict")
                assertEquals("Dialog IME must not resize the terminal", originalRows, terminalRows())
                busy.localPort
            }
            apply()
            waitFor { profile()?.forwardPorts == "$remote:$local" && group.entries.value.singleOrNull()?.localPort == local }
            request(local, ByteArray(256 * 1024) { (it % 251).toByte() })
            compose.onNodeWithText("127.0.0.1:$local").performClick()
            val next = bind().use { it.localPort }
            compose.onAllNodes(hasSetTextAction() and hasAnyAncestor(isDialog())).onLast()
                .performTextReplacement(next.toString())
            text(R.string.action_save).performClick()
            waitFor { profile()?.forwardPorts == "$remote:$next" && group.entries.value.singleOrNull()?.localPort == next }
            bind(local).close()
            request(next)
            screenshot("live")
            assertEquals(originalRows, terminalRows())
            Socket("127.0.0.1", next).use { idle ->
                idle.soTimeout = 3_000
                text(R.string.fwd_pause).performClick()
                waitFor { group.paused.value && group.entries.value.isEmpty() }
                bind(next).close()
                try { assertEquals(-1, idle.getInputStream().read()) } catch (_: SocketException) { /* reset */ }
            }
            text(R.string.fwd_resume).performClick()
            waitFor { group.entries.value.singleOrNull()?.localPort == next }
            request(next)
            compose.onAllNodesWithContentDescription(context.getString(R.string.action_more)).onLast().performClick()
            text(R.string.fwd_stop).performClick()
            waitFor { group.stopped.value.size == 1 && group.entries.value.isEmpty() }
            bind(next).close()
            screenshot("stopped")
            text(R.string.fwd_restart).performClick()
            waitFor { group.entries.value.singleOrNull()?.localPort == next }
            request(next)
            androidx.test.espresso.Espresso.pressBack()
            icon(R.string.zmx_open).performClick()
            waitFor { compose.onAllNodesWithText("terminal-1").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("terminal-1").performClick()
            waitFor { group.connections.value == 2 }
            val second = sessions().single { it.id != first.id }
            assertSame(group, second.forwards)
            icon(R.string.menu_port_forward).performClick()
            compose.onNodeWithText(context.getString(R.string.fwd_shared, 2)).assertIsDisplayed()
            screenshot("shared")
            instrumentation.runOnMainSync { vm.closeSession(first.id) }
            waitFor { group.connections.value == 1 }
            request(next)
            instrumentation.runOnMainSync { vm.closeSession(second.id) }
            bind(next).close()
            assertEquals(0, group.connections.value)
            assertTrue(group.entries.value.isEmpty())
        } finally {
            instrumentation.runOnMainSync { sessions().forEach { vm.closeSession(it.id) } }
            submit { vm.delete(host) }
            instrumentation.runOnMainSync { models.clear() }
            drafts.edit().apply {
                drafts.all.keys.filter { it.startsWith(host.id + "/") }.forEach { remove(it) }
                if (recent == null) remove("recent") else putString("recent", recent)
            }.commit()
            if (previousKey == null) known.forget(endpoint) else known.store(endpoint, previousKey)
        }
    }
}
