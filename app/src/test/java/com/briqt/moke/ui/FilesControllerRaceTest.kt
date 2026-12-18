package com.briqt.moke.ui

import com.briqt.moke.data.Host
import com.briqt.moke.terminal.sftp.RemoteEntry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FilesControllerRaceTest {
    private val host = Host(id = "files-controller-fixture", host = "fixture.invalid")

    private class Connection(private val home: String) : FilesConnection {
        var blockedPath: String? = null
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val active = AtomicInteger()
        val maximum = AtomicInteger()
        var failBlocked = false
        val checked = mutableListOf<String>()

        override fun homePath() = home
        override fun list(path: String): List<RemoteEntry> {
            val count = active.incrementAndGet()
            maximum.updateAndGet { maxOf(it, count) }
            try {
                if (path == blockedPath) {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS)) { "fixture timed out" }
                    if (failBlocked) throw IOException("old page failed")
                }
                return listOf(RemoteEntry(path.substringAfterLast('/'), path, false, false, 1, 1, "rw-------"))
            } finally { active.decrementAndGet() }
        }
        override fun canonicalize(path: String) = path
        override fun exists(path: String): Boolean { checked += path; return true }
        override fun mkdir(path: String) {}
        override fun consumeNotice(): String? = null
        override fun close() { closed.countDown() }
    }

    private fun fixture(block: suspend (CoroutineScope) -> Unit) {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            try { runBlocking { block(scope) } } finally { scope.cancel() }
        }
    }

    private suspend fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition() && System.nanoTime() < deadline) delay(5)
        assertTrue("state did not reach the expected value", condition())
    }

    @Test fun cancelledFailureCannotOverwriteANewHostPage() = fixture { scope ->
        val old = Connection("/old").apply { blockedPath = "/old"; failBlocked = true }
        val fresh = Connection("/fresh")
        val controller = FilesController(scope) { selected, _ -> if (selected == host) old else fresh }
        try {
            withContext(scope.coroutineContext) { controller.open(host, null, null) }
            assertTrue(old.entered.await(3, TimeUnit.SECONDS))
            val newHost = host.copy(id = "files-new-fixture")
            withContext(scope.coroutineContext) { controller.open(newHost, null, null) }
            waitUntil { controller.state.value.path == "/fresh" && !controller.state.value.loading }
            old.release.countDown()
            withContext(scope.coroutineContext) { delay(30) }
            assertEquals(newHost, controller.state.value.host)
            assertEquals("/fresh", controller.state.value.path)
            assertEquals("", controller.state.value.error)
            assertTrue(old.closed.await(3, TimeUnit.SECONDS))
        } finally {
            old.release.countDown()
            withContext(scope.coroutineContext) { controller.close() }
        }
    }

    @Test fun latestNavigationWaitsForTheBlockedSftpRequestAndWins() = fixture { scope ->
        val connection = Connection("/home").apply { blockedPath = "/slow" }
        val controller = FilesController(scope) { _, _ -> connection }
        try {
            withContext(scope.coroutineContext) { controller.open(host, null, null) }
            waitUntil { !controller.state.value.loading }
            withContext(scope.coroutineContext) { controller.navigate("/slow") }
            assertTrue(connection.entered.await(3, TimeUnit.SECONDS))
            withContext(scope.coroutineContext) { controller.navigate("/latest") }
            delay(20)
            assertEquals("SFTP requests must not overlap", 1, connection.maximum.get())
            connection.release.countDown()
            waitUntil { controller.state.value.path == "/latest" && !controller.state.value.loading }
            assertEquals(1, connection.maximum.get())
            assertEquals("", controller.state.value.error)
        } finally {
            connection.release.countDown()
            withContext(scope.coroutineContext) { controller.close() }
        }
    }

    @Test fun overwriteCheckUsesTheSelectedDestinationAfterNavigation() = fixture { scope ->
        val connection = Connection("/selected")
        val controller = FilesController(scope) { _, _ -> connection }
        try {
            withContext(scope.coroutineContext) { controller.open(host, null, null) }
            waitUntil { !controller.state.value.loading }
            val target = withContext(scope.coroutineContext) { controller.uploadTarget()!! }
            withContext(scope.coroutineContext) { controller.navigate("/later") }
            waitUntil { controller.state.value.path == "/later" && !controller.state.value.loading }
            val checked = scope.async { controller.existingNames(target, listOf("important.txt")) }.await()
            assertEquals(listOf("important.txt"), checked)
            assertEquals(listOf("/selected/important.txt"), connection.checked)
            assertEquals("/selected", target.directory)
        } finally { withContext(scope.coroutineContext) { controller.close() } }
    }

    @Test fun closingAControllerStillClosesTheConnectionAfterItsOwnerScopeWasCancelled() = fixture { scope ->
        val connection = Connection("/home")
        val controller = FilesController(scope) { _, _ -> connection }
        withContext(scope.coroutineContext) { controller.open(host, null, null) }
        waitUntil { !controller.state.value.loading }
        scope.cancel()
        controller.close()
        assertTrue("ViewModel destruction must release the SFTP connection", connection.closed.await(3, TimeUnit.SECONDS))
        assertNull(controller.state.value.host)
    }

    @Test fun transferTargetKeepsTheJumpUsedForItsDirectoryAndOverwriteCheck() = fixture { scope ->
        val connection = Connection("/selected")
        var savedJump = Host(id = "jump", host = "original-gateway.invalid")
        var connectedJump: Host? = null
        val controller = FilesController(scope) { _, jump -> connectedJump = jump; connection }
        try {
            withContext(scope.coroutineContext) { controller.open(host, savedJump, null) }
            waitUntil { !controller.state.value.loading }
            savedJump = savedJump.copy(host = "edited-gateway.invalid")
            val target = withContext(scope.coroutineContext) { controller.uploadTarget()!! }
            assertSame(connectedJump, target.jumpHost)
            assertSame(connectedJump, controller.jumpHostSnapshot())
            assertNotEquals(savedJump, target.jumpHost)
            assertEquals(listOf("important.txt"), scope.async {
                controller.existingNames(target, listOf("important.txt"))
            }.await())
        } finally { withContext(scope.coroutineContext) { controller.close() } }
    }
}
