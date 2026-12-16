package vn.unlimit.softether.engine

import vn.unlimit.softether.contract.OfficialSoftEtherProcessLease

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfficialSoftEtherProcessLeaseIntegrationTest {
    private class FakeLease : OfficialSoftEtherProcessLease {
        val calls = mutableListOf<String>()
        var acquireOk = true
        var releaseOk = true
        override fun acquire(): Boolean { calls += "acquire"; return acquireOk }
        override fun markNativeEntered() { calls += "native-entered" }
        override fun markConnected() { calls += "connected" }
        override fun markTeardownRequested() { calls += "teardown" }
        override fun confirmTeardown(): Boolean { calls += "release"; return releaseOk }
    }

    private class FakeOps : OfficialSoftEtherLifecycleOperations {
        val calls = mutableListOf<String>()
        var startOk = true
        var joinOk = true
        var clearDnsOk = true
        var releaseTunOk = true
        override fun prepareNativeRuntime() = true.also { calls += "prepare-native" }
        override fun installSocketProtection() = true.also { calls += "socket-install" }
        override fun installDnsResolver() = true.also { calls += "dns-install" }
        override fun startNativeSession() = startOk.also { calls += "native-start" }
        override fun stopAndJoinNativeWorkers() = joinOk.also { calls += "native-join" }
        override fun releaseTunDescriptor() = releaseTunOk.also { calls += "tun-release" }
        override fun clearDnsResolver() = clearDnsOk.also { calls += "dns-clear" }
        override fun clearSocketProtection() = true.also { calls += "socket-clear" }
        override fun releaseNativeRuntime() = true.also { calls += "native-release" }
    }

    @Test fun leaseIsAcquiredBeforeCallbacksAndReleasedAfterJoinAndCallbackCleanup() {
        val lease = FakeLease()
        val ops = FakeOps()
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops, lease)
        assertTrue(coordinator.start())
        assertEquals(listOf("acquire", "native-entered", "connected"), lease.calls)
        assertTrue(coordinator.stop())
        assertEquals(listOf("acquire", "native-entered", "connected", "teardown", "release"), lease.calls)
        assertEquals(listOf("prepare-native", "socket-install", "dns-install", "native-start", "native-join", "tun-release", "dns-clear", "socket-clear", "native-release"), ops.calls)
    }


    @Test fun failedTunReleaseRetainsCallbacksRuntimeAndLeaseUntilRetry() {
        val lease = FakeLease()
        val ops = FakeOps().apply { releaseTunOk = false }
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops, lease)
        assertTrue(coordinator.start())
        assertFalse(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)
        assertFalse("dns-clear" in ops.calls)
        assertFalse("native-release" in ops.calls)
        assertFalse("release" in lease.calls)

        ops.releaseTunOk = true
        assertTrue(coordinator.stop())
        assertEquals(2, ops.calls.count { it == "tun-release" })
        assertEquals(listOf("prepare-native", "socket-install", "dns-install", "native-start", "native-join", "tun-release", "tun-release", "dns-clear", "socket-clear", "native-release"), ops.calls)
        assertEquals(1, lease.calls.count { it == "release" })
    }

    @Test fun failedNativeJoinRetainsLeaseAndCallbacksUntilRetry() {
        val lease = FakeLease()
        val ops = FakeOps().apply { joinOk = false }
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops, lease)
        assertTrue(coordinator.start())
        assertFalse(coordinator.stop())
        assertFalse("release" in lease.calls)
        assertFalse("dns-clear" in ops.calls)
        ops.joinOk = true
        assertTrue(coordinator.stop())
        assertEquals(1, lease.calls.count { it == "release" })
    }

    @Test fun failedLeaseReleaseKeepsCoordinatorRetainedAndCanRetry() {
        val lease = FakeLease().apply { releaseOk = false }
        val coordinator = OfficialSoftEtherLifecycleCoordinator(FakeOps(), lease)
        assertTrue(coordinator.start())
        assertFalse(coordinator.stop())
        assertEquals(OfficialSoftEtherLifecycleState.FAILED_RETAINED, coordinator.state)
        lease.releaseOk = true
        assertTrue(coordinator.stop())
        assertEquals(2, lease.calls.count { it == "release" })
    }

    @Test fun failedLeaseAcquisitionPreventsAnyCallbackOrNativeWork() {
        val lease = FakeLease().apply { acquireOk = false }
        val ops = FakeOps()
        val coordinator = OfficialSoftEtherLifecycleCoordinator(ops, lease)
        assertFalse(coordinator.start())
        assertEquals(emptyList(), ops.calls)
        assertEquals(listOf("acquire"), lease.calls)
    }
}
