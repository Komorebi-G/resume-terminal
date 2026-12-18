/* Added for Resume Terminal, 2026-10-06. SPDX-License-Identifier: GPL-3.0-or-later */
package com.briqt.moke

import android.os.Build
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.data.Host
import com.briqt.moke.data.SessionPersistence
import com.briqt.moke.terminal.SshTransport
import com.briqt.moke.ui.MokeViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import net.schmizz.sshj.SSHClient
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Exercise the real session reuse/reconnect paths after editing a saved endpoint. */
class SessionReconnectTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var vm: MokeViewModel
    private val models = ViewModelStore()
    private val original = Host(id = "route-change-fixture", host = "100.64.0.10", username = "fixture",
        persistence = SessionPersistence.ZMX, zmxSessionName = "existing-work")
    private val changed = original.copy(host = "frp.example.invalid", port = 56194)

    @Before fun setUp() {
        assumeTrue("Saved connection fixtures belong on a disposable emulator", Build.MODEL.contains("sdk_gphone"))
        instrumentation.runOnMainSync {
            vm = MokeViewModel(context.applicationContext as MokeApplication)
            models.put("fixture", vm)
            scope.launch { vm.hosts.collect {} }
        }
        save(original)
    }

    @After fun tearDown() {
        if (::vm.isInitialized) instrumentation.runOnMainSync {
            vm.sessions.sessions.value.filter { it.host.id == original.id }.forEach { vm.closeSession(it.id) }
            models.clear()
        }
        scope.cancel()
    }

    private fun save(host: Host) {
        lateinit var job: kotlinx.coroutines.Job
        instrumentation.runOnMainSync { job = vm.save(host) }
        kotlinx.coroutines.runBlocking { job.join() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (vm.hosts.value.firstOrNull { it.id == host.id } != host && System.nanoTime() < deadline) Thread.sleep(20)
        assertEquals(host, vm.hosts.value.firstOrNull { it.id == host.id })
    }

    @Test fun changedEndpointDoesNotReuseTheOldPersistentConnection() {
        instrumentation.runOnMainSync {
            val old = vm.openSession(original)
            val renamed = original.copy(label = "Renamed connection", lastConnectedAt = 42)
            assertEquals("display metadata must still reuse a live session", old, vm.openSession(renamed))
            val replacement = vm.openSession(changed)
            assertNotEquals("a changed host/port requires a new transport", old, replacement)
            assertNull("the old local attachment must be released", vm.sessions.get(old))
            assertEquals(changed.host, vm.sessions.get(replacement)!!.host.host)
            assertEquals("existing-work", vm.sessions.get(replacement)!!.remoteZmxName.value)
        }
    }

    @Test fun reconnectUsesTheSavedEndpointAndKeepsTheWorkSessionAndDraft() {
        lateinit var source: com.briqt.moke.terminal.TermSession
        instrumentation.runOnMainSync {
            source = vm.sessions.get(vm.openSession(original))!!
            source.workspace.draft.value = androidx.compose.ui.text.input.TextFieldValue("未发送的草稿")
            source.setCustomTitle("我的工作终端")
        }
        save(changed)
        instrumentation.runOnMainSync {
            val restored = vm.sessions.get(vm.reconnectSession(source))!!
            assertEquals(changed.host, restored.host.host)
            assertEquals(changed.port, restored.host.port)
            assertNull(vm.sessions.get(source.id))
            assertEquals(source.remoteZmxName.value, restored.remoteZmxName.value)
            assertEquals("我的工作终端", restored.customTitle.value)
            assertEquals("我的工作终端", restored.displayTitle.value)
            assertSame(source.workspace, restored.workspace)
            assertEquals("未发送的草稿", restored.workspace.draft.value.text)
        }
    }

    @Test fun persistentPickerDoesNotReturnAnOldRoute() {
        lateinit var old: com.briqt.moke.terminal.TermSession
        instrumentation.runOnMainSync { old = vm.sessions.get(vm.openSession(original))!! }
        save(changed)
        instrumentation.runOnMainSync {
            val fresh = vm.sessions.get(vm.openSession(changed, reuseExisting = false))!!
            val selected = vm.openZmxSession(fresh, "existing-work")
            assertEquals("the picker must use the connection it was opened from", fresh.id, selected)
            assertNotEquals(old.id, selected)
        }
    }

    @Test fun closingSshInterruptsAWriterBlockedOnTheOldNetwork() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val transport = SshTransport(original, context)
        val client = object : SSHClient() {
            override fun disconnect() {
                disconnected.countDown()
                release.countDown()
            }
        }
        val output = object : OutputStream() {
            override fun write(value: Int) {
                entered.countDown()
                while (release.count > 0) {
                    try { release.await() } catch (_: InterruptedException) {}
                }
            }
        }
        SshTransport::class.java.getDeclaredField("ssh").apply { isAccessible = true }.set(transport, client)
        SshTransport::class.java.getDeclaredField("out").apply { isAccessible = true }.set(transport, output)
        try {
            transport.write(byteArrayOf(1), 0, 1)
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            transport.close()
            assertTrue("disconnect must not wait behind a blocked write", disconnected.await(2, TimeUnit.SECONDS))
            transport.close()
            transport.write(byteArrayOf(2), 0, 1)
        } finally {
            release.countDown()
            runCatching { transport.close() }
        }
    }

    @Test fun changedJumpEndpointCannotReuseTheOldRoute() {
        val jump = Host(id = "route-change-jump", host = "100.64.0.20", username = "fixture")
        save(jump)
        val target = original.copy(jumpHostId = jump.id)
        lateinit var oldId: String
        instrumentation.runOnMainSync { oldId = vm.openSession(target) }
        save(jump.copy(host = "new-jump.example.invalid", port = 2222))
        instrumentation.runOnMainSync {
            val fresh = vm.openSession(target)
            assertNotEquals(oldId, fresh)
            assertEquals("new-jump.example.invalid", vm.sessions.get(fresh)!!.jumpHost!!.host)
        }
    }
}
