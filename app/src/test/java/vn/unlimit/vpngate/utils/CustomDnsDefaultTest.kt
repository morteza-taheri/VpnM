package vn.unlimit.vpngate.utils

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Custom DNS regression coverage across the shared resolver and all VPN engines.
 *
 * Resolver behaviour is exercised directly. The wiring assertions protect the
 * Android-only seams that cannot be instantiated in this plain JVM test suite.
 */
class CustomDnsDefaultTest {

    private fun sourceOf(relativePath: String): String {
        for (path in listOf(
            relativePath,
            "../$relativePath",
            "app/$relativePath",
            "app/../$relativePath",
        )) {
            val file = File(path)
            if (file.isFile) return file.readText(Charsets.UTF_8).replace("\r\n", "\n")
        }
        error("source file not found: $relativePath (cwd=${File(".").absolutePath})")
    }

    @Test
    fun disabledCustomDns_ignoresStoredCustomAddressesAndUsesQuad9() {
        val result = VpnDnsConfig.resolve(
            useCustomDns = false,
            customPrimary = "203.0.113.53",
            customSecondary = "203.0.113.54",
        )
        assertEquals("9.9.9.9", result.primary)
        assertEquals("149.112.112.112", result.secondary)
    }

    @Test
    fun enabledCustomDns_preservesBothUserSuppliedAddresses() {
        val result = VpnDnsConfig.resolve(
            useCustomDns = true,
            customPrimary = "203.0.113.53",
            customSecondary = "203.0.113.54",
        )
        assertEquals("203.0.113.53", result.primary)
        assertEquals("203.0.113.54", result.secondary)
    }

    @Test
    fun enabledCustomDns_fallsBackPerAddressWhenPreferenceIsMissingOrBlank() {
        val missingPrimary = VpnDnsConfig.resolve(true, null, "203.0.113.54")
        assertEquals("9.9.9.9", missingPrimary.primary)
        assertEquals("203.0.113.54", missingPrimary.secondary)

        val blankSecondary = VpnDnsConfig.resolve(true, "203.0.113.53", "  ")
        assertEquals("203.0.113.53", blankSecondary.primary)
        assertEquals("149.112.112.112", blankSecondary.secondary)
    }

    @Test
    fun autoModeAppliesTheResolvedDnsToSoftEtherAndOpenVpn() {
        val source = sourceOf("src/main/java/vn/unlimit/vpngate/automode/AndroidConnectionAdapter.kt")
        assertTrue(source.contains("dnsServer = dnsServers.primary"))
        assertTrue(source.contains("secondaryDnsServer = dnsServers.secondary"))
        assertTrue(source.contains("val dnsServers = resolveDnsServers()"))
        assertTrue(source.contains("profile.mOverrideDNS = true"))
        assertTrue(source.contains("profile.mDNS1 = dnsServers.primary"))
        assertTrue(source.contains("profile.mDNS2 = dnsServers.secondary"))
        assertTrue(source.contains("VpnDnsConfig.resolve("))
    }

    @Test
    fun manualSoftEtherUsesTheSameDnsResolver() {
        val source = sourceOf("src/main/java/vn/unlimit/vpngate/activities/DetailActivity.kt")
        assertTrue(source.contains("dnsServer = dnsServers.primary"))
        assertTrue(source.contains("secondaryDnsServer = dnsServers.secondary"))
        assertTrue(source.contains("val dnsServers = resolveDnsServers()"))
    }

    @Test
    fun manualOpenVpnUsesTheSameDnsResolver() {
        val source = sourceOf("src/main/java/vn/unlimit/vpngate/activities/DetailActivity.kt")
        assertTrue(source.contains("val dnsServers = resolveDnsServers()"))
        assertTrue(source.contains("vpnProfile.mOverrideDNS = true"))
        assertTrue(source.contains("vpnProfile.mDNS1 = dnsServers.primary"))
        assertTrue(source.contains("vpnProfile.mDNS2 = dnsServers.secondary"))
        assertTrue(source.contains("VpnDnsConfig.resolve("))
    }

    @Test
    fun statusScreenConnectionFlowsUseTheSharedDnsResolver() {
        val source = sourceOf("src/main/java/vn/unlimit/vpngate/ui/screens/status/StatusViewModel.kt")
        assertTrue(source.contains("VpnDnsConfig.resolve("))
        assertTrue(source.contains("dnsServer = resolveDnsServers().primary"))
        assertTrue(source.contains("secondaryDnsServer = resolveDnsServers().secondary"))
        assertTrue(source.contains("vpnProfile!!.mDNS1 = dnsServers.primary"))
        assertTrue(source.contains("vpnProfile!!.mDNS2 = dnsServers.secondary"))
    }

    @Test
    fun settingsPersistCustomDnsForTheSstpTunnelBuilder() {
        val settings = sourceOf("src/main/java/vn/unlimit/vpngate/ui/screens/settings/SettingsScreen.kt")
        assertTrue(settings.contains("OscPrefKey.DNS_DO_USE_CUSTOM_SERVER"))
        assertTrue(settings.contains("OscPrefKey.DNS_CUSTOM_ADDRESS"))
        assertTrue(settings.contains("OscPrefKey.DNS_CUSTOM_ADDRESS_SECONDARY"))

        val sstp = sourceOf("../sstpClient/src/main/java/kittoku/osc/terminal/IPTerminal.kt")
        assertTrue(sstp.contains("OscPrefKey.DNS_DO_USE_CUSTOM_SERVER"))
        assertTrue(sstp.contains("OscPrefKey.DNS_CUSTOM_ADDRESS"))
        assertTrue(sstp.contains("OscPrefKey.DNS_CUSTOM_ADDRESS_SECONDARY"))
        assertTrue(sstp.contains(".takeIf { it.isNotBlank() } ?: \"9.9.9.9\""))
        assertTrue(sstp.contains(".takeIf { it.isNotBlank() } ?: \"149.112.112.112\""))
        assertTrue(sstp.contains("bridge.builder.addDnsServer(primaryDns)"))
        assertTrue(sstp.contains("bridge.builder.addDnsServer(secondaryDns)"))
    }
}
