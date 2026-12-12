package kittoku.osc.terminal

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IPv6TunnelEligibilityTest {
    @Test
    fun requiresIpv6ToBeEnabledAndIpv6cpToHaveOpened() {
        assertTrue(shouldConfigureIPv6(true, true))
        assertFalse(shouldConfigureIPv6(true, false))
        assertFalse(shouldConfigureIPv6(false, true))
        assertFalse(shouldConfigureIPv6(false, false))
    }
}
