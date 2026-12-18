package com.briqt.moke

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.briqt.moke.data.Host
import com.briqt.moke.data.HostStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

/** Exercise concurrent encrypted DataStore writes with disposable host records. */
class HostStoreMutationTest {
    @Test fun concurrentHostChangesKeepOtherEntriesAndMetadata() = runBlocking {
        assumeTrue("DataStore fixtures belong on the dedicated emulator", Build.MODEL.contains("sdk_gphone"))
        val store = HostStore(InstrumentationRegistry.getInstrumentation().targetContext)
        val prefix = "store-review-${UUID.randomUUID()}"
        val first = Host(id = "$prefix-first", host = "first.invalid")
        val second = Host(id = "$prefix-second", host = "second.invalid")
        val added = Host(id = "$prefix-added", host = "added.invalid")
        try {
            coroutineScope {
                listOf(first, second).map { host -> async(Dispatchers.IO) { assertTrue(store.upsert(host)) } }.awaitAll()
            }
            assertTrue(store.hosts.first().map { it.id }.containsAll(listOf(first.id, second.id)))
            coroutineScope {
                listOf(
                    async(Dispatchers.IO) { assertTrue(store.update(first.id) { it.copy(lastConnectedAt = 42) }) },
                    async(Dispatchers.IO) { assertTrue(store.delete(second)) },
                    async(Dispatchers.IO) { assertTrue(store.upsert(added)) },
                ).awaitAll()
            }
            // Reordering a stale UI snapshot must preserve newer entries and their edited metadata.
            assertTrue(store.reorder(listOf(second.id, first.id)))
            val stored = store.hosts.first()
            assertEquals(42L, stored.first { it.id == first.id }.lastConnectedAt)
            assertTrue(stored.any { it.id == added.id })
            assertFalse(stored.any { it.id == second.id })
        } finally { listOf(first, second, added).forEach { store.delete(it) } }
    }
}
