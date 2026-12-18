package com.briqt.moke.terminal.sftp

import com.briqt.moke.data.Host
import org.junit.Assert.*
import org.junit.Test

class TransferRouteTest {
    private val host = Host(id = "target", host = "original.example", username = "me", password = "old")
    private fun task(jump: Host? = null) = TransferTask(hostId = host.id, hostLabel = "target",
        routeIdentity = transferRouteIdentity(host, jump), direction = TransferDirection.UPLOAD,
        remotePath = "/chosen/file", name = "file")

    @Test fun `queued transfer stays on the destination that was confirmed`() {
        val task = task()
        assertFalse(task.matchesRoute(host.copy(host = "other.example"), null))
        assertFalse(task.matchesRoute(host.copy(port = 2222), null))
        assertFalse(task.matchesRoute(host.copy(username = "other"), null))
        assertFalse(task.matchesRoute(host.copy(useMosh = true), null))
        assertTrue(task.matchesRoute(host.copy(label = "renamed", password = "fixed", privateKeyPem = "new key"), null))
    }

    @Test fun `jump route changes are detected without persisting its credentials`() {
        val jump = Host(id = "jump", host = "gateway.example", username = "jumpuser", password = "secret")
        val task = task(jump)
        assertFalse(task.matchesRoute(host, jump.copy(host = "new-gateway.example")))
        assertFalse(task.matchesRoute(host, jump.copy(port = 2222)))
        assertFalse(task.matchesRoute(host, jump.copy(username = "other")))
        assertFalse(task.matchesRoute(host, null))
        assertTrue(task.matchesRoute(host, jump.copy(password = "fixed")))
        assertFalse(task.toJson().toString().contains("secret"))
        assertEquals(task.routeIdentity, TransferTask.fromJson(task.toJson()).routeIdentity)
    }

    @Test fun `old task records without destination identity remain usable`() {
        val legacy = task().copy(routeIdentity = "")
        assertTrue(legacy.matchesRoute(host, null))
        assertTrue(TransferTask.fromJson(legacy.toJson().apply { remove("routeIdentity") }).matchesRoute(host, null))
    }
}
