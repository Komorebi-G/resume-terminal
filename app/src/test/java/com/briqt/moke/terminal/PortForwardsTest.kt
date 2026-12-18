package com.briqt.moke.terminal

import com.briqt.moke.data.Host
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.net.ServerSocket

class PortForwardsTest {

    private fun availablePort(): Int = loopbackSocket().use { it.localPort }

    private fun loopbackSocket(): ServerSocket = ServerSocket().apply {
        bind(InetSocketAddress("127.0.0.1", 0))
    }

    @Test
    fun `automatic forwarding uses remote port and reuses it after reconnect`() {
        val remotePort = availablePort()
        repeat(2) {
            PortForwards.bindLocalSocket(remotePort).use { socket ->
                assertEquals(remotePort, socket.localPort)
                assertEquals("127.0.0.1", socket.inetAddress.hostAddress)
            }
        }
    }

    @Test
    fun `occupied remote port falls back and becomes preferred again when free`() {
        val remotePort = loopbackSocket().use { occupied ->
            PortForwards.bindLocalSocket(occupied.localPort).use { socket ->
                assertNotEquals(occupied.localPort, socket.localPort)
                assertTrue(socket.localPort > 0)
                assertEquals("127.0.0.1", socket.inetAddress.hostAddress)
            }
            occupied.localPort
        }
        PortForwards.bindLocalSocket(remotePort).use { socket ->
            assertEquals(remotePort, socket.localPort)
        }
    }

    @Test
    fun `explicit local port takes priority over remote port`() {
        loopbackSocket().use { remote ->
            val localPort = availablePort()
            PortForwards.bindLocalSocket(remote.localPort, localPort).use { socket ->
                assertEquals(localPort, socket.localPort)
            }
        }
    }

    @Test
    fun `explicit conflict never silently changes destination`() {
        loopbackSocket().use { occupied ->
            org.junit.Assert.assertThrows(java.io.IOException::class.java) {
                PortForwards.bindLocalSocket(availablePort(), occupied.localPort)
            }
        }
    }

    @Test
    fun `mappings preserve order and reject conflicts or invalid numbers`() {
        val parsed = PortForwards.parseRules("8080:18080，3000 3000 8080:18080 9090：19090")
        assertEquals("8080:18080, 3000, 9090:19090", parsed.items.joinToString(", "))
        assertTrue(parsed.invalid.isEmpty())
        val invalid = PortForwards.parseRules("80:8000 81:8000 80:8001 1: 2:-3 0 80:2:3 65536")
        assertEquals(listOf("81:8000", "80:8001", "1:", "2:-3", "0", "80:2:3", "65536"), invalid.invalid)
        assertEquals(listOf("80:8000"), PortForwards.parsePorts("80:8000").invalid)
    }

    private fun owner() = object : ForwardCapable {
        override fun acquireForwardClient() = null
        override fun releaseForwardClient() {}
    }

    @Test
    fun `two terminals share one listener and an unsuccessful edit preserves it`() {
        val a = owner()
        val b = owner()
        val port = availablePort()
        val group = PortForwards(Host(discoverPorts = false, forwardPorts = "8080:$port"))
        try {
            group.connect(a) { null }
            group.connect(b) { null }
            assertEquals(port, group.entries.value.single().localPort)
            assertEquals(2, group.connections.value)
            loopbackSocket().use { conflict ->
                val change = group.add(PortForwards.Rule(8080, conflict.localPort))
                assertEquals(PortForwards.Issue.IN_USE, change.issue)
                assertEquals(port, group.start(8080))
            }
            group.stop(8080)
            PortForwards.bindLocalSocket(8080, port).close()
            group.restart(group.stopped.value.single())
            group.pause()
            PortForwards.bindLocalSocket(8080, port).close()
            group.resume()
            group.disconnect(a)
            assertEquals(port, group.entries.value.single().localPort)
            group.disconnect(b)
            assertTrue(group.entries.value.isEmpty())
            PortForwards.bindLocalSocket(8080, port).close()
        } finally {
            group.disconnect(a)
            group.disconnect(b)
        }
    }

    @Test
    fun `a newly saved rule overrides a temporary stop and can revert a failed address`() {
        val transport = owner()
        val group = PortForwards(Host(discoverPorts = false))
        val working = PortForwards.Rule(8080, availablePort())
        try {
            group.connect(transport) { null }
            group.add(working)
            group.stop(working.remote)
            val saved = group.settings.value.withRule(working, true)
            group.configure(saved)
            assertEquals(working.local, group.entries.value.single().localPort)
            assertTrue(group.stopped.value.isEmpty())
            loopbackSocket().use { busy ->
                group.configure(saved.withRule(working.copy(local = busy.localPort), true))
                assertEquals(PortForwards.Issue.IN_USE, group.entries.value.single().issue)
                assertEquals(working.local, group.entries.value.single().localPort)
                assertNull(group.add(working).issue)
                group.configure(saved)
                assertNull(group.entries.value.single().issue)
            }
        } finally { group.disconnect(transport) }
    }

