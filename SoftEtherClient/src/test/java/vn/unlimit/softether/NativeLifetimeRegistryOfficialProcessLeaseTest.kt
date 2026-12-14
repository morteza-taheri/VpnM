package vn.unlimit.softether

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NativeLifetimeRegistryOfficialProcessLeaseTest {
    @Test fun officialLeaseUsesStrictAdmissionAndSurvivesLegacyConnectingTimeout() {
        var now = 1_000L
        val registry = NativeLifetimeRegistry(logSink = {}, nowMs = { now })
        val lease = NativeLifetimeRegistryOfficialProcessLease(registry)

        assertTrue(lease.acquire())
        assertFalse(lease.acquire())
        lease.markNativeEntered()

        // The legacy CONNECTING soft bound must not reclaim a strict owner.
        now += NativeLifetimeRegistry.NATIVE_SLOT_FORCE_RELEASE_CONNECTING_AFTER_MS + 1
        assertNull(registry.tryAcquire())

        lease.markTeardownRequested()
        assertTrue(lease.confirmTeardown())
        assertFalse(lease.confirmTeardown())
        assertNotNull(registry.tryAcquire())
    }

    @Test fun officialStrictAcquisitionDoesNotReclaimAnOldLegacyOwner() {
        var now = 2_000L
        val registry = NativeLifetimeRegistry(logSink = {}, nowMs = { now })
        val legacy = assertNotNull(registry.tryAcquire())
        registry.markNativeEntered(legacy)
        now += NativeLifetimeRegistry.NATIVE_SLOT_FORCE_RELEASE_CONNECTING_AFTER_MS + 1

        val official = NativeLifetimeRegistryOfficialProcessLease(registry)
        assertFalse(official.acquire())
        // The strict attempt itself must not mutate or reclaim the legacy owner.
        assertNull(registry.tryAcquireStrict())
    }

    @Test fun leaseCanBeAcquiredAgainOnlyAfterItsOwnConfirmedTeardown() {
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
