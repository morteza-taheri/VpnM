package vn.unlimit.vpngate.automode

import org.junit.Assert.*
import org.junit.Test

class AttemptOwnershipLedgerTest {
    private val se = AttemptOwnershipLedger.EngineSlot.SOFTETHER
    private val sstp = AttemptOwnershipLedger.EngineSlot.SSTP
    private val ovpn = AttemptOwnershipLedger.EngineSlot.OPENVPN
    private val accepted = AttemptOwnershipLedger.LifecyclePhase.ACCEPTED
    private val dispatched = AttemptOwnershipLedger.LifecyclePhase.DISPATCHED
    private val tearingDown = AttemptOwnershipLedger.LifecyclePhase.TEARING_DOWN
    private val retired = AttemptOwnershipLedger.LifecyclePhase.RETIRED

    @Test fun oldPreparationCannotDispatchAfterNewAttempt() {
        val l = AttemptOwnershipLedger()
        assertTrue(l.beginAttempt(1))
        assertTrue(l.beginAttempt(2))
        assertFalse(l.dispatchEngine(ovpn, 1, "OPENVPN_UDP", "A"))
        assertTrue(l.dispatchEngine(ovpn, 2, "OPENVPN_UDP", "B"))
    }

    @Test fun attemptHighWaterMarkRejectsDelayedBegin() {
        val l = AttemptOwnershipLedger()
        assertTrue(l.beginAttempt(8))
        assertFalse(l.beginAttempt(7))
        assertFalse(l.beginAttempt(8))
        assertTrue(l.isActive(8))
    }

    @Test fun lateCleanupCannotDisarmNewWatcher() {
        val l = AttemptOwnershipLedger()
        l.beginAttempt(1); l.armWatcher(1)
        l.beginAttempt(2); l.armWatcher(2)
        assertFalse(l.disarmWatcher(1))
        assertEquals(2L, l.snapshot().armedAttemptKey)
        assertTrue(l.disarmWatcher(2))
    }

    @Test fun receiptMustMatchAttemptProtocolAndServiceToken() {
        val l = AttemptOwnershipLedger()
        l.beginAttempt(10)
        assertTrue(l.dispatchEngine(se, 10, "SOFTETHER_TCP", "owner"))
        assertFalse(l.acceptEngineReceipt(se, 10, "SOFTETHER_UDP", "owner"))
        assertFalse(l.acceptEngineReceipt(se, 10, "SOFTETHER_TCP", "wrong"))
        assertTrue(l.acceptEngineReceipt(se, 10, "SOFTETHER_TCP", "owner"))
        assertTrue(l.acceptEngineReceipt(se, 10, "SOFTETHER_TCP", "owner"))
        assertTrue(l.ownsEngine(se, 10, "owner"))
        assertEquals(accepted, l.snapshot().engineOwners.getValue(se).single().phase)
    }

    @Test fun lateReceiptFromAIsRejectedAfterBBecomesActive() {
        val l = AttemptOwnershipLedger()
        l.beginAttempt(1); l.dispatchEngine(ovpn, 1, "OPENVPN_TCP", "A")
        l.beginAttempt(2)
        assertFalse(l.acceptEngineReceipt(ovpn, 1, "OPENVPN_TCP", "A"))
        assertEquals(dispatched, l.snapshot().engineOwners.getValue(ovpn).single().phase)
    }

    @Test fun lateTeardownOfA_preservesBInSameEngineSlot() {
        val l = AttemptOwnershipLedger()
        l.beginAttempt(1)
        l.dispatchEngine(ovpn, 1, "OPENVPN_TCP", "A")
        l.acceptEngineReceipt(ovpn, 1, "OPENVPN_TCP", "A")
        l.beginAttempt(2)
        l.dispatchEngine(ovpn, 2, "OPENVPN_UDP", "B")
        l.acceptEngineReceipt(ovpn, 2, "OPENVPN_UDP", "B")

        assertTrue(l.markEngineTeardown(ovpn, 1, "A"))
        assertTrue(l.completeEngineTeardown(ovpn, 1, "A"))
        assertFalse(l.ownsEngine(ovpn, 1, "A"))
        assertTrue(l.ownsEngine(ovpn, 2, "B"))
        val records = l.snapshot().engineOwners.getValue(ovpn)
        assertEquals(setOf("A", "B"), records.map { it.serviceOwnerToken }.toSet())
        assertEquals(retired, records.first { it.serviceOwnerToken == "A" }.phase)
    }

    @Test fun lateReceiptCannotResurrectOwnerAlreadyTearingDown() {
        val l = AttemptOwnershipLedger()
        l.beginAttempt(3)
        l.dispatchEngine(sstp, 3, "MS_SSTP", "sstp")
        assertTrue(l.markEngineTeardown(sstp, 3, "sstp"))
        assertFalse(l.acceptEngineReceipt(sstp, 3, "MS_SSTP", "sstp"))
        assertEquals(tearingDown, l.snapshot().engineOwners.getValue(sstp).single().phase)
    }

    @Test fun differentEnginesRetainIndependentOwners() {
        val l = AttemptOwnershipLedger()
        l.beginAttempt(7)
        l.dispatchEngine(se, 7, "SOFTETHER_TCP", "se7")
        l.acceptEngineReceipt(se, 7, "SOFTETHER_TCP", "se7")
        l.beginAttempt(8)
        l.dispatchEngine(ovpn, 8, "OPENVPN_UDP", "ovpn8")
        l.acceptEngineReceipt(ovpn, 8, "OPENVPN_UDP", "ovpn8")
        assertTrue(l.ownsEngine(se, 7, "se7"))
        assertTrue(l.ownsEngine(ovpn, 8, "ovpn8"))
        assertFalse(l.ownsEngine(se, 8, "se7"))
    }

