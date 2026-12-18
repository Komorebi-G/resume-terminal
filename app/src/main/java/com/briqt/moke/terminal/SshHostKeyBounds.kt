package com.briqt.moke.terminal

import net.schmizz.sshj.Config
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.DisconnectReason
import net.schmizz.sshj.common.Factory
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.transport.TransportException
import net.schmizz.sshj.transport.kex.KeyExchange

/** SSHj 0.38 allocates an Ed25519 key using an unchecked peer-supplied length. */
internal fun boundSshHostKeys(config: Config) {
    config.keyExchangeFactories = config.keyExchangeFactories.map { factory ->
        object : Factory.Named<KeyExchange> {
            override fun getName() = factory.name
            override fun create(): KeyExchange {
                val original = factory.create()
                return object : KeyExchange by original {
                    override fun next(message: Message, packet: SSHPacket): Boolean {
                        if (isHostKeyReply(factory.name, message)) {
                            val copy = Buffer.PlainBuffer(packet.array().copyOfRange(packet.rpos(), packet.wpos()))
                            checkSshHostKeyBlob(copy.readBytes())
                        }
                        return original.next(message, packet)
                    }
                }
            }
        }
    }
}

internal fun isHostKeyReply(exchange: String, message: Message): Boolean =
    if (exchange.startsWith("diffie-hellman-group-exchange-")) message == Message.KEX_DH_GEX_REPLY
    else message == Message.KEXDH_31

internal fun checkSshHostKeyBlob(blob: ByteArray, certificateAllowed: Boolean = true) {
    val key = Buffer.PlainBuffer(blob)
    val type = key.readString()
    val certificate = type.endsWith("-cert-v01@openssh.com")
    if (certificate && !certificateAllowed) throw TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, "Invalid certificate signing key")
    val rawType = type.removeSuffix("-cert-v01@openssh.com")
    if (certificate) key.readBytes() // nonce
    when {
        rawType == "ssh-ed25519" -> {
            if (key.readUInt32() != 32L) throw TransportException(DisconnectReason.KEY_EXCHANGE_FAILED, "Invalid Ed25519 host key length")
            key.readRawBytes(ByteArray(32))
        }
        !certificate -> return
        rawType == "ssh-rsa" -> repeat(2) { key.readBytes() }
        rawType == "ssh-dss" -> repeat(4) { key.readBytes() }
        rawType.startsWith("ecdsa-sha2-nistp") -> { key.readString(); key.readBytes() }
        else -> return
    }
    if (certificate) {
        repeat(2) { key.readUInt32() } // serial
        key.readUInt32() // type
        key.readString() // key ID
        key.readBytes() // principals
        repeat(4) { key.readUInt32() } // validity timestamps, including UINT64_MAX
        repeat(3) { key.readBytes() } // critical options, extensions, reserved
        checkSshHostKeyBlob(key.readBytes(), certificateAllowed = false)
    }
}
