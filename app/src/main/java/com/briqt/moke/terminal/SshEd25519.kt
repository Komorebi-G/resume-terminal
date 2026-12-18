package com.briqt.moke.terminal

import com.hierynomus.sshj.key.KeyAlgorithm
import net.schmizz.sshj.Config
import net.schmizz.sshj.common.Factory
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.signature.AbstractSignature
import net.schmizz.sshj.signature.Signature
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/** Keep SSHj's Android-compatible key parsing; Ed25519 signing uses maintained BC code. */
internal object SshEd25519 {
    private val signatures = object : Factory.Named<Signature> {
        override fun getName() = "ssh-ed25519"
        override fun create(): Signature = BouncyEd25519Signature()
    }

    @Synchronized
    fun configure(config: Config) {
        config.keyAlgorithms = config.keyAlgorithms.map { factory ->
            if (factory.name !in setOf("ssh-ed25519", "ssh-ed25519-cert-v01@openssh.com")) factory else {
                object : Factory.Named<KeyAlgorithm> {
                    override fun getName() = factory.name
                    override fun create(): KeyAlgorithm {
                        val original = factory.create()
                        return object : KeyAlgorithm by original {
                            override fun newSignature(): Signature = signatures.create()
                        }
                    }
                }
            }
        }
        // SSHj's certificate CA verifier uses a separate public registry rather
        // than Config. Replace both Ed25519 entries there as well.
        val certificateSignatures = KeyType.CertUtils.ALL_SIGNATURES
        for (index in certificateSignatures.indices) {
            if (certificateSignatures[index].name == signatures.name) certificateSignatures[index] = signatures
        }
    }
}

internal class BouncyEd25519Signature : AbstractSignature(
    java.security.Signature.getInstance("Ed25519", BouncyCastleProvider.PROVIDER_NAME), "ssh-ed25519",
) {
    private val keys = KeyFactory.getInstance("Ed25519", BouncyCastleProvider.PROVIDER_NAME)

    override fun initVerify(key: PublicKey) = super.initVerify(keys.generatePublic(X509EncodedKeySpec(key.encoded)))
    override fun initSign(key: PrivateKey) = super.initSign(keys.generatePrivate(PKCS8EncodedKeySpec(key.encoded)))
    override fun encode(signature: ByteArray) = signature
    override fun verify(signature: ByteArray): Boolean = this.signature.verify(extractSig(signature, "ssh-ed25519"))
}
