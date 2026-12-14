package vn.unlimit.softether

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeLifetimeRegistryOfficialProcessLeaseTest {
    @Test fun officialLeaseUsesStrictAdmissionAndSurvivesLegacyConnectingTimeout() {
        var now = 1_000L
        val registry = NativeLifetimeRegistry(logSink = {}, nowMs = { now })
        val lease = NativeLifetimeRegistryOfficialProcessLease(registry)

        assertTrue(lease.acquire())
        assertFalse(lease.acquire())
        lease.markNativeEntered()

        // Legacy timeout recovery must not reclaim an official strict owner.
        now += NativeLifetimeRegistry.NATIVE_SLOT_FORCE_RELEASE_CONNECTING_AFTER_MS + 1
        assertNull(registry.tryAcquire())

        lease.markTeardownRequested()
        assertTrue(lease.confirmTeardown())
        assertFalse(lease.confirmTeardown())
        assertNotNull(registry.tryAcquire())
    }

    @Test fun strictAcquisitionDoesNotReclaimAnOldLegacyOwner() {
        var now = 2_000L
        val registry = NativeLifetimeRegistry(logSink = {}, nowMs = { now })
        val legacy = registry.tryAcquire() ?: error("Legacy lease was not granted")
        registry.markNativeEntered(legacy)
        now += NativeLifetimeRegistry.NATIVE_SLOT_FORCE_RELEASE_CONNECTING_AFTER_MS + 1

        val official = NativeLifetimeRegistryOfficialProcessLease(registry)
        assertFalse(official.acquire())
        // A strict request must not run the legacy force-release path.
        assertNull(registry.tryAcquireStrict())
    }

    @Test fun anotherOfficialOwnerCanAcquireOnlyAfterConfirmedTeardown() {
        val registry = NativeLifetimeRegistry(logSink = {})
        val first = NativeLifetimeRegistryOfficialProcessLease(registry)
        val second = NativeLifetimeRegistryOfficialProcessLease(registry)

        assertTrue(first.acquire())
        assertFalse(second.acquire())
        first.markNativeEntered()
        first.markTeardownRequested()
        assertTrue(first.confirmTeardown())
        assertTrue(second.acquire())
    }
}
