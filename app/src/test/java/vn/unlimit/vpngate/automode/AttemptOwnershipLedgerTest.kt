package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AttemptOwnershipLedgerTest {
    private val softEther = AttemptOwnershipLedger.EngineSlot.SOFTETHER
    private val sstp = AttemptOwnershipLedger.EngineSlot.SSTP
    private val openVpn = AttemptOwnershipLedger.EngineSlot.OPENVPN

    @Test
    fun `old preparation cannot launch after a newer attempt becomes active`() {
        val ledger = AttemptOwnershipLedger()
        ledger.beginAttempt(1L)
        ledger.beginAttempt(2L)

        assertFalse(ledger.isActive(1L))
        assertTrue(ledger.isActive(2L))
        assertFalse(ledger.claimEngine(openVpn, 1L))
        assertTrue(ledger.claimEngine(openVpn, 2L))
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
        assertTrue(ledger.claimEngine(softEther, 1L))
        ledger.beginAttempt(2L)

        assertTrue(ledger.isActive(2L))
        assertTrue(ledger.ownsEngine(softEther, 1L))
        assertFalse(ledger.ownsEngine(softEther, 2L))
        assertTrue(ledger.completeEngineTeardown(softEther, 1L))
        assertFalse(ledger.ownsEngine(softEther, 1L))
    }

    @Test
    fun `late cleanup from A cannot clear engine after B replaces it`() {
        val ledger = AttemptOwnershipLedger()
        ledger.beginAttempt(1L)
        assertTrue(ledger.claimEngine(openVpn, 1L))
        ledger.beginAttempt(2L)
        assertTrue(ledger.claimEngine(openVpn, 2L))

        assertFalse(ledger.completeEngineTeardown(openVpn, 1L))
        assertTrue(ledger.ownsEngine(openVpn, 2L))
    }

    @Test
    fun `different engine services can retain distinct attempt owners concurrently`() {
        val ledger = AttemptOwnershipLedger()
        ledger.beginAttempt(1L)
        assertTrue(ledger.claimEngine(softEther, 1L))
        ledger.beginAttempt(2L)
        assertTrue(ledger.claimEngine(openVpn, 2L))

        assertTrue(ledger.ownsEngine(softEther, 1L))
        assertTrue(ledger.ownsEngine(openVpn, 2L))
        assertEquals(
            mapOf(softEther to 1L, openVpn to 2L),
            ledger.snapshot().engineOwners,
        )
        assertFalse(ledger.completeEngineTeardown(softEther, 2L))
        assertTrue(ledger.ownsEngine(softEther, 1L))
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
    fun `global stop invalidates active and watcher but preserves every engine owner`() {
        val ledger = AttemptOwnershipLedger()
        ledger.beginAttempt(7L)
        ledger.armWatcher(7L)
        ledger.claimEngine(softEther, 7L)
        ledger.beginAttempt(8L)
        ledger.claimEngine(openVpn, 8L)
        ledger.armWatcher(8L)

        val before = ledger.invalidateAllForGlobalStop()

        assertEquals(8L, before.activeAttemptKey)
        assertEquals(8L, before.armedAttemptKey)
        assertEquals(mapOf(softEther to 7L, openVpn to 8L), before.engineOwners)
        assertEquals(
            AttemptOwnershipLedger.Snapshot(null, null, mapOf(softEther to 7L, openVpn to 8L)),
            ledger.snapshot(),
        )
    }

    @Test
    fun `watcher and engine owners can differ during replacement window`() {
        val ledger = AttemptOwnershipLedger()
        ledger.beginAttempt(10L)
        ledger.claimEngine(sstp, 10L)
        ledger.beginAttempt(11L)
        ledger.armWatcher(11L)

        assertEquals(
            AttemptOwnershipLedger.Snapshot(11L, 11L, mapOf(sstp to 10L)),
            ledger.snapshot(),
        )
        assertTrue(ledger.ownsEngine(sstp, 10L))
        assertFalse(ledger.ownsEngine(sstp, 11L))
    }
}
