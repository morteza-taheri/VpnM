package vn.unlimit.softether

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression coverage for fail-closed native-slot ownership.
 *
 * These tests intentionally replace the former timeout-recovery expectations.
 * Elapsed time and repeated teardown requests are diagnostic only; they never
 * prove that a blocking JNI operation returned. Only confirmed teardown may
 * reopen process-wide admission.
 */
class NativeSlotRecoveryTest {

    private class FakeClock(var now: Long)

    private fun registry(clock: FakeClock) =
        NativeLifetimeRegistry(nowMs = { clock.now })

    private fun NativeLifetimeRegistry.acquire(): NativeLifetimeRegistry.Lease {
        val lease = tryAcquire()
        assertTrue("expected native slot acquisition: ${describe()}", lease != null)
        return requireNotNull(lease)
    }

    @Test
    fun aConfirmedTeardownStillReleasesImmediately() {
        val clock = FakeClock(1_000_000L)
        val registry = registry(clock)
        val first = registry.acquire()

        registry.markNativeEntered(first)
        registry.markConnected(first)
        registry.markTeardownRequested(first)

        assertTrue(registry.confirmTeardown(first))
        assertTrue(registry.isAdmissible())

        val second = registry.acquire()
        assertNotEquals(first.attemptId, second.attemptId)
    }

    @Test
    fun aHolderRemainsExclusivePastTheFormerNinetySecondBound() {
        val clock = FakeClock(1_000_000L)
        val registry = registry(clock)
        val stuck = registry.acquire()

        registry.markNativeEntered(stuck)
        registry.markTeardownRequested(stuck)
        registry.markDeadlineExpired(stuck)
        clock.now += 90_000L

        assertEquals(90_000L, registry.teardownHeldMs())
        assertNull("the old force-release deadline must not grant a replacement", registry.tryAcquire())
        assertFalse(registry.isAdmissible())
        assertTrue(registry.isHeldBy(stuck))
        assertTrue(registry.isBlocked())
    }

    @Test
    fun repeatedTeardownRequestsNeverReleaseOrReplaceTheOwner() {
        val clock = FakeClock(1_000_000L)
        val registry = registry(clock)
        val stuck = registry.acquire()

        registry.markNativeEntered(stuck)
        registry.markTeardownRequested(stuck)

        repeat(5) { index ->
            clock.now += 20_000L
            registry.markTeardownRequested(stuck)
            registry.markDeadlineExpired(stuck)

            assertEquals((index + 1) * 20_000L, registry.teardownHeldMs())
            assertNull("retry $index must not force-release native ownership", registry.tryAcquire())
            assertTrue(registry.isHeldBy(stuck))
        }
    }

    @Test
    fun staleLeaseCannotReleaseANewerAttemptAfterConfirmedTeardown() {
        val clock = FakeClock(1_000_000L)
        val registry = registry(clock)
        val old = registry.acquire()

        registry.markNativeEntered(old)
        registry.markTeardownRequested(old)
        assertTrue(registry.confirmTeardown(old))

        val fresh = registry.acquire()
        registry.markTeardownRequested(old)
        registry.markDeadlineExpired(old)

        clock.now += 7 * 24 * 60 * 60 * 1_000L
        assertNull(registry.tryAcquire())
        assertTrue(registry.isHeldBy(fresh))
        assertEquals(NativeLifetimeRegistry.Phase.RESERVED, registry.activePhase())
        assertFalse(registry.isAdmissible())
    }

    @Test
    fun onlyConfirmedTeardownReopensAdmissionAfterAnExpiredDeadline() {
        val clock = FakeClock(10_000L)
        val registry = registry(clock)
        val old = registry.acquire()

        registry.markNativeEntered(old)
        registry.markTeardownRequested(old)
        registry.markDeadlineExpired(old)
        clock.now += 3_600_000L

        assertNull(registry.tryAcquire())
        assertTrue(registry.confirmTeardown(old))

        val fresh = registry.acquire()
        assertNotEquals(old.attemptId, fresh.attemptId)
        assertTrue(registry.isHeldBy(fresh))
        assertFalse(registry.isBlocked())
    }
}
