/* Added for Resume Terminal, a personal Moke fork, 2026-09-30 to 2026-10-01.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.briqt.moke

import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.data.Host
import com.briqt.moke.terminal.*
import net.schmizz.sshj.SSHClient
import net.schmizz.sshj.transport.verification.HostKeyVerifier
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.security.PublicKey

/** Real SSH exec + APK assets + an isolated Linux home; fixtures never enter saved app connections. */
class ZmxSshIntegrationTest {
    @Test fun installAndLostReplyRecoverAcrossRealSshChannels() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Run scripts/test-companion-ssh.py for the isolated SSH fixture", args.containsKey("companion_fixture_port"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val hostname = args.getString("companion_fixture_host")!!
        val port = args.getString("companion_fixture_port")!!.toInt()
        val fingerprint = args.getString("companion_fixture_fingerprint")!!
        SSHClient().use { client ->
            client.connectTimeout = 10_000
            client.addHostKeyVerifier(object : HostKeyVerifier {
                override fun verify(hostname: String, port: Int, key: PublicKey): Boolean =
                    HostKeyFingerprint.of(key) == fingerprint
                override fun findExistingAlgorithms(hostname: String, port: Int): List<String> = emptyList()
            })
            client.connect(hostname, port)
            client.authPassword("fixture", args.getString("companion_fixture_password")!!)
            val transport = SshTransport(Host(host = hostname), context)
            // Supply the authenticated fixture connection; exercise the production exec implementation.
            SshTransport::class.java.getDeclaredField("ssh").apply { isAccessible = true }.set(transport, client)
            try {
                assertEquals(ZmxDiscovery.NotInstalled, Zmx.parseDiscovery(transport.exec(Zmx.DISCOVER_CMD)!!))
                val probe = context.assets.open("companion/check-host.sh").bufferedReader().use { it.readText() }
                fun checkHost() = checkNotNull(HostCheck.parse(transport.exec(HostCheck.command(probe))!!))
                val report = checkHost()
                assertTrue(report.download)
                assertTrue(report.python.first().isDigit())
                assertTrue(transport.exec("test ! -e ~/.local && echo UNTOUCHED")!!.contains("UNTOUCHED"))
                if (args.getString("companion_fixture_offline") == "1") {
                    assertTrue(transport.exec("RESUME_TEST_OFFLINE_ZMX")!!.endsWith("ready"))
                    assertFalse(checkHost().download)
                }
                val conflict = "mkdir -p ~/.local/bin && echo OTHER > ~/.local/bin/remote-work"
                transport.exec(conflict)
                assertTrue("conflict" in checkHost().issues)
                assertTrue(transport.exec("grep -qx OTHER ~/.local/bin/remote-work && rm ~/.local/bin/remote-work && echo KEPT")!!.contains("KEPT"))
                assertFalse(checkHost().blocked)
                fun assertReady() {
                    val state = Zmx.parseDiscovery(transport.exec(Zmx.DISCOVER_CMD)!!) as ZmxDiscovery.Ready
                    assertTrue(state.sessions.isEmpty())
                    assertNotNull(state.hostId)
                    assertTrue(state.exclusiveReady && state.titleTrackingReady)
                }
                val installer = context.assets.open("companion/install.sh").bufferedReader().use { it.readText() }
                val helper = context.assets.open("companion/remote-work").bufferedReader().use { it.readText() }
                val command = ZmxInstaller.command(installer, helper)
                val installed = Zmx.parseAction(transport.exec(command, ZmxInstaller.TIMEOUT_MILLIS)!!)!!
                assertTrue(installed.output, installed.ok)
                assertReady()
                // Fixture drops the result after execution, as if an SSH channel lost the reply.
                val lost = transport.exec("RESUME_TEST_DROP_REPLY=1; $command", ZmxInstaller.TIMEOUT_MILLIS)
                assertNull(lost?.let(Zmx::parseAction))
                assertReady()
                val repeated = Zmx.parseAction(transport.exec(command, ZmxInstaller.TIMEOUT_MILLIS)!!)!!
                assertTrue(repeated.output, repeated.ok)
                assertNull(transport.exec("sleep 2", 1_000))
                assertReady()
            } finally { transport.close() }
        }
    }
}
