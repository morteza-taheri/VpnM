package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.unlimit.vpngate.history.HistoryFailureReason

class TunnelLossPolicyTest {

    @Test
    fun allCurrentlyArmedLossSourcesAreAmbiguousAndDoNotQuarantine() {
        val reasons = listOf(
            HistoryFailureReason.LOST_EXTERNAL,
            HistoryFailureReason.LOST_PASSIVE,
            HistoryFailureReason.LOST_SILENT,
            HistoryFailureReason.UNKNOWN,
        )

        reasons.forEach { reason ->
            assertTrue("$reason must be treated as ambiguous", TunnelLossPolicy.isAmbiguous(reason))
            assertFalse("$reason must not penalize the server", TunnelLossPolicy.shouldQuarantine(reason))
            assertTrue("$reason must rotate to alternatives", TunnelLossPolicy.shouldRotateAwayFromDroppedServer(reason))
        }
    }

    @Test
    fun onlyAReconnectTunnelRefundsItsDialForAmbiguousLoss() {
        val reason = HistoryFailureReason.LOST_SILENT

        assertEquals(
            1,
            TunnelLossPolicy.reconnectDialCountAfterLoss(
                currentCount = 2,
                origin = ConnectionOrigin.AUTO_RECONNECT,
                lossReason = reason,
            ),
        )
        assertEquals(
            0,
            TunnelLossPolicy.reconnectDialCountAfterLoss(
                currentCount = 1,
                origin = ConnectionOrigin.AUTO_RECONNECT,
                lossReason = reason,
            ),
        )
        assertEquals(
            2,
            TunnelLossPolicy.reconnectDialCountAfterLoss(
                currentCount = 2,
                origin = ConnectionOrigin.AUTO_CONNECT,
                lossReason = reason,
            ),
        )
    }

    @Test
    fun nonAmbiguousLossKeepsExistingServerPenaltyAndRetryAccounting() {
        val explicitServerFailure = TunnelLossPolicy.SERVER_CONFIRMED_FAILURE

        assertFalse(TunnelLossPolicy.isAmbiguous(explicitServerFailure))
        assertTrue(TunnelLossPolicy.shouldQuarantine(explicitServerFailure))
        assertFalse(TunnelLossPolicy.shouldRotateAwayFromDroppedServer(explicitServerFailure))
        assertEquals(
            2,
            TunnelLossPolicy.reconnectDialCountAfterLoss(
                currentCount = 2,
                origin = ConnectionOrigin.AUTO_RECONNECT,
                lossReason = explicitServerFailure,
            ),
        )
    }
}
