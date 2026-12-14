package vn.unlimit.softether.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfficialSoftEtherLifecycleCoordinatorTest {
    private class TestProcessLease : OfficialSoftEtherProcessLease {
        override fun acquire() = true
        override fun markNativeEntered() = Unit
        override fun markConnected() = Unit
        override fun markTeardownRequested() = Unit
        override fun confirmTeardown() = true
    }

    private fun createCoordinator(ops: OfficialSoftEtherLifecycleOperations) =
        OfficialSoftEtherLifecycleCoordinator(ops, TestProcessLease())

    private class FakeOperations : OfficialSoftEtherLifecycleOperations {
        val calls = mutableListOf<String>()
        var socketInstall = true
        var dnsInstall = true
        var nativeStart = true
        var nativeStopJoin = true
        var dnsClear = true
        var socketClear = true

        override fun installSocketProtection(): Boolean {
            calls += "install-socket"
            return socketInstall
        }

        override fun installDnsResolver(): Boolean {
            calls += "install-dns"
            return dnsInstall
        }

        override fun startNativeSession(): Boolean {
            calls += "start-native"
            return nativeStart
        }

        override fun stopAndJoinNativeWorkers(): Boolean {
            calls += "stop-join-native"
            return nativeStopJoin
        }

        override fun clearDnsResolver(): Boolean {
            calls += "clear-dns"
            return dnsClear
        }

        override fun clearSocketProtection(): Boolean {
            calls += "clear-socket"
            return socketClear
        }
    }

    @Test fun successfulStartAndStopUseStrictLifetimeOrder() {
        val ops = FakeOperations()
        val coordinator = createCoordinator(ops)

        assertTrue(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.RUNNING, coordinator.state)
        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertEquals(
            listOf(
                "install-socket", "install-dns", "start-native",
                "stop-join-native", "clear-dns", "clear-socket"
            ),
            ops.calls
        )
    }

    @Test fun dnsInstallFailureClearsOnlyPreviouslyInstalledSocketGate() {
        val ops = FakeOperations().apply { dnsInstall = false }
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)
        assertEquals(listOf("install-socket", "install-dns", "clear-socket"), ops.calls)
    }

    @Test fun failedNativeStartStillRequiresStopAndJoinBeforeClear() {
        val ops = FakeOperations().apply { nativeStart = false }
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)
        assertEquals(
            listOf(
                "install-socket", "install-dns", "start-native",
                "stop-join-native", "clear-dns", "clear-socket"
            ),
            ops.calls
        )
    }

    @Test fun failedStopJoinRetainsBothCallbackRegistrations() {
        val ops = FakeOperations().apply { nativeStopJoin = false }
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops)

        assertTrue(coordinator.start())
        assertFalse(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)
        assertEquals(
            listOf(
                "install-socket", "install-dns", "start-native", "stop-join-native"
            ),
            ops.calls
        )

        ops.nativeStopJoin = true
        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertEquals(
            listOf(
                "install-socket", "install-dns", "start-native",
                "stop-join-native", "stop-join-native", "clear-dns", "clear-socket"
            ),
            ops.calls
        )
    }

    @Test fun dnsClearFailureRetainsSocketGateUntilRetry() {
        val ops = FakeOperations().apply { dnsClear = false }
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops)

        assertTrue(coordinator.start())
        assertFalse(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)
        assertEquals(
            listOf(
                "install-socket", "install-dns", "start-native",
                "stop-join-native", "clear-dns"
            ),
            ops.calls
        )

        ops.dnsClear = true
        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertEquals(
            listOf(
                "install-socket", "install-dns", "start-native",
                "stop-join-native", "clear-dns", "clear-dns", "clear-socket"
            ),
            ops.calls
        )
    }

    @Test fun failedSocketClearRetainsSocketOwnershipForRetry() {
        val ops = FakeOperations().apply { socketClear = false }
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops)

        assertTrue(coordinator.start())
        assertFalse(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)

        ops.socketClear = true
        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertEquals(2, ops.calls.count { it == "clear-socket" })
    }

    @Test fun stopBeforeStartIsIdempotentAndPreventsLaterStart() {
        val ops = FakeOperations()
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops)

        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertFalse(coordinator.start())
        assertEquals(emptyList(), ops.calls)
    }

    @Test fun failedSocketClearAfterDnsInstallFailureCanBeRetried() {
        val ops = FakeOperations().apply {
            dnsInstall = false
            socketClear = false
        }
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)
        assertFalse(coordinator.start())
        assertEquals(
            listOf("install-socket", "install-dns", "clear-socket"),
            ops.calls
        )

        ops.socketClear = true
        assertTrue(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
        assertEquals(2, ops.calls.count { it == "clear-socket" })
    }

    @Test fun concurrentStopWaitsForStartAndThenStopsTheStartedSession() {
        val enteredNativeStart = java.util.concurrent.CountDownLatch(1)
        val allowNativeStartToReturn = java.util.concurrent.CountDownLatch(1)
        val ops = object : OfficialSoftEtherLifecycleOperations {
            val calls = java.util.Collections.synchronizedList(mutableListOf<String>())

            override fun installSocketProtection(): Boolean {
                calls += "install-socket"
                return true
            }
            override fun installDnsResolver(): Boolean {
                calls += "install-dns"
                return true
            }
            override fun startNativeSession(): Boolean {
                calls += "start-native-enter"
                enteredNativeStart.countDown()
                check(allowNativeStartToReturn.await(5, java.util.concurrent.TimeUnit.SECONDS))
                calls += "start-native-exit"
                return true
            }
            override fun stopAndJoinNativeWorkers(): Boolean {
                calls += "stop-join-native"
                return true
            }
            override fun clearDnsResolver(): Boolean {
                calls += "clear-dns"
                return true
            }
            override fun clearSocketProtection(): Boolean {
                calls += "clear-socket"
                return true
            }
        }
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val start = pool.submit<Boolean> { coordinator.start() }
            assertTrue(enteredNativeStart.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val stop = pool.submit<Boolean> { coordinator.stop() }

            allowNativeStartToReturn.countDown()

            assertTrue(start.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertTrue(stop.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(OfficialSoftEtherLifecycleState.STOPPED, coordinator.state)
            assertEquals(
                listOf(
                    "install-socket", "install-dns", "start-native-enter",
                    "start-native-exit", "stop-join-native", "clear-dns", "clear-socket"
                ),
                ops.calls.toList()
            )
        } finally {
            allowNativeStartToReturn.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun cleanDnsInstallFailureCanBeRetried() {
        val ops = FakeOperations().apply { dnsInstall = false }
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)

        ops.dnsInstall = true
        assertTrue(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.RUNNING, coordinator.state)
        assertEquals(
            listOf(
                "install-socket", "install-dns", "clear-socket",
                "install-socket", "install-dns", "start-native"
            ),
            ops.calls
        )
        assertTrue(coordinator.stop())
    }

    @Test fun cleanNativeStartupFailureCanBeRetried() {
        val ops = FakeOperations().apply { nativeStart = false }
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)

        ops.nativeStart = true
        assertTrue(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.RUNNING, coordinator.state)
        assertEquals(
            listOf(
                "install-socket", "install-dns", "start-native",
                "stop-join-native", "clear-dns", "clear-socket",
                "install-socket", "install-dns", "start-native"
            ),
            ops.calls
        )
        assertTrue(coordinator.stop())
    }

    @Test fun socketInstallFailureCanBeRetriedWithoutLeakingARegistration() {
        val ops = FakeOperations().apply { socketInstall = false }
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops)

        assertFalse(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED, coordinator.state)

        ops.socketInstall = true
        assertTrue(coordinator.start())
        assertEquals(OfficialSoftEtherLifecycleState.RUNNING, coordinator.state)
        assertEquals(
            listOf(
                "install-socket", "install-socket", "install-dns", "start-native"
            ),
            ops.calls
        )
        assertTrue(coordinator.stop())
    }

}
