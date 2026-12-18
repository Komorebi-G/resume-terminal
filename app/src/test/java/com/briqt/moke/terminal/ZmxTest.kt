/* Added for Resume Terminal, a personal Moke fork, 2026-09-30 to 2026-10-01.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package com.briqt.moke.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.net.URLEncoder
import java.util.Base64
import org.json.JSONObject

class ZmxTest {
    @Test fun loginBannersAreNotProtocolErrors() {
        val banner = "Last login: Friday\r\nCustom environment\n"
        assertEquals(ZmxDiscovery.NotInstalled, Zmx.parseDiscovery(banner + "__MOKE_ZMX__:missing\n"))
        assertEquals(ZmxActionResult(true, "installed"),
            Zmx.parseAction(banner + "__MOKE_ZMX_RC__:0\ninstalled"))
        assertEquals(ZmxDiscovery.Malformed, Zmx.parseDiscovery(banner + "__MOKE_ZMX__:ready\nbroken"))
        val result = HostCheck.parse(banner + "__RESUME_HOST_V1__|Linux|aarch64|missing|download|missing|no|python,curl")
        assertEquals(listOf("python", "curl"), result?.issues)
        assertTrue(result?.blocked == true && !result.discovery)
        assertEquals(null, HostCheck.parse("__RESUME_HOST_V1__|bad|data"))
    }

    @Test fun actualHostCheckIsReadOnlyAndIgnoresBrokenPythonPaths() {
        val home = Files.createTempDirectory("host-check").toFile()
        try {
            val probe = java.io.File("src/main/assets/companion/check-host.sh").readText()
            val process = ProcessBuilder("/bin/sh", "-c", HostCheck.command(probe)).apply {
                environment()["HOME"] = home.path
                environment()["PYTHONHOME"] = home.resolve("nonexistent").path
                environment()["PATH"] = "/usr/bin:/bin"
            }.start()
            val output = process.inputStream.bufferedReader().readText()
            assertEquals(0, process.waitFor())
            val result = checkNotNull(HostCheck.parse(output))
            assertTrue(result.python.first().isDigit())
            assertTrue(home.listFiles()!!.isEmpty())
        } finally { home.deleteRecursively() }
    }

    @Test
    fun `accepts real zmx list format and an empty host`() {
        val result = Zmx.parseDiscovery(
            "__MOKE_ZMX__:ready\n" +
                "  name=codex\tpid=56462\tclients=2\tcreated=1790701054\tcwd=file://linux-host/home/developer/projects\n"
        ) as ZmxDiscovery.Ready
        assertEquals(1, result.sessions.size)
        assertEquals("codex", result.sessions.single().name)
        assertEquals(2, result.sessions.single().clients)
        assertEquals("file://linux-host/home/developer/projects", result.sessions.single().cwd)
        assertEquals(emptyList<ZmxSession>(),
            (Zmx.parseDiscovery("__MOKE_ZMX__:ready\n") as ZmxDiscovery.Ready).sessions)
    }

    @Test
    fun `distinguishes missing binary and malformed listing`() {
        assertEquals(ZmxDiscovery.NotInstalled,
            Zmx.parseDiscovery("__MOKE_ZMX__:missing\n"))
        assertEquals(ZmxDiscovery.Malformed,
            Zmx.parseDiscovery("__MOKE_ZMX__:ready\nname=x\tpid=oops\n"))
        assertEquals(ZmxDiscovery.Failed("Permission denied"),
            Zmx.parseDiscovery("__MOKE_ZMX__:error\nPermission denied"))
    }

    @Test
    fun `action result preserves failure text`() {
        assertEquals(ZmxActionResult(false, "session not found"),
            Zmx.parseAction("__MOKE_ZMX_RC__:1\nsession not found\n"))
        assertEquals(ZmxActionResult(true, ""),
            Zmx.parseAction("__MOKE_ZMX_RC__:0\n"))
    }

    @Test
    fun `names support Chinese but reject path and control characters`() {
        assertTrue(Zmx.validName("项目 Codex"))
        assertFalse(Zmx.validName("../other"))
        assertFalse(Zmx.validName("bad\nname"))
        assertFalse(Zmx.validName(" "))
        assertFalse(Zmx.validName("--force"))
        assertFalse(Zmx.validName("."))
        assertFalse(Zmx.validName("中".repeat(22)))
        assertTrue(Zmx.validName("中".repeat(21)))
    }

    @Test fun shellPreservesNamesAndSharedSocketPath() {
        withFakeZmx { home ->
            val name = "中文 ' \$(printf unsafe)"
            val output = shell(Zmx.attachCommand(name), home)
            assertTrue(output.contains("NAME=$name"))
            assertTrue(output.contains("DIR=$home/.local/state/resume-terminal/zmx"))
            assertTrue(output.contains("DETACH=1"))
            assertTrue(output.contains("SESSION=unset"))
        }
    }

    @Test fun missingRememberedSessionDoesNotCreateAnother() {
        withFakeZmx { home ->
            val output = shell(Zmx.attachCommand("missing", existingOnly = true), home)
            assertTrue(output.contains("Saved terminal no longer exists"))
            assertTrue(output.contains("FALLBACK"))
            assertTrue(output.contains(Zmx.FALLBACK_TITLE))
            assertFalse(output.contains("NAME="))
        }
    }

    @Test fun removedCompanionFallsBackToTemporaryShell() {
        withFakeZmx { home ->
            java.io.File(home, ".local/bin/zmx").delete()
            assertTrue(shell(Zmx.attachCommand("saved", existingOnly = true), home).contains("FALLBACK"))
        }
    }

    @Test fun installedBinaryFailureIsNotReportedAsEmptyReadyHost() {
        withFakeZmx { home ->
            java.io.File(home, ".local/bin/zmx").writeText("#!/bin/sh\necho permission_denied >&2\nexit 1\n")
            assertEquals(ZmxDiscovery.Failed("permission_denied"),
                Zmx.parseDiscovery(shell(Zmx.DISCOVER_CMD, home)))
            assertTrue(shell(Zmx.attachCommand("saved", existingOnly = true), home).contains("FALLBACK"))
        }
    }

    @Test fun emptyListWarningIsNotMistakenForAParseFailure() {
        withFakeZmx { home ->
            java.io.File(home, ".local/bin/zmx").writeText("#!/bin/sh\necho 'no sessions found' >&2\nexit 0\n")
            val result = Zmx.parseDiscovery(shell(Zmx.DISCOVER_CMD, home)) as ZmxDiscovery.Ready
            assertEquals(emptyList<ZmxSession>(), result.sessions)
            assertTrue(result.exclusiveReady)
        }
    }

    @Test fun discoveryIdentityIsStableAcrossConnectionsAndSeparatesSocketDirectories() {
        withFakeZmx { first ->
            val identity = (Zmx.parseDiscovery(shell(Zmx.DISCOVER_CMD, first)) as ZmxDiscovery.Ready).hostId
            assertTrue(identity?.matches(Regex("[0-9a-f]{64}")) == true)
            assertEquals(identity,
                (Zmx.parseDiscovery(shell(Zmx.DISCOVER_CMD, first)) as ZmxDiscovery.Ready).hostId)
            withFakeZmx { second ->
                assertFalse(identity ==
                    (Zmx.parseDiscovery(shell(Zmx.DISCOVER_CMD, second)) as ZmxDiscovery.Ready).hostId)
            }
        }
    }

    @Test fun discoveryDeduplicatesNamesAndRejectsMalformedIdentity() {
        val entry = "name=work\tpid=42\tclients=1\tcreated=123\tcwd=/home/u\n"
        val identity = "a".repeat(64)
        val result = Zmx.parseDiscovery("__MOKE_ZMX__:exclusive\n__MOKE_ZMX_HOST__:$identity\n" +
            entry + entry) as ZmxDiscovery.Ready
        assertEquals(identity, result.hostId)
        assertEquals(1, result.sessions.size)
        assertEquals(ZmxDiscovery.Malformed,
            Zmx.parseDiscovery("__MOKE_ZMX__:exclusive\n__MOKE_ZMX_HOST__:broken\n" + entry))
    }

    @Test fun discoveryReadsTrackedTitlesWithoutLosingStableNames() {
        val title = "API 服务器 · 中文🙂"
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(title.toByteArray())
        val result = Zmx.parseDiscovery("__MOKE_ZMX__:exclusive\n__MOKE_ZMX_TITLES__:ready\n" +
            "name=2\tpid=42\tclients=1\tcreated=123\tcwd=/home/u\tresume_title=$encoded\n")
            as ZmxDiscovery.Ready
        assertEquals("2", result.sessions.single().name)
        assertEquals(title, result.sessions.single().title)
        assertTrue(result.titleTrackingReady)
        assertEquals(null, (Zmx.parseDiscovery("__MOKE_ZMX__:ready\n" +
            "name=2\tpid=42\tclients=0\tcreated=124\tresume_title=broken%\n")
            as ZmxDiscovery.Ready).sessions.single().title)
    }

    @Test fun titleCapabilityDoesNotRequireACompanionUpgradeToAttach() {
        withFakeZmx { home ->
            val helper = java.io.File(home, ".local/bin/remote-work")
            assertFalse((Zmx.parseDiscovery(shell(Zmx.DISCOVER_CMD, home))
                as ZmxDiscovery.Ready).titleTrackingReady)
            helper.appendText("\n# RESUME_TERMINAL_TITLE_V1\n")
            assertTrue((Zmx.parseDiscovery(shell(Zmx.DISCOVER_CMD, home))
                as ZmxDiscovery.Ready).titleTrackingReady)
            assertTrue(shell(Zmx.attachCommand("saved"), home).contains("NAME=saved"))
        }
    }

    @Test fun lockFailureEndsTheConnectionWithoutOpeningAnUnprotectedShell() {
        withFakeZmx { home ->
            java.io.File(home, ".local/bin/remote-work").writeText(
                "#!/usr/bin/env python3\n# RESUME_SINGLE_DEVICE_V1 RESUME_TERMINAL_RESET_V1\nprint('Lock failure')\nraise SystemExit(1)\n")
            val output = shell(Zmx.attachCommand("saved"), home, expectedExit = 1)
            assertTrue(output.contains("Lock failure"))
            assertFalse(output.contains(Zmx.FALLBACK_TITLE))
        }
    }

    @Test fun oldCompanionCannotBypassTheOwnerLock() {
        withFakeZmx { home ->
            java.io.File(home, ".local/bin/remote-work").delete()
            val output = shell(Zmx.attachCommand("saved"), home)
            assertTrue(output.contains("Update the Linux companion"))
            assertTrue(output.contains(Zmx.FALLBACK_TITLE))
            assertFalse(output.contains("NAME="))
        }
    }

    @Test fun companionWithoutTerminalCleanupMustBeUpdated() {
        withFakeZmx { home ->
            val helper = java.io.File(home, ".local/bin/remote-work")
            helper.writeText(helper.readText().replace("RESUME_TERMINAL_RESET_V1", "OLD_RESET_REVISION"))
            assertFalse((Zmx.parseDiscovery(shell(Zmx.DISCOVER_CMD, home))
                as ZmxDiscovery.Ready).exclusiveReady)
            val output = shell(Zmx.attachCommand("saved"), home)
            assertTrue(output.contains("Update the Linux companion"))
            assertTrue(output.contains(Zmx.FALLBACK_TITLE))
            assertFalse(output.contains("NAME="))
        }
    }

    @Test fun occupancyProtocolPreservesNamesAndRejectsMalformedMessages() {
        val occupancy = ZmxOccupancy("中文 ' 项目", "电脑 · 测试", "one-owner-token")
        val payload = JSONObject().put("name", occupancy.name)
            .put("device", occupancy.device).put("token", occupancy.token).toString()
        assertEquals(ZmxNotice.Busy(occupancy), Zmx.parseNotice(
            "__RESUME_ZMX_BUSY__" + URLEncoder.encode(payload, "UTF-8")))
        val reply = JSONObject(Zmx.takeoverReply(occupancy))
        assertEquals("takeover", reply.getString("action"))
        assertEquals(occupancy.token, reply.getString("expected"))
        assertEquals(null, Zmx.parseNotice("__RESUME_ZMX_BUSY__broken"))
        assertEquals(null, Zmx.parseNotice("regular program title"))
        assertEquals(ZmxNotice.Attached, Zmx.parseNotice("__RESUME_ZMX_ATTACHED__%7B%7D"))
        assertEquals(ZmxNotice.Attached, Zmx.parseNotice("[mosh] __RESUME_ZMX_ATTACHED__%7B%7D"))
        assertTrue((Zmx.parseDiscovery("__MOKE_ZMX__:exclusive\n") as ZmxDiscovery.Ready).exclusiveReady)
        assertFalse((Zmx.parseDiscovery("__MOKE_ZMX__:ready\n") as ZmxDiscovery.Ready).exclusiveReady)
    }

    @Test fun shellDiscoveryAndKillPreserveQuoting() {
        withFakeZmx { home ->
            val result = Zmx.parseDiscovery(shell(Zmx.DISCOVER_CMD, home)) as ZmxDiscovery.Ready
            assertEquals("saved", result.sessions.single().name)
            assertEquals(ZmxActionResult(true, "KILLED=quote'中文"),
                Zmx.parseAction(shell(Zmx.killCommand("quote'中文"), home)))
        }
    }

    private fun withFakeZmx(block: (String) -> Unit) {
        val dir = Files.createTempDirectory("resume-zmx-test").toFile()
        try {
            val bin = java.io.File(dir, ".local/bin").apply { mkdirs() }
            java.io.File(bin, "zmx").apply {
                writeText("""
                    |#!/bin/sh
                    |case "DOLLAR1" in
                    | list)
                    |   if [ "DOLLAR2" = --short ]; then echo saved
                    |   else printf 'name=saved\tpid=42\tclients=1\tcreated=123\tcwd=file:///home/u\n'; fi ;;
                    | attach) printf 'NAME=%s\nDIR=%s\nDETACH=%s\nSESSION=%s\n' "DOLLAR2" "DOLLARZMX_DIR" "DOLLARZMX_NO_DETACH_KEY" "DOLLAR{ZMX_SESSION:-unset}" ;;
                    | kill) printf 'KILLED=%s\n' "DOLLAR2" ;;
                    | version) echo 'zmx 0.8.1' ;;
                    |esac
                    |""".trimMargin().replace("DOLLAR", "$"))
                setExecutable(true)
            }
            java.io.File(bin, "test-shell").apply { writeText("#!/bin/sh\necho FALLBACK\n"); setExecutable(true) }
            java.io.File(bin, "remote-work").apply {
                writeText("""
                    |#!/usr/bin/env python3
                    |# RESUME_SINGLE_DEVICE_V1
                    |# RESUME_TERMINAL_RESET_V1
                    |import os,sys
                    |print("NAME="+sys.argv[-1])
                    |print("DIR="+os.environ["ZMX_DIR"])
                    |print("DETACH="+os.environ["ZMX_NO_DETACH_KEY"])
                    |print("SESSION="+os.environ.get("ZMX_SESSION","unset"))
                    |""".trimMargin())
                setExecutable(true)
            }
            block(dir.absolutePath)
        } finally { dir.deleteRecursively() }
    }

    private fun shell(command: String, home: String, expectedExit: Int = 0): String {
        val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).apply {
            environment()["HOME"] = home
            environment()["PATH"] = "$home/.local/bin:/usr/bin:/bin"
            environment()["SHELL"] = "$home/.local/bin/test-shell"
            environment()["ZMX_SESSION"] = "unrelated-desktop-session"
        }.start()
        val output = process.inputStream.bufferedReader().readText()
        assertEquals(output, expectedExit, process.waitFor())
        return output
    }
}
