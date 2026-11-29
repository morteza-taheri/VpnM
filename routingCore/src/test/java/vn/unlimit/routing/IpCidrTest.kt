package vn.unlimit.routing

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class IpCidrTest {
    @Test fun ipv4NetworkCanonicalizesHostBitsAndMatches() {
        val network = IpCidr.parse("192.0.2.129/24")!!
        assertEquals("192.0.2.0/24", network.toString())
        assertTrue(network.contains(InetAddress.getByName("192.0.2.44")))
        assertFalse(network.contains(InetAddress.getByName("192.0.3.1")))
    }

    @Test fun ipv6NetworkMatchesAndSeparatesFamilies() {
        val network = IpCidr.parse("2001:db8:abcd::1234/48")!!
        assertTrue(network.contains(InetAddress.getByName("2001:db8:abcd:1::1")))
        assertFalse(network.contains(InetAddress.getByName("2001:db8:abce::1")))
        assertFalse(network.contains(InetAddress.getByName("192.0.2.1")))
    }

    @Test fun supportsDefaultAndHostRoutes() {
        assertEquals("0.0.0.0/0", IpCidr.parse("0.0.0.0/0")!!.toString())
        assertEquals(32, IpCidr.parse("192.0.2.1")!!.prefixLength)
        assertEquals(128, IpCidr.parse("2001:db8::1")!!.prefixLength)
    }

    @Test fun rejectsHostnamesMalformedAddressesAndPrefixes() {
        assertNull(IpCidr.parse("example.ir/24"))
        assertNull(IpCidr.parse("192.0.2.1/33"))
        assertNull(IpCidr.parse("192.0.2/24"))
        assertNull(IpCidr.parse("192.0.2.1/-1"))
        assertNull(IpCidr.parse("192.000.2.1/24"))
        assertNull(IpCidr.parse("010.0.0.1/8"))
    }

    @Test fun containsNetworkOnlyWhenEntireNetworkIsCovered() {
        val parent = IpCidr.parse("10.0.0.0/8")!!
        assertTrue(parent.contains(IpCidr.parse("10.1.2.0/24")!!))
        assertFalse(IpCidr.parse("10.1.0.0/16")!!.contains(parent))
    }
}
