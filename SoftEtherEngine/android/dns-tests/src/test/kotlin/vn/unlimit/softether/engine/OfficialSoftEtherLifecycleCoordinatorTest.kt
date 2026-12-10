package vn.unlimit.softether.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfficialSoftEtherLifecycleCoordinatorTest {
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
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops)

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
}
