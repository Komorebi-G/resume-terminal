package com.briqt.moke.terminal

import com.hierynomus.sshj.signature.SignatureEdDSA
import net.i2p.crypto.eddsa.KeyPairGenerator
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.KeyType
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.*
import org.junit.Test
import java.math.BigInteger
import java.security.Security

class SshEd25519Test {
    init {
        if (Security.getProvider("BC") == null) Security.addProvider(BouncyCastleProvider())
    }

    private fun encoded(signature: ByteArray) = Buffer.PlainBuffer()
        .putString("ssh-ed25519").putBytes(signature).compactData

    @Test fun `normal SSHj keys sign and verify through BC`() {
        val keys = KeyPairGenerator().generateKeyPair()
        val message = "SSH exchange or publickey authentication".toByteArray()
        val signer = BouncyEd25519Signature()
        signer.initSign(keys.private)
        signer.update(message)
        val signature = signer.sign()
        val verifier = BouncyEd25519Signature()
        verifier.initVerify(keys.public)
        verifier.update(message)
        assertTrue(verifier.verify(encoded(signature)))
        verifier.initVerify(keys.public)
        verifier.update("different message".toByteArray())
        assertFalse(verifier.verify(encoded(signature)))
    }

    @Test fun `malleable scalar accepted by old engine is refused by BC`() {
        val keys = KeyPairGenerator().generateKeyPair()
        val message = "CVE-2020-36843 regression".toByteArray()
        val signer = BouncyEd25519Signature()
        signer.initSign(keys.private)
        signer.update(message)
        val signature = signer.sign()
        val order = BigInteger.ONE.shiftLeft(252).add(BigInteger("27742317777372353535851937790883648493"))
        val scalar = BigInteger(1, signature.copyOfRange(32, 64).reversedArray()).add(order)
        val littleEndian = scalar.toByteArray().reversedArray()
        signature.fill(0, 32, 64)
        littleEndian.copyInto(signature, 32)
        val old = SignatureEdDSA.Factory().create()
        old.initVerify(keys.public)
        old.update(message)
        assertTrue("The fixture must reproduce the old library's acceptance", old.verify(encoded(signature)))
        val checked = BouncyEd25519Signature()
        checked.initVerify(keys.public)
        checked.update(message)
        assertFalse(checked.verify(encoded(signature)))
    }

    @Test fun `both handshake auth and certificate CA factories use BC`() {
        val config = DefaultConfig()
        SshEd25519.configure(config)
        val edKeys = config.keyAlgorithms.filter { it.name.startsWith("ssh-ed25519") }
        assertEquals(2, edKeys.size)
        assertTrue(edKeys.all { it.create().newSignature() is BouncyEd25519Signature })
        val certificateSignatures = KeyType.CertUtils.ALL_SIGNATURES.filter { it.name == "ssh-ed25519" }
        assertEquals(2, certificateSignatures.size)
        assertTrue(certificateSignatures.all { it.create() is BouncyEd25519Signature })
    }
}
