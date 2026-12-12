package kittoku.osc.control

import kittoku.osc.Where
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IPv6CPStaleMessagePolicyTest {
    @Test
    fun ignoresLateIpv6cpMessagesOnlyAfterFallback() {
        assertTrue(shouldIgnoreIpv6cpLeftover(true, Where.IPV6CP))
        assertTrue(shouldIgnoreIpv6cpLeftover(true, Where.IPV6CP_IDENTIFIER))
        assertFalse(shouldIgnoreIpv6cpLeftover(false, Where.IPV6CP))
        assertFalse(shouldIgnoreIpv6cpLeftover(true, Where.PPP))
    }
}
