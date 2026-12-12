package kittoku.osc.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class TunnelDnsFallbackTest {
    @Test
    fun usesIpv4ResolversWhenIpv4IsEnabled() {
        assertEquals(
            listOf("8.8.8.8", "8.8.4.4"),
            defaultDnsServers(ipv4Enabled = true, ipv6Negotiated = false)
        )
    }

    @Test
    fun usesIpv6ResolversForIpv6OnlyTunnel() {
        assertEquals(
            listOf("2001:4860:4860::8888", "2001:4860:4860::8844"),
            defaultDnsServers(ipv4Enabled = false, ipv6Negotiated = true)
        )
    }

    @Test
    fun returnsNoFallbackWhenNoNetworkFamilyIsUsable() {
        assertEquals(emptyList<String>(), defaultDnsServers(ipv4Enabled = false, ipv6Negotiated = false))
    }
}
