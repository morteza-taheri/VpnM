package kittoku.osc.control

import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkAddressPolicyTest {
    @Test
    fun rejectsNonGlobalIpv6Addresses() {
        listOf(
            "::",
            "::1",
            "fe80::1",
            "fc00::1",
            "fd12:3456::1",
            "ff02::1",
        ).forEach { value ->
            assertFalse("$value must not be reported as a public IPv6 address", isGlobalIpv6Address(InetAddress.getByName(value)))
        }
    }

    @Test
    fun acceptsGlobalIpv6UnicastAddress() {
        assertTrue(isGlobalIpv6Address(InetAddress.getByName("2001:4860:4860::8888")))
    }

    @Test
    fun rejectsIpv4ForIpv6Assignment() {
        assertFalse(isGlobalIpv6Address(InetAddress.getByName("8.8.8.8")))
    }
}
