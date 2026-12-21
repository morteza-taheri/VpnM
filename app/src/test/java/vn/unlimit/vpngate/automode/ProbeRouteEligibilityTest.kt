package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeRouteEligibilityTest {

    private fun route(cidr: String, type: Int): ProbeRouteEligibility.Route {
        val parts = cidr.split("/")
        return ProbeRouteEligibility.Route(parts[0], parts[1].toInt(), type)
    }

    @Test
    fun moreSpecificThrowRouteOverridesVpnDefault() {
        val routes = listOf(
            route("0.0.0.0/0", ProbeRouteEligibility.RTN_UNICAST),
            route("1.1.1.1/32", ProbeRouteEligibility.RTN_THROW),
        )
        assertEquals(ProbeRouteEligibility.Decision.BYPASSED,
            ProbeRouteEligibility.evaluate("1.1.1.1", routes))
    }

    @Test
    fun moreSpecificVpnRouteOverridesBroadThrowRoute() {
        val routes = listOf(
            route("0.0.0.0/0", ProbeRouteEligibility.RTN_THROW),
            route("1.1.1.0/24", ProbeRouteEligibility.RTN_UNICAST),
        )
        assertEquals(ProbeRouteEligibility.Decision.VPN_UNICAST,
            ProbeRouteEligibility.evaluate("1.1.1.1", routes))
    }

    @Test
    fun noMatchingRouteIsNotEligible() {
        assertEquals(ProbeRouteEligibility.Decision.NO_MATCH,
            ProbeRouteEligibility.evaluate("8.8.8.8",
                listOf(route("10.0.0.0/8", ProbeRouteEligibility.RTN_UNICAST))))
    }

    @Test
    fun unreachableWinningRouteIsNotEligible() {
        val routes = listOf(
            route("0.0.0.0/0", ProbeRouteEligibility.RTN_UNICAST),
            route("8.8.8.8/32", ProbeRouteEligibility.RTN_UNREACHABLE),
        )
        assertEquals(ProbeRouteEligibility.Decision.UNREACHABLE,
            ProbeRouteEligibility.evaluate("8.8.8.8", routes))
    }

    @Test
    fun ipv6PrefixMatchingIsSupported() {
        val routes = listOf(route("2001:db8::/32", ProbeRouteEligibility.RTN_UNICAST))
        assertEquals(ProbeRouteEligibility.Decision.VPN_UNICAST,
            ProbeRouteEligibility.evaluate("2001:db8::42", routes))
    }

    @Test
    fun ambiguousEqualPrefixRoutesFailClosed() {
        val routes = listOf(
            route("1.1.1.1/32", ProbeRouteEligibility.RTN_UNICAST),
            route("1.1.1.1/32", ProbeRouteEligibility.RTN_THROW),
        )
        assertEquals(ProbeRouteEligibility.Decision.AMBIGUOUS,
            ProbeRouteEligibility.evaluate("1.1.1.1", routes))
    }

    @Test
    fun targetFilterOnlyReturnsVpnRoutedTargets() {
        val routes = listOf(
            route("0.0.0.0/0", ProbeRouteEligibility.RTN_UNICAST),
            route("1.1.1.1/32", ProbeRouteEligibility.RTN_THROW),
        )
        assertEquals(listOf("8.8.8.8"),
            ProbeRouteEligibility.eligibleTargets(listOf("1.1.1.1", "8.8.8.8"), routes))
        assertTrue(ProbeRouteEligibility.eligibleTargets(emptyList(), routes).isEmpty())
    }

    @Test
    fun hostnamesAreRejectedRatherThanResolvedDuringRouteCheck() {
        assertEquals(ProbeRouteEligibility.Decision.INVALID_TARGET,
            ProbeRouteEligibility.evaluate("one.one.one.one",
                listOf(route("0.0.0.0/0", ProbeRouteEligibility.RTN_UNICAST))))
    }
}
