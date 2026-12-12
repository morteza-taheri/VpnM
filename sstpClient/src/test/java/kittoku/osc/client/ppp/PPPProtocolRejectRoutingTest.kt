package kittoku.osc.client.ppp

import kittoku.osc.Where
import kittoku.osc.unit.ppp.PPP_PROTOCOL_IPv6CP
import org.junit.Assert.assertEquals
import org.junit.Test

class PPPProtocolRejectRoutingTest {
    @Test
    fun classifiesOnlyIpv6cpProtocolRejectAsIpv6Fallback() {
        assertEquals(Where.IPV6CP, protocolRejectWhere(PPP_PROTOCOL_IPv6CP))
        assertEquals(Where.PPP, protocolRejectWhere(0x8021.toShort()))
        assertEquals(Where.PPP, protocolRejectWhere(0xC021.toShort()))
    }
}
