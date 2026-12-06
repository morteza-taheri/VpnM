package vn.unlimit.routing

import org.junit.Assert.assertEquals
import org.junit.Test

class DomainRoutePolicyTest {
    private val rules = listOf(DomainRule.suffix("example.ir")!!)

    @Test fun routesEachSharedCdnFlowByItsOwnAttributedHostname() {
        // Both flows may target the same CDN IP. The IP is intentionally not
        // an input: each decision is based on the hostname attributed to that flow.
        assertEquals(
            DomainRoutePolicy.Outbound.DIRECT,
            DomainRoutePolicy.decide("api.example.ir", rules),
        )
        assertEquals(
            DomainRoutePolicy.Outbound.VPN,
            DomainRoutePolicy.decide("assets.example.com", rules),
        )
    }

    @Test fun unknownOrInvalidHostnameFailsClosedToVpn() {
        listOf(null, "", "not a valid hostname", "https://example.ir/path").forEach { host ->
            assertEquals(DomainRoutePolicy.Outbound.VPN, DomainRoutePolicy.decide(host, rules))
        }
    }

    @Test fun emptyRulesNeverCreateDirectRoute() {
        assertEquals(
            DomainRoutePolicy.Outbound.VPN,
            DomainRoutePolicy.decide("api.example.ir", emptyList()),
        )
    }
}
