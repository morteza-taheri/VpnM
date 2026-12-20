package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttemptOwnershipLedgerTest {
    @Test
    fun `old preparation cannot launch after a newer attempt becomes active`() {
        val ledger = AttemptOwnershipLedger()
        assertTrue(ledger.beginAttempt(1L))
        assertTrue(ledger.beginAttempt(2L))

        assertFalse(ledger.isActive(1L))
        assertTrue(ledger.isActive(2L))
        assertFalse(ledger.claimEngine(1L))
        assertTrue(ledger.claimEngine(2L))
    }

    @Test
    fun `late cleanup from A cannot disarm watcher B`() {
        val ledger = AttemptOwnershipLedger()
        ledger.beginAttempt(1L)
        assertTrue(ledger.armWatcher(1L))
        ledger.beginAttempt(2L)
        assertTrue(ledger.armWatcher(2L))

        assertFalse(ledger.disarmWatcher(1L))
        assertEquals(2L, ledger.snapshot().armedAttemptKey)
        assertTrue(ledger.disarmWatcher(2L))
    }

    @Test
    fun `A engine remains teardown eligible while B is active but not admitted`() {
        val ledger = AttemptOwnershipLedger()
        ledger.beginAttempt(1L)
        assertTrue(ledger.claimEngine(1L))
        ledger.beginAttempt(2L)

        assertTrue(ledger.isActive(2L))
        assertTrue(ledger.ownsEngine(1L))
        assertFalse(ledger.ownsEngine(2L))
        assertTrue(ledger.completeEngineTeardown(1L))
        assertFalse(ledger.ownsEngine(1L))
    }

    @Test
    fun `late cleanup from A cannot clear engine after B replaces it`() {
        val ledger = AttemptOwnershipLedger()
        ledger.beginAttempt(1L)
        assertTrue(ledger.claimEngine(1L))
        ledger.beginAttempt(2L)
        assertTrue(ledger.claimEngine(2L))

        assertFalse(ledger.completeEngineTeardown(1L))
        assertTrue(ledger.ownsEngine(2L))
    }

    @Test
    fun `stale invalidation cannot invalidate B`() {
        val ledger = AttemptOwnershipLedger()
        ledger.beginAttempt(1L)
        ledger.beginAttempt(2L)

        assertFalse(ledger.invalidateAttempt(1L))
        assertTrue(ledger.isActive(2L))
        assertTrue(ledger.invalidateAttempt(2L))
    }

    @Test
    fun `global stop invalidates active and watcher but preserves engine teardown target`() {
        val ledger = AttemptOwnershipLedger()
        ledger.beginAttempt(7L)
        ledger.armWatcher(7L)
        ledger.claimEngine(7L)

        val before = ledger.invalidateAllForGlobalStop()

        assertEquals(7L, before.activeAttemptKey)
        assertEquals(7L, before.armedAttemptKey)
        assertEquals(7L, before.engineAttemptKey)
        assertEquals(
            AttemptOwnershipLedger.Snapshot(null, null, 7L),
            ledger.snapshot(),
        )
    }

    @Test
    fun `watcher and engine owners can differ during replacement window`() {
        val ledger = AttemptOwnershipLedger()
        ledger.beginAttempt(10L)
        ledger.claimEngine(10L)
        ledger.beginAttempt(11L)
        ledger.armWatcher(11L)

        assertEquals(
            AttemptOwnershipLedger.Snapshot(11L, 11L, 10L),
            ledger.snapshot(),
        )
        assertTrue(ledger.ownsEngine(10L))
        assertFalse(ledger.ownsEngine(11L))
    }
}
