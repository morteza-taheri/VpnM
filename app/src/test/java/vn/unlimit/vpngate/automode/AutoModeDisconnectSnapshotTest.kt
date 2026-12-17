package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AutoModeDisconnectSnapshotTest {

    @Test
    fun capturesProtocolAndAllOwnerTokensAsOneImmutableRequest() {
        val snapshot = captureAutoModeDisconnectSnapshot(
            protocol = AutoModeProtocol.SOFTETHER_TCP,
            softEtherOwnerToken = "softether-old",
            sstpOwnerToken = "sstp-old",
            openVpnOwnerToken = "openvpn-old",
        )

        assertEquals(
            AutoModeDisconnectSnapshot(
                protocol = AutoModeProtocol.SOFTETHER_TCP,
                softEtherOwnerToken = "softether-old",
                sstpOwnerToken = "sstp-old",
                openVpnOwnerToken = "openvpn-old",
            ),
            snapshot,
        )
    }

    @Test
    fun missingProtocolDoesNotCreateAnUnscopedDisconnect() {
        assertNull(
            captureAutoModeDisconnectSnapshot(
                protocol = null,
                softEtherOwnerToken = "softether-owner",
                sstpOwnerToken = "sstp-owner",
                openVpnOwnerToken = "openvpn-owner",
            ),
        )
    }

    @Test
    fun snapshotRemainsBoundToOriginalOwnerAfterNewAttemptIsCaptured() {
        val queued = captureAutoModeDisconnectSnapshot(
            protocol = AutoModeProtocol.OPENVPN_UDP,
            softEtherOwnerToken = null,
            sstpOwnerToken = null,
            openVpnOwnerToken = "openvpn-attempt-A",
        )!!
        val newerAttempt = captureAutoModeDisconnectSnapshot(
            protocol = AutoModeProtocol.MS_SSTP,
            softEtherOwnerToken = null,
            sstpOwnerToken = "sstp-attempt-B",
            openVpnOwnerToken = null,
        )!!

        assertEquals(AutoModeProtocol.OPENVPN_UDP, queued.protocol)
        assertEquals("openvpn-attempt-A", queued.openVpnOwnerToken)
        assertEquals(AutoModeProtocol.MS_SSTP, newerAttempt.protocol)
        assertEquals("sstp-attempt-B", newerAttempt.sstpOwnerToken)
    }
}