    @Test fun globalStopPreservesAllOwnersForScopedTeardown() {
        val l = AttemptOwnershipLedger()
        l.beginAttempt(7)
        l.dispatchEngine(se, 7, "SOFTETHER_TCP", "se7")
        l.acceptEngineReceipt(se, 7, "SOFTETHER_TCP", "se7")
        l.beginAttempt(8)
        l.dispatchEngine(ovpn, 8, "OPENVPN_UDP", "ovpn8")
        l.acceptEngineReceipt(ovpn, 8, "OPENVPN_UDP", "ovpn8")
        l.armWatcher(8)
        val before = l.invalidateAllForGlobalStop()
        assertEquals(8L, before.activeAttemptKey)
        assertEquals(8L, before.armedAttemptKey)
        assertEquals(null, l.snapshot().activeAttemptKey)
        assertEquals(null, l.snapshot().armedAttemptKey)
        assertTrue(l.ownsEngine(se, 7, "se7"))
        assertTrue(l.ownsEngine(ovpn, 8, "ovpn8"))
    }

    @Test fun duplicateAndMismatchedDispatchCannotReuseToken() {
        val l = AttemptOwnershipLedger()
        l.beginAttempt(5)
        assertTrue(l.dispatchEngine(sstp, 5, "MS_SSTP", "token"))
        assertTrue(l.dispatchEngine(sstp, 5, "MS_SSTP", "token"))
        assertFalse(l.dispatchEngine(sstp, 5, "OTHER", "token"))
        assertFalse(l.dispatchEngine(sstp, 5, "MS_SSTP", ""))
    }
    @Test fun adapterRegistersReceiptBeforeDispatchAndRequiresExactOwnerAcceptance() {
        val source = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        ).readText()
        val register = source.indexOf("context.registerReceiver(admissionReceiver")
        val dispatch = source.indexOf("withContext(Dispatchers.Main)", source.indexOf("val admissionReceipt"))
        val await = source.indexOf("checkNotNull(admissionReceipt).await()")
        val accept = source.indexOf("attemptOwnershipLedger.acceptEngineReceipt(")
        assertTrue("receiver must be registered before Main-thread dispatch", register >= 0 && dispatch > register)
        assertTrue("adapter must await a service receipt", await > dispatch)
        assertTrue("adapter must validate and accept the exact receipt", accept > await)
        assertTrue(source.contains("EXTRA_AUTO_MODE_ATTEMPT_KEY"))
        assertTrue(source.contains("EXTRA_AUTO_MODE_PROTOCOL"))
        assertTrue(source.contains("EXTRA_AUTO_MODE_SERVICE_OWNER"))
    }

    @Test fun allThreeServicesPublishAdmissionOnlyAfterOwnerCommit() {
        val softEther = java.io.File(
            "../SoftEtherClient/src/main/java/vn/unlimit/softether/SoftEtherVpnService.kt",
        ).readText()
        val sstp = java.io.File(
            "../sstpClient/src/main/java/kittoku/osc/service/SstpVpnService.kt",
        ).readText()
        val openVpn = java.io.File(
            "../vpnLib/src/main/java/de/blinkt/openvpn/core/OpenVPNService.java",
        ).readText()

        fun assertReceiptAfterAdmission(source: String, admission: String, receipt: String) {
            val admittedAt = source.indexOf(admission)
            val receiptAt = source.indexOf(receipt, admittedAt)
            assertTrue("owner admission must exist", admittedAt >= 0)
            assertTrue("receipt must be emitted after owner admission", receiptAt > admittedAt)
        }
        assertReceiptAfterAdmission(softEther, "if (!admitSessionOwner(ownerToken)", "publishAutoModeAdmission(autoModeAttemptKey")
        assertReceiptAfterAdmission(sstp, "if (!admitSessionOwner(requestedOwner)", "sendBroadcast(Intent(ACTION_AUTO_MODE_ENGINE_ADMITTED)")
        assertReceiptAfterAdmission(openVpn, "if (!admitSessionOwner(ownerToken))", "new Intent(ACTION_AUTO_MODE_ENGINE_ADMITTED)")
    }

    @Test fun adapterWiresLedgerAtWatcherArmAndAllThreeEngineDispatches() {
        val source = java.io.File(
            "src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt",
        ).readText()
        assertTrue(source.contains("attemptOwnershipLedger.beginAttempt(attemptKey)"))
        assertTrue(source.contains("private fun recordEngineDispatch("))
        assertTrue(source.contains("recordEngineDispatch(if (useTcp) AutoModeProtocol.SOFTETHER_TCP"))
        assertTrue(source.contains("recordEngineDispatch(if (useUdp) AutoModeProtocol.OPENVPN_UDP"))
        assertTrue(source.contains("recordEngineDispatch(AutoModeProtocol.MS_SSTP"))
        assertTrue(source.contains("attemptOwnershipLedger.dispatchEngine(slot, attemptKey, protocol.name, ownerToken)"))
        assertTrue(source.contains("retireUndispatchedOwner("))
    }

}
