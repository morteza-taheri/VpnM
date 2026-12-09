package vn.unlimit.vpngate.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import vn.unlimit.vpngate.models.VPNGateConnection

class OpenVpnProfileManagerTest {
    @Test
    fun onDemandDownloadRequiresOpenVpnTransportAndDescriptor() {
        val connection = VPNGateConnection().apply {
            tcpPort = 443
            openVpnDownloadSid = "123456789"
            openVpnDownloadHid = "42"
        }

        assertTrue(OpenVpnProfileManager.canDownloadOnDemand(connection))
    }

    @Test
    fun onDemandDownloadIsHiddenWhenProfileAlreadyExists() {
        val connection = VPNGateConnection().apply {
            tcpPort = 443
            openVpnDownloadSid = "123456789"
            openVpnDownloadHid = "42"
            openVpnConfigData = "client\\n"
        }

        assertFalse(OpenVpnProfileManager.canDownloadOnDemand(connection))
    }

    @Test
    fun onDemandDownloadIsHiddenWithoutAValidDescriptor() {
        val connection = VPNGateConnection().apply {
            tcpPort = 443
        }

        assertFalse(OpenVpnProfileManager.canDownloadOnDemand(connection))
    }

    @Test
    fun onDemandDownloadIsHiddenForServersWithoutOpenVpnPorts() {
        val connection = VPNGateConnection().apply {
            openVpnDownloadSid = "123456789"
            openVpnDownloadHid = "42"
        }

        assertFalse(OpenVpnProfileManager.canDownloadOnDemand(connection))
    }

    @Test
    fun udpOnlyServerCanDownloadItsProfile() {
        val connection = VPNGateConnection().apply {
            udpPort = 1194
            openVpnDownloadSid = "123456789"
            openVpnDownloadHid = "42"
        }

        assertTrue(OpenVpnProfileManager.canDownloadOnDemand(connection))
    }
}
