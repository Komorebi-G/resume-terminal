package com.briqt.moke.terminal

import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Test

class ScrollWriteQueueTest {
    private class BlockedWriter : Executor {
        val actions = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { actions.addLast(command) }
        fun drain() { while (actions.isNotEmpty()) actions.removeFirst().run() }
    }

    @Test fun `slow writer retains one latest gesture batch instead of a backlog`() {
        val blocked = BlockedWriter()
        val sent = mutableListOf<String>()
        val queue = ScrollWriteQueue(blocked) { sent += it.decodeToString() }
        repeat(1_000) { queue.writeScroll("wheel-$it".encodeToByteArray()) }
        assertEquals(1, blocked.actions.size)
        blocked.drain()
        assertEquals(listOf("wheel-999"), sent)
    }

    @Test fun `typed and pasted input form ordering barriers between gesture batches`() {
        val blocked = BlockedWriter()
        val sent = mutableListOf<String>()
        val queue = ScrollWriteQueue(blocked) { sent += it.decodeToString() }
        queue.writeScroll("wheel-before".encodeToByteArray())
        queue.write("a".encodeToByteArray())
        queue.write("中文 paste".encodeToByteArray())
        queue.writeScroll("wheel-after".encodeToByteArray())
        queue.writeScroll("wheel-latest".encodeToByteArray())
        blocked.drain()
        assertEquals(listOf("wheel-before", "a", "中文 paste", "wheel-latest"), sent)
    }

    @Test fun `stopping cancels queued reports without dropping keys pastes or a new gesture`() {
        val blocked = BlockedWriter()
        val sent = mutableListOf<String>()
        val queue = ScrollWriteQueue(blocked) { sent += it.decodeToString() }
        queue.writeScroll("old-wheel".encodeToByteArray())
        queue.write("typed".encodeToByteArray())
        queue.writeScroll("old-arrow".encodeToByteArray())
        queue.write("paste🙂".encodeToByteArray())
        queue.cancelPendingScroll()
        queue.writeScroll("new-gesture".encodeToByteArray())
        blocked.drain()
        assertEquals(listOf("typed", "paste🙂", "new-gesture"), sent)
    }
}
