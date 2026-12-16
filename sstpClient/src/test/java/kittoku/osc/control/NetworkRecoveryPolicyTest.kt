package kittoku.osc.control

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkRecoveryPolicyTest {
    @Test
    fun ignoresUnrelatedNetworkLoss() {
        assertEquals(false, shouldRecoverSstpAfterNetworkChange(false, true, false))
    }

    @Test
    fun ignoresNetworkLossBeforeTunnelWasEstablished() {
        assertEquals(false, shouldRecoverSstpAfterNetworkChange(true, false, false))
    }

    @Test
    fun coalescesDuplicateRecoveryRequests() {
        assertEquals(false, shouldRecoverSstpAfterNetworkChange(true, true, true))
    }

    @Test
    fun requestsRecoveryForEstablishedTunnelOnSelectedNetwork() {
        assertEquals(true, shouldRecoverSstpAfterNetworkChange(true, true, false))
    }

    @Test
    fun ignoresDelayedNetworkEventFromPreviousSession() {
        assertEquals(false, isCurrentSstpNetworkEvent(7, 8))
    }

    @Test
    fun acceptsNetworkEventForCurrentSession() {
        assertEquals(true, isCurrentSstpNetworkEvent(8, 8))
    }

    @Test
    fun autoReconnectSettingIsRespectedForConnectionFailures() {
        assertEquals(false, shouldRequestSstpReconnect(false, true))
        assertEquals(true, shouldRequestSstpReconnect(true, true))
    }

    @Test
    fun firstConnectionFailureDoesNotEnterReconnectLoop() {
        assertEquals(false, shouldRequestSstpReconnect(true, false))
    }

    @Test
    fun safeExceptionTraceOmitsPotentiallySensitiveExceptionMessage() {
        val secretLikeMessage = "proxy password=do-not-log"
        val trace = formatSafeSstpExceptionTrace(IllegalStateException(secretLikeMessage))

        assertEquals(false, trace.contains(secretLikeMessage))
        assertEquals(true, trace.contains(IllegalStateException::class.java.name))
    }
}
