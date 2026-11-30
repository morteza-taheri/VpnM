package vn.unlimit.routing

import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class SplitRoutingRulesTest {
    @Test fun disabledSnapshotNeverBypasses() {
        val rules = SplitRoutingRules(
            enabled = false,
            domainRules = setOf(DomainRule.suffix("ir")!!),
            ipRules = setOf(IpCidr.parse("5.0.0.0/8")!!)
        )
        assertFalse(rules.bypassesDomain("example.ir"))
        assertFalse(rules.bypassesIp(InetAddress.getByName("5.1.2.3")))
    }

    @Test fun enabledSnapshotEvaluatesDomainAndIpRules() {
        val rules = SplitRoutingRules(
            enabled = true,
            domainRules = setOf(DomainRule.suffix("ir")!!),
            ipRules = setOf(IpCidr.parse("5.0.0.0/8")!!)
        )
        assertTrue(rules.bypassesDomain("www.example.ir"))
        assertTrue(rules.bypassesIp(InetAddress.getByName("5.1.2.3")))
        assertFalse(rules.bypassesIp(InetAddress.getByName("8.8.8.8")))
        assertTrue(rules.bypassesIpLiteral("5.1.2.3"))
        assertFalse(rules.bypassesIpLiteral("5.0.0.0/8"))
        assertFalse(rules.bypassesIpLiteral("example.ir"))
    }
}
