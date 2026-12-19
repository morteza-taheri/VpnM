package vn.unlimit.softether.engine

import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NetworkScopedDnsResolverTest {
    private val generation = AtomicLong(7)
    private fun resolver(backend: ScopedDnsBackend, workers: Int = 2, queue: Int = 8) =
        NetworkScopedDnsResolver(
            snapshotProvider = { ScopedDnsSnapshot(generation.get(), backend) },
            isGenerationCurrent = { it == generation.get() },
            timeoutMs = 500,
            workerCount = workers,
            queueCapacity = queue
        )

    @Test fun mapsIpv4AndIpv6AndDeduplicates() {
        val v4 = InetAddress.getByName("192.0.2.10")
        val v6 = InetAddress.getByName("2001:db8::10")
        val r = resolver(ScopedDnsBackend { arrayOf(v4, v6, v4) })
        try {
            val result = r.resolve("example.test")
            assertNotNull(result); assertEquals(2, result.size)
            assertContentEquals(v4.address, result[0]); assertContentEquals(v6.address, result[1])
        } finally { r.close() }
    }

    @Test fun emptyAndBackendFailureFailClosed() {
        val empty = resolver(ScopedDnsBackend { emptyArray() })
        val throwing = resolver(ScopedDnsBackend { throw IllegalStateException("resolver failure") })
        try { assertNull(empty.resolve("empty.test")); assertNull(throwing.resolve("failure.test")) }
        finally { empty.close(); throwing.close() }
    }

    @Test fun invalidInputAndReverseLookupFailClosed() {
        val r = resolver(ScopedDnsBackend { error("must not run") })
        try {
            assertNull(r.resolve("")); assertNull(r.resolve("bad host"))
            assertNull(r.resolve("x".repeat(254)))
            assertNull(r.resolveReverse(byteArrayOf(1, 2, 3, 4)))
        } finally { r.close() }
    }

    @Test fun timeoutReturnsPromptlyAndResolverRemainsUsable() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val r = resolver(ScopedDnsBackend {
            entered.countDown()
            while (release.count > 0) { try { release.await(20, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { } }
            arrayOf(InetAddress.getByName("192.0.2.20"))
        })
        try {
            assertNull(r.resolve("slow.test", 50)); assertTrue(entered.await(1, TimeUnit.SECONDS))
            release.countDown()
            Thread.sleep(100)
            assertNotNull(r.resolve("healthy.test"))
        } finally { release.countDown(); r.close() }
    }

    @Test fun networkChangeDuringLookupDiscardsResult() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val r = resolver(ScopedDnsBackend {
            entered.countDown(); release.await(1, TimeUnit.SECONDS)
            arrayOf(InetAddress.getByName("192.0.2.30"))
        })
        try {
            val result = arrayOfNulls<Array<ByteArray>>(1)
            val t = Thread { result[0] = r.resolve("switch.test", 1_000) }
            t.start(); assertTrue(entered.await(1, TimeUnit.SECONDS))
            generation.incrementAndGet(); release.countDown(); t.join(1_500)
            assertNull(result[0])
        } finally { release.countDown(); r.close() }
    }

    @Test fun resolverUsingNetworkStateRejectsLateResultAfterPhysicalNetworkHandover() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val state = ScopedDnsNetworkState()
        state.replace(ScopedDnsBackend {
            entered.countDown()
            release.await(1, TimeUnit.SECONDS)
            arrayOf(InetAddress.getByName("192.0.2.60"))
        })
        val r = NetworkScopedDnsResolver(state, timeoutMs = 1_000)
        try {
            val result = arrayOfNulls<Array<ByteArray>>(1)
            val worker = Thread { result[0] = r.resolve("handover.test") }
            worker.start()
            assertTrue(entered.await(1, TimeUnit.SECONDS))

            state.replace(ScopedDnsBackend {
                arrayOf(InetAddress.getByName("192.0.2.61"))
            })
            release.countDown()
            worker.join(1_500)

            assertNull(result[0])
            val fresh = r.resolve("fresh.test")
            assertNotNull(fresh)
            assertContentEquals(
                InetAddress.getByName("192.0.2.61").address,
                fresh.single()
            )
        } finally {
            release.countDown()
            r.close()
        }
    }

    @Test fun closeRejectsFutureRequests() {
        val r = resolver(ScopedDnsBackend { arrayOf(InetAddress.getByName("192.0.2.40")) })
        r.close(); assertNull(r.resolve("closed.test"))
    }

    @Test fun queueSaturationRejectsExcessWork() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val r = resolver(ScopedDnsBackend {
            entered.countDown(); release.await(2, TimeUnit.SECONDS)
            arrayOf(InetAddress.getByName("192.0.2.50"))
        }, workers = 1, queue = 1)
        try {
            val t1 = Thread { r.resolve("one.test", 1_500) }; t1.start()
            assertTrue(entered.await(1, TimeUnit.SECONDS))
            val t2 = Thread { r.resolve("two.test", 1_500) }; t2.start()
            Thread.sleep(50); assertNull(r.resolve("three.test", 100))
            release.countDown(); t1.join(1_500); t2.join(1_500)
        } finally { release.countDown(); r.close() }
    }

    @Test fun hostOverrideRedirectsOnlyTheConfiguredTlsHostname() {
        val delegateCalls = AtomicInteger()
        val delegate = ScopedDnsBackend {
            delegateCalls.incrementAndGet()
            arrayOf(InetAddress.getByName("198.51.100.9"))
        }
        val override = ScopedDnsHostOverride(
            hostname = "vpn.example.net",
            address = byteArrayOf(192.toByte(), 0, 2, 77)
        )
        val wrapped = delegate.withHostOverride(override)

        val overridden = wrapped.resolve("VPN.EXAMPLE.NET.")
        assertNotNull(overridden)
        assertContentEquals(byteArrayOf(192.toByte(), 0, 2, 77), overridden.single().address)
        assertEquals(0, delegateCalls.get())

        val passthrough = wrapped.resolve("other.example.net")
        assertNotNull(passthrough)
        assertContentEquals(byteArrayOf(198.toByte(), 51.toByte(), 100.toByte(), 9), passthrough.single().address)
        assertEquals(1, delegateCalls.get())
    }

    @Test fun nullHostOverrideLeavesBackendUnchanged() {
        val delegate = ScopedDnsBackend { arrayOf(InetAddress.getByName("192.0.2.90")) }
        val wrapped = delegate.withHostOverride(null)
        val result = wrapped.resolve("unchanged.example")
        assertNotNull(result)
        assertContentEquals(byteArrayOf(192.toByte(), 0, 2, 90), result.single().address)
    }

    @Test fun hostOverrideRejectsMalformedInputs() {
        assertFailsWith<IllegalArgumentException> {
            ScopedDnsHostOverride(" ", byteArrayOf(192.toByte(), 0, 2, 1))
        }
        assertFailsWith<IllegalArgumentException> {
            ScopedDnsHostOverride("vpn.example.net", byteArrayOf(192.toByte(), 0, 2))
        }
    }
}
