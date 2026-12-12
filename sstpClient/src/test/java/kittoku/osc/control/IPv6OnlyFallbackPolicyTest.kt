package kittoku.osc.control

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IPv6OnlyFallbackPolicyTest {
    @Test
    fun permitsIpv4FallbackOnlyWhenIpv4IsEnabled() {
        assertTrue(canContinueAfterIpv6cpSkip(true))
        assertFalse(canContinueAfterIpv6cpSkip(false))
    }
}
