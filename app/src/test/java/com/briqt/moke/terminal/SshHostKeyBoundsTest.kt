package com.briqt.moke.terminal

import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.Message
import org.junit.Assert.*
import org.junit.Test

class SshHostKeyBoundsTest {
    private fun key(length: Long, bytes: Int = 32) = Buffer.PlainBuffer()
        .putString("ssh-ed25519").putUInt32(length).putRawBytes(ByteArray(bytes)).compactData

    @Test fun `ordinary 32 byte keys survive and invalid declared sizes fail before allocation`() {
        checkSshHostKeyBlob(key(32))
        for (length in listOf(0L, 31L, 33L, 0x7fffffffL, 0xffffffffL)) {
            assertTrue("length=$length", runCatching { checkSshHostKeyBlob(key(length)) }.isFailure)
        }
        assertTrue(runCatching { checkSshHostKeyBlob(key(32, bytes = 1)) }.isFailure)
    }

    @Test fun `all exchange families validate only their actual reply containing a host key`() {
        for (name in listOf("curve25519-sha256", "ecdh-sha2-nistp256", "diffie-hellman-group14-sha256")) {
            assertTrue(isHostKeyReply(name, Message.KEXDH_31))
            assertFalse(isHostKeyReply(name, Message.KEXINIT))
        }
        for (name in listOf("diffie-hellman-group-exchange-sha1", "diffie-hellman-group-exchange-sha256")) {
            assertFalse(isHostKeyReply(name, Message.KEXDH_31))
            assertTrue(isHostKeyReply(name, Message.KEX_DH_GEX_REPLY))
        }
    }

    @Test fun `certificate embedded Ed25519 signer gets the same size check`() {
        fun certificate(signer: ByteArray) = Buffer.PlainBuffer()
            .putString("ssh-rsa-cert-v01@openssh.com").putBytes(byteArrayOf())
            .putBytes(byteArrayOf(1)).putBytes(byteArrayOf(1))
            .putUInt64(0).putUInt32(2).putString("id").putBytes(byteArrayOf())
            .putUInt64(0).putUInt64(100)
            .putBytes(byteArrayOf()).putBytes(byteArrayOf()).putBytes(byteArrayOf())
            .putBytes(signer).putBytes(byteArrayOf()).compactData
        checkSshHostKeyBlob(certificate(key(32)))
        assertTrue(runCatching { checkSshHostKeyBlob(certificate(key(0x7fffffffL))) }.isFailure)
    }
}
