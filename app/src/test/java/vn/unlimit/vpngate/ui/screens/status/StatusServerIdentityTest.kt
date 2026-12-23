package vn.unlimit.vpngate.ui.screens.status

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StatusServerIdentityTest {
    @Test
    fun matchingHostnameAllowsSavedCountryMetadata() {
        assertTrue(
            StatusServerIdentity.matches(
                liveHost = "PUBLIC-VPN-127.opengw.net.",
                liveIp = "219.100.37.63",
                savedHost = "public-vpn-127.opengw.net",
                savedCalculatedHost = "public-vpn-127.opengw.net",
                savedIp = "219.100.37.63",
            ),
        )
    }

    @Test
    fun matchingIpAllowsSavedMetadataWhenHostAliasesDiffer() {
        assertTrue(
            StatusServerIdentity.matches(
                liveHost = "edge.example.net",
                liveIp = "219.100.37.63",
                savedHost = "public-vpn-127.opengw.net",
                savedCalculatedHost = "other-alias.example.net",
                savedIp = "219.100.37.63",
            ),
        )
    }

    @Test
    fun mismatchedLiveEndpointRejectsPreviousServerMetadata() {
        assertFalse(
            StatusServerIdentity.matches(
                liveHost = "public-vpn-127.opengw.net",
                liveIp = "219.100.37.63",
                savedHost = "public-vpn-120.opengw.net",
                savedCalculatedHost = "public-vpn-120.opengw.net",
                savedIp = "219.100.37.101",
            ),
        )
    }

    @Test
    fun missingLiveIdentityKeepsLegacyFallbackAvailable() {
        assertTrue(
            StatusServerIdentity.matches(
                liveHost = null,
                liveIp = null,
                savedHost = "last-server.example.net",
                savedCalculatedHost = null,
                savedIp = "192.0.2.10",
            ),
        )
    }
}
