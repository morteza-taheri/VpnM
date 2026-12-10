package vn.unlimit.softether.engine

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ScopedDnsNetworkStateTest {
    private val backendA = ScopedDnsBackend { emptyArray<InetAddress>() }
    private val backendB = ScopedDnsBackend { emptyArray<InetAddress>() }

    @Test fun startsWithoutASelectedPhysicalNetwork() {
        val state = ScopedDnsNetworkState()
        assertNull(state.snapshot())
        assertFalse(state.isCurrent(0L))
    }

    @Test fun replacementAdvancesGenerationAndInvalidatesOldSnapshot() {
        val state = ScopedDnsNetworkState()
        val firstGeneration = state.replace(backendA)
        val first = assertNotNull(state.snapshot())

        assertEquals(firstGeneration, first.generation)
        assertSame(backendA, first.backend)
        assertTrue(state.isCurrent(firstGeneration))

        val secondGeneration = state.replace(backendB)
        val second = assertNotNull(state.snapshot())

        assertEquals(firstGeneration + 1L, secondGeneration)
        assertEquals(secondGeneration, second.generation)
        assertSame(backendB, second.backend)
        assertFalse(state.isCurrent(firstGeneration))
        assertTrue(state.isCurrent(secondGeneration))
    }

    @Test fun clearInvalidatesTheLastSnapshot() {
        val state = ScopedDnsNetworkState()
        val generation = state.replace(backendA)
        val oldSnapshot = assertNotNull(state.snapshot())

        val clearedGeneration = state.clear()

        assertEquals(generation + 1L, clearedGeneration)
        assertNull(state.snapshot())
        assertFalse(state.isCurrent(generation))
        assertFalse(state.isCurrent(clearedGeneration))
        // Existing work may still hold the immutable backend, but its result is stale.
        assertSame(backendA, oldSnapshot.backend)
    }

    @Test fun concurrentReplacementsProduceDistinctMonotonicGenerations() {
        val state = ScopedDnsNetworkState()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit<Long> { state.replace(backendA) }
            val second = pool.submit<Long> { state.replace(backendB) }
            val generations = listOf(
                first.get(5, java.util.concurrent.TimeUnit.SECONDS),
                second.get(5, java.util.concurrent.TimeUnit.SECONDS)
            ).sorted()

            assertEquals(listOf(1L, 2L), generations)
            val current = assertNotNull(state.snapshot())
            assertEquals(2L, current.generation)
            assertTrue(state.isCurrent(current.generation))
        } finally {
            pool.shutdownNow()
        }
    }
}
