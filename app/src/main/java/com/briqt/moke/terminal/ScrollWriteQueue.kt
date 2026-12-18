package com.briqt.moke.terminal

import java.util.concurrent.Executor

/** Keep gesture writes replaceable while preserving the order of actual keys and pastes. */
internal class ScrollWriteQueue(
    private val executor: Executor,
    private val writer: (ByteArray) -> Unit,
) {
    private class Pending(var bytes: ByteArray, val generation: Long)
    private val lock = Any()
    private var generation = 0L
    private var pending: Pending? = null

    fun write(bytes: ByteArray) = synchronized(lock) {
        // A later gesture must not merge into an earlier report across a typed key/paste.
        pending = null
        executor.execute { writer(bytes) }
    }

    fun writeScroll(bytes: ByteArray) = synchronized(lock) {
        val previous = pending
        if (previous != null) {
            previous.bytes = bytes
            return@synchronized
        }
        val report = Pending(bytes, generation)
        pending = report
        executor.execute {
            val current = synchronized(lock) {
                if (pending === report) pending = null
                report.bytes.takeIf { report.generation == generation }
            }
            if (current != null) writer(current)
        }
    }

    fun cancelPendingScroll() = synchronized(lock) {
        generation++
        pending = null
    }
}