    @Test
    fun `paused or stale discovery cannot reclaim a released port`() {
        val transport = owner()
        val acquired = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(1)
        val port = availablePort()
        val group = PortForwards(Host(discoverPorts = true))
        try {
            group.connect(transport) {
                acquired.countDown()
                release.await(3, java.util.concurrent.TimeUnit.SECONDS)
                finished.countDown()
                listOf(PortDiscovery.Service(port, "127.0.0.1", "fixture", true))
            }
            assertTrue(acquired.await(3, java.util.concurrent.TimeUnit.SECONDS))
            group.pause()
            release.countDown()
            assertTrue(finished.await(3, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(group.entries.value.isEmpty())
            PortForwards.bindLocalSocket(port, port).close()
        } finally {
            release.countDown()
            group.disconnect(transport)
        }
    }

    @Test
    fun `parse ports - separators, dedupe, order`() {
        val p = PortForwards.parsePorts("5173, 8080  3000，5173\n9229")
        assertEquals(listOf(5173, 8080, 3000, 9229), p.ports)
        assertEquals(emptyList<String>(), p.invalid)
    }

    @Test
    fun `parse ports - invalid tokens are reported, not dropped silently`() {
        val p = PortForwards.parsePorts("5173, abc, 0, 70000, 8080")
        assertEquals(listOf(5173, 8080), p.ports)
        assertEquals(listOf("abc", "0", "70000"), p.invalid)
        assertEquals(PortForwards.Parsed(emptyList(), emptyList()), PortForwards.parsePorts("  "))
    }

    @Test
    fun `remote port of local links`() {
        assertEquals(5173, PortForwards.remotePortOf("http://localhost:5173/"))
        assertEquals(8080, PortForwards.remotePortOf("http://127.0.0.1:8080/api?x=1"))
        assertEquals(3000, PortForwards.remotePortOf("http://0.0.0.0:3000"))
        assertEquals(8000, PortForwards.remotePortOf("http://[::1]:8000/"))
        assertEquals(80, PortForwards.remotePortOf("http://localhost/"))
        assertEquals(443, PortForwards.remotePortOf("https://localhost/"))
        assertNull(PortForwards.remotePortOf("https://example.com:8080/"))
        for (port in listOf("0", "65536", "+80", "-1", "bad", "80@other")) {
            assertNull(PortForwards.remotePortOf("http://localhost:$port/"))
            assertNull(PortForwards.remotePortOf("https://[::1]:$port/"))
        }
    }

    @Test
    fun `rewrite keeps scheme, path, query and fragment`() {
        assertEquals("http://127.0.0.1:41234/app?x=1#top", PortForwards.rewriteToLocal("http://localhost:5173/app?x=1#top", 41234))
        assertEquals("http://127.0.0.1:41234", PortForwards.rewriteToLocal("http://localhost:5173", 41234))
        assertEquals("http://127.0.0.1:41234/", PortForwards.rewriteToLocal("http://[::1]:8000/", 41234))
        assertEquals("https://127.0.0.1:41234/?q", PortForwards.rewriteToLocal("https://127.0.0.1:8443/?q", 41234))
    }

    @Test
    fun `host forwardPorts survives json round trip and defaults to empty for old data`() {
        val h = Host(host = "a", username = "u", forwardPorts = "5173, 8080:18080", confirmPorts = true, discoverPorts = false, ignoredPorts = "3000")
        assertEquals("5173, 8080:18080", Host.fromJson(h.toJson()).forwardPorts)
        assertTrue(Host.fromJson(h.toJson()).confirmPorts)
        assertEquals(false, Host.fromJson(h.toJson()).discoverPorts)
        assertEquals("3000", Host.fromJson(h.toJson()).ignoredPorts)
        val old = JSONObject().put("id", "x").put("host", "a").put("username", "u")
        assertEquals("", Host.fromJson(old).forwardPorts)
        assertTrue(Host.fromJson(old).discoverPorts)
    }

    @Test
    fun `discovery distinguishes unavailable from an empty successful scan and retains IPv6 targets`() {
        assertNull(PortDiscovery.parse("python3: not found"))
        assertNull(PortDiscovery.parse("{\"error\":\"proc unavailable\"}"))
        assertEquals(emptyList<PortDiscovery.Service>(), PortDiscovery.parse("{\"ports\":[]}"))
        assertEquals(listOf(PortDiscovery.Service(8080, "::1", "node", true)), PortDiscovery.parse(
            "{\"ports\":[{\"port\":8080,\"host\":\"::1\",\"process\":\"node\",\"automatic\":true}]}"))
    }
}
