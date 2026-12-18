/* Added for Resume Terminal, 2026-10-06. SPDX-License-Identifier: GPL-3.0-or-later */
package com.briqt.moke.data

import org.junit.Assert.*
import org.junit.Test

class HostConnectionTest {
    private val saved = Host(id = "host", host = "100.64.0.10", username = "fixture")

    @Test fun `connection names and last selected terminals do not replace a transport`() {
        assertTrue(saved.hasSameConnectionAs(saved.copy(label = "Phone", group = "Work", lastConnectedAt = 123,
            zmxSessionName = "work", tmuxSessionName = "other", forwardPorts = "8080:18080", confirmPorts = true)))
    }

    @Test fun `editing an endpoint or transport settings replaces a transport`() {
        listOf(saved.copy(host = "frp.example.invalid"), saved.copy(port = 56194),
            saved.copy(username = "another"), saved.copy(password = "changed"),
            saved.copy(authType = AuthType.KEY), saved.copy(privateKeyPem = "changed"),
            saved.copy(passphrase = "changed"), saved.copy(useMosh = true), saved.copy(jumpHostId = "jump"),
            saved.copy(startupCommand = "sh"), saved.copy(loginCommand = "echo hello"),
            saved.copy(persistence = SessionPersistence.ZMX),
            saved.copy(id = "another saved connection")).forEach {
            assertFalse(saved.hasSameConnectionAs(it))
        }
    }
}
