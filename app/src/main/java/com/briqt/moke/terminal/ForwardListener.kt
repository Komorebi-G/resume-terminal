// SPDX-License-Identifier: GPL-3.0-or-later
package com.briqt.moke.terminal

import net.schmizz.sshj.connection.channel.direct.DirectConnection
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * A listener belongs to a saved host, not to an individual terminal. Each new
 * connection borrows one live SSH transport. Closing the listener also cancels
 * accepted connections, including idle HTTP clients and pending channel opens.
 */
internal class ForwardListener(
    private val socket: ServerSocket,
    private val target: String,
    private val remotePort: Int,
    private val transport: () -> ForwardCapable?,
    private val onStatus: (ForwardListener, Boolean) -> Unit,
    private val onFailure: (ForwardListener) -> Unit,
) {
    private val pipes = ConcurrentHashMap.newKeySet<Pipe>()
    val localPort: Int get() = socket.localPort

    fun listen() {
        thread(name = "forward-$remotePort", isDaemon = true) {
            try {
                while (!socket.isClosed) {
                    val pipe = Pipe(socket.accept())
                    pipes.add(pipe)
                    if (socket.isClosed) pipe.cancel()
                    else thread(name = "forward-in-$remotePort", isDaemon = true) { pipe.run() }
                }
            } catch (_: IOException) {
                if (!socket.isClosed) onFailure(this)
            }
        }
    }

    fun close() {
        runCatching { socket.close() }
        pipes.forEach { it.cancel() }
    }

    private inner class Pipe(private val local: Socket) {
        @Volatile private var channel: DirectConnection? = null

        fun run() {
            val owner = transport()
            var acquired = false
            try {
                if (local.isClosed) return
                local.tcpNoDelay = true
                val client = owner?.acquireForwardClient() ?: throw IOException("SSH disconnected")
                acquired = true
                val remote = client.newDirectConnection(target, remotePort)
                channel = remote
                if (local.isClosed) return
                onStatus(this@ForwardListener, true)
                thread(name = "forward-out-$remotePort", isDaemon = true) {
                    try {
                        copy(local.getInputStream(), remote.outputStream)
                        // A half-close may still have a response pending, e.g. HTTP.
                        remote.outputStream.close()
                    } catch (_: IOException) {
                        runCatching { remote.close() }
                    }
                }
                copy(remote.inputStream, local.getOutputStream())
            } catch (_: IOException) {
                if (channel == null && !local.isClosed) onStatus(this@ForwardListener, false)
            } finally {
                runCatching { local.close() }
                runCatching { channel?.close() }
                if (acquired) owner?.releaseForwardClient()
                pipes.remove(this)
            }
        }

        private fun copy(input: InputStream, output: OutputStream) {
            val buffer = ByteArray(32 * 1024)
            while (!local.isClosed) {
                val size = input.read(buffer)
                if (size < 0) break
                output.write(buffer, 0, size)
                output.flush()
            }
        }

        fun cancel() {
            runCatching { local.setSoLinger(true, 0) }
            runCatching { local.close() }
            // SSHJ may wait for a channel close reply. Do not block the control
            // lock or the next bind while a dead network is timing out.
            channel?.let { open ->
                thread(name = "forward-stop-$remotePort", isDaemon = true) { runCatching { open.close() } }
            }
        }
    }
}
