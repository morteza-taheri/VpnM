package vn.unlimit.routing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FlowRoutePolicyTest {
    private val rules = listOf(DomainRule.suffix("example.ir")!!)
    private val packet = IpPacketMetadataParser.Metadata(
        ipVersion = 4,
        sourceAddress = "10.0.0.2",
        destinationAddress = "203.0.113.7",
        protocolNumber = 6,
        transport = IpPacketMetadataParser.Transport.TCP,
        sourcePort = 51000,
        destinationPort = 443,
        isFragmented = false,
        isFirstFragment = true,
        packetLength = 60,
        transportOffset = 20,
    )
    private val flow = IpFlowKey.from(packet)!!

    @Test fun exactFlowBoundIranianHostnameCanSelectDirect() {
        val evidence = FlowDomainEvidence(flow, "api.example.ir", 1_000, 5_000)
        assertEquals(
            DomainRoutePolicy.Outbound.DIRECT,
            FlowRoutePolicy.decide(packet, evidence, rules, nowMillis = 2_000),
        )
    }

    @Test fun sharedCdnDoesNotConfuseDifferentFlowEvidence() {
        val unrelatedFlow = flow.copy(sourcePort = 51001)
        val evidence = FlowDomainEvidence(unrelatedFlow, "api.example.ir", 1_000, 5_000)
        assertEquals(
            DomainRoutePolicy.Outbound.VPN,
            FlowRoutePolicy.decide(packet, evidence, rules, nowMillis = 2_000),
        )
    }

    @Test fun staleFutureOrMalformedEvidenceFailsClosed() {
        val stale = FlowDomainEvidence(flow, "api.example.ir", 1_000, 2_000)
        val future = FlowDomainEvidence(flow, "api.example.ir", 3_000, 5_000)
        val malformed = FlowDomainEvidence(flow, "https://example.ir/path", 1_000, 5_000)
        assertEquals(DomainRoutePolicy.Outbound.VPN, FlowRoutePolicy.decide(packet, stale, rules, 2_000))
        assertEquals(DomainRoutePolicy.Outbound.VPN, FlowRoutePolicy.decide(packet, future, rules, 2_000))
        assertEquals(DomainRoutePolicy.Outbound.VPN, FlowRoutePolicy.decide(packet, malformed, rules, 2_000))
    }

    @Test fun unmatchedHostnameAndMissingEvidenceRemainVpnBound() {
        val outside = FlowDomainEvidence(flow, "cdn.example.com", 1_000, 5_000)
        assertEquals(DomainRoutePolicy.Outbound.VPN, FlowRoutePolicy.decide(packet, outside, rules, 2_000))
        assertEquals(DomainRoutePolicy.Outbound.VPN, FlowRoutePolicy.decide(packet, null, rules, 2_000))
    }

    @Test fun fragmentsAndUnsupportedTransportsCannotProduceFlowKeys() {
        assertNull(IpFlowKey.from(packet.copy(isFragmented = true, isFirstFragment = false, sourcePort = null, destinationPort = null)))
        assertNull(IpFlowKey.from(packet.copy(transport = IpPacketMetadataParser.Transport.OTHER)))
    }

    @Test fun emptyRulesRemainVpnBound() {
        val evidence = FlowDomainEvidence(flow, "api.example.ir", 1_000, 5_000)
        assertEquals(DomainRoutePolicy.Outbound.VPN, FlowRoutePolicy.decide(packet, evidence, emptyList(), 2_000))
    }
}
