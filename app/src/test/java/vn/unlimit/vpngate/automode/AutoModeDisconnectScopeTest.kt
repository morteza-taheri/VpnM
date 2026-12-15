package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Test

class AutoModeDisconnectScopeTest {

    @Test
    fun softEtherAttemptsCanOnlyStopSoftEther() {
        assertEquals(
            setOf(AutoModeDisconnectTarget.SOFTETHER),
            disconnectTargetsFor(AutoModeProtocol.SOFTETHER_TCP),
        )
        assertEquals(
            setOf(AutoModeDisconnectTarget.SOFTETHER),
            disconnectTargetsFor(AutoModeProtocol.SOFTETHER_UDP),
        )
    }

    @Test
    fun openVpnAttemptsCanOnlyStopOpenVpn() {
        assertEquals(
            setOf(AutoModeDisconnectTarget.OPENVPN),
            disconnectTargetsFor(AutoModeProtocol.OPENVPN_TCP),
        )
        assertEquals(
            setOf(AutoModeDisconnectTarget.OPENVPN),
            disconnectTargetsFor(AutoModeProtocol.OPENVPN_UDP),
        )
    }

    @Test
    fun sstpAttemptsCanOnlyStopSstp() {
        assertEquals(
            setOf(AutoModeDisconnectTarget.SSTP),
            disconnectTargetsFor(AutoModeProtocol.MS_SSTP),
        )
    }

    @Test
    fun unknownOrNonAutomatableProtocolFailsClosed() {
        assertEquals(emptySet<AutoModeDisconnectTarget>(), disconnectTargetsFor(null))
        assertEquals(
            emptySet<AutoModeDisconnectTarget>(),
            disconnectTargetsFor(AutoModeProtocol.L2TP_IPSEC),
        )
    }
}
