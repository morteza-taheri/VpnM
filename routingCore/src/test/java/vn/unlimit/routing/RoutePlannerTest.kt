package vn.unlimit.routing

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class RoutePlannerTest {
    @Test fun subtractsIpv4NetworkFromDefaultRoute() {
        val result = RoutePlanner.subtract(
            listOf(IpCidr.parse("0.0.0.0/0")!!),
            listOf(IpCidr.parse("10.0.0.0/8")!!)
        )
        assertFalse(result.exceededLimit)
        assertEquals(8, result.routes.size)
        assertFalse(result.routes.any { it.contains(InetAddress.getByName("10.2.3.4")) })
        assertTrue(result.routes.any { it.contains(InetAddress.getByName("11.2.3.4")) })
    }

    @Test fun subtractsIpv6NetworkFromDefaultRoute() {
        val result = RoutePlanner.subtract(
            listOf(IpCidr.parse("::/0")!!),
            listOf(IpCidr.parse("2001:db8::/32")!!)
        )
        assertFalse(result.exceededLimit)
        assertFalse(result.routes.any { it.contains(InetAddress.getByName("2001:db8::1")) })
        assertTrue(result.routes.any { it.contains(InetAddress.getByName("2001:db9::1")) })
    }

    @Test fun disjointExclusionsDoNotChangeRoute() {
        val included = IpCidr.parse("192.0.2.0/24")!!
        val result = RoutePlanner.subtract(
            listOf(included),
            listOf(IpCidr.parse("198.51.100.0/24")!!)
        )
        assertEquals(listOf(included), result.routes)
    }

    @Test fun routeLimitFailsClosedToOriginalRoutes() {
        val included = listOf(IpCidr.parse("0.0.0.0/0")!!)
        val result = RoutePlanner.subtract(
            included,
            listOf(IpCidr.parse("10.0.0.0/8")!!),
            maxRoutes = 4
        )
        assertTrue(result.exceededLimit)
        assertEquals(included, result.routes)
    }

    @Test fun rejectsAlreadyOversizedInputEvenWithoutExclusions() {
        val included = listOf(
            IpCidr.parse("10.0.0.0/8")!!,
            IpCidr.parse("192.0.2.0/24")!!
        )
        val result = RoutePlanner.subtract(included, emptyList(), maxRoutes = 1)
        assertTrue(result.exceededLimit)
        assertEquals(included, result.routes)
    }
}
